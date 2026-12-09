import Foundation

/// Deterministic streaming sanitizer for OnePassLane and BriefWriter.
/// - Gates `<plan>...</plan>` and partial `<p`, `<pl`, `<pla`, `<plan` prefixes (with 600-char `## ` safety valve).
/// - Guards against untagged Prime6 planning lines before body starts.
/// - Holds back up to 16 chars for `\bS(\d+)\b` speaker resolution and incomplete `[mm:ss]` / `[[k]]` citations.
/// - Virtually auto-closes unbalanced `**`, `*`, `` ` `` on `activeTail` without mutating internal state.
/// - Applies clause-level OpenCC conversion when `convertToSimplified` is provided (for `zh-CN` sessions).
/// - Splits normalized body on `\n\n` into immutable `settledBlocks` and `activeTail`.
final class SummaryStreamSanitizer {
    enum State: Equatable {
        case awaitingStart
        case inPlan
        case inBody
    }

    struct Snapshot: Equatable {
        let state: State
        let settledBlocks: [String]
        let activeTail: String
        let decodedChars: Int
    }

    private(set) var state: State = .awaitingStart
    private(set) var decodedChars: Int = 0

    private var rawPrefixBuffer: String = ""
    private var planBuffer: String = ""
    private var confirmedPlanTag: Bool = false
    private var stoppedAtEndToken: Bool = false
    private var bodyPending: String = ""
    private var settledBody: String = ""
    private var clauseBuffer: String = ""

    private let resolveSpeakers: (String) -> String
    private let convertToSimplified: ((String) -> String)?
    private let stopToken: String?

    init(
        resolveSpeakers: @escaping (String) -> String = { $0 },
        convertToSimplified: ((String) -> String)? = nil,
        stopToken: String? = nil
    ) {
        self.resolveSpeakers = resolveSpeakers
        self.convertToSimplified = convertToSimplified
        self.stopToken = (stopToken?.isEmpty == false) ? stopToken : nil
    }

    func reset() {
        state = .awaitingStart
        decodedChars = 0
        rawPrefixBuffer = ""
        planBuffer = ""
        confirmedPlanTag = false
        stoppedAtEndToken = false
        bodyPending = ""
        settledBody = ""
        clauseBuffer = ""
    }

    func resumeContinuation() {
        stoppedAtEndToken = false
    }

    /// Feeds a raw LLM token piece. Returns `true` if `state` transitioned to `.inPlan` or `.inBody`.
    @discardableResult
    func push(_ piece: String) -> State {
        guard !piece.isEmpty else { return state }
        decodedChars += piece.count

        switch state {
        case .awaitingStart:
            rawPrefixBuffer += piece
            let trimmed = rawPrefixBuffer.drop(while: { $0.isWhitespace || $0.isNewline })
            if trimmed.isEmpty {
                return state
            }
            let s = String(trimmed)
            if s.hasPrefix("<plan>") {
                state = .inPlan
                confirmedPlanTag = true
                let afterTag = String(s.dropFirst("<plan>".count))
                rawPrefixBuffer = ""
                processPlan(afterTag)
                return state
            }
            if "<plan>".hasPrefix(s) {
                // Partial tag prefix: `<`, `<p`, `<pl`, `<pla`, `<plan` -> emit structuring early
                state = .inPlan
                planBuffer = s
                rawPrefixBuffer = ""
                return state
            }
            // Check untagged plan line guard: wait for newline if it looks like `Plan:`, `Outline:`, or Chinese `# 計畫：...`
            let lower = s.lowercased()
            let untaggedPrefixes = [
                "plan:", "outline:",
                "# 計畫：", "# 計畫:", "#計畫：", "#計畫:", "計畫：", "計畫:",
                "# 計劃：", "# 計劃:", "#計劃：", "#計劃:", "計劃：", "計劃:",
                "# 计划：", "# 计划:", "#计划：", "#计划:", "计划：", "计划:"
            ]
            if untaggedPrefixes.contains(where: { lower.hasPrefix($0) || ($0.hasPrefix(lower) && lower != $0) }) {
                if let nl = s.firstIndex(of: "\n") {
                    let rest = String(s[s.index(after: nl)...]).drop(while: { $0 == "\n" || $0 == "\r" })
                    rawPrefixBuffer = ""
                    state = .inBody
                    appendBody(String(rest))
                }
                return state
            }
            // Otherwise we are in body immediately
            rawPrefixBuffer = ""
            state = .inBody
            appendBody(s)
            return state

        case .inPlan:
            processPlan(piece)
            return state

        case .inBody:
            appendBody(piece)
            return state
        }
    }

    private func processPlan(_ chunk: String) {
        planBuffer += chunk
        if !confirmedPlanTag {
            if planBuffer.count <= "<plan>".count && "<plan>".hasPrefix(planBuffer) {
                return
            }
            if planBuffer.hasPrefix("<plan>") {
                confirmedPlanTag = true
            } else {
                // False alarm (e.g. `<10% growth` that is not `<plan>`)
                let text = planBuffer
                planBuffer = ""
                state = .inBody
                appendBody(text)
                return
            }
        }
        if let closeRange = planBuffer.range(of: "</plan>") {
            let after = String(planBuffer[closeRange.upperBound...]).drop(while: { $0.isWhitespace || $0.isNewline })
            planBuffer = ""
            state = .inBody
            appendBody(String(after))
            return
        }
        // 600-char safety valve if `## ` begins inside an unclosed `<plan>`
        if planBuffer.count >= 600, let headingRange = planBuffer.range(of: "## ") {
            let after = String(planBuffer[headingRange.lowerBound...])
            planBuffer = ""
            state = .inBody
            appendBody(after)
        }
    }

    private func appendBody(_ chunk: String) {
        guard !chunk.isEmpty, !stoppedAtEndToken else { return }
        bodyPending += chunk
        if let stop = stopToken, let r = bodyPending.range(of: stop) {
            bodyPending = String(bodyPending[..<r.lowerBound])
            stoppedAtEndToken = true
        }
        drainHoldback(flushAll: false)
    }

    private func drainHoldback(flushAll: Bool) {
        let holdbackLimit = flushAll ? 0 : holdbackCount(for: bodyPending)
        let emitCount = max(0, bodyPending.count - holdbackLimit)
        guard emitCount > 0 else { return }

        let splitIdx = bodyPending.index(bodyPending.startIndex, offsetBy: emitCount)
        let ready = String(bodyPending[..<splitIdx])
        bodyPending = String(bodyPending[splitIdx...])

        let resolved = resolveSpeakers(ready)
        if let convert = convertToSimplified {
            clauseBuffer += resolved
            flushClauses(flushAll: flushAll, convert: convert)
        } else {
            settledBody += resolved
        }
    }

    private func flushClauses(flushAll: Bool, convert: (String) -> String) {
        if flushAll {
            if !clauseBuffer.isEmpty {
                settledBody += convert(clauseBuffer)
                clauseBuffer = ""
            }
            return
        }
        let delimiters: Set<Character> = ["，", "。", "；", "：", "\n", ",", ".", ";", ":"]
        while let idx = clauseBuffer.lastIndex(where: { delimiters.contains($0) }) {
            let endIdx = clauseBuffer.index(after: idx)
            let chunk = String(clauseBuffer[..<endIdx])
            clauseBuffer = String(clauseBuffer[endIdx...])
            settledBody += convert(chunk)
        }
        if clauseBuffer.count >= 12 {
            settledBody += convert(clauseBuffer)
            clauseBuffer = ""
        }
    }

    /// Computes how many trailing characters (0...16) must be held back to avoid
    /// flashing unresolved `S1`/`S2` or incomplete `[mm:ss]` / `[[k]]` citations.
    private func holdbackCount(for text: String) -> Int {
        let tail = String(text.suffix(16))
        var hold = 0

        // 1. Trailing `\bS\d*$`
        if let range = tail.range(of: #"(?:^|[^A-Za-z0-9_])S\d*$"#, options: .regularExpression) {
            let matched = tail[range]
            if let sIdx = matched.firstIndex(of: "S") {
                hold = max(hold, tail.distance(from: sIdx, to: tail.endIndex))
            }
        }

        // 2. Trailing incomplete `[mm:ss]` or `[[k]]`: `\[[\d:\[\]]*$`
        if let range = tail.range(of: #"\[[\d:\[\]]*$"#, options: .regularExpression) {
            hold = max(hold, tail.distance(from: range.lowerBound, to: tail.endIndex))
        }

        // 3. Trailing stop-token prefix
        if let stop = stopToken {
            for len in stride(from: min(stop.count - 1, tail.count), through: 1, by: -1) {
                if tail.hasSuffix(stop.prefix(len)) {
                    hold = max(hold, len)
                    break
                }
            }
        }

        return min(16, hold)
    }

    /// Returns current stabilized snapshot without mutating internal buffers.
    func snapshot() -> Snapshot {
        let displayRaw = settledBody + (convertToSimplified?(clauseBuffer) ?? clauseBuffer)
        let normalized = displayRaw.replacingOccurrences(of: "\r\n", with: "\n")
        let parts = normalized.components(separatedBy: "\n\n")
        if parts.count <= 1 {
            let tail = Self.closeUnbalancedInlineMarkdown(parts.first ?? "")
            return Snapshot(state: state, settledBlocks: [], activeTail: tail, decodedChars: decodedChars)
        }
        let settled = parts.dropLast().map { $0.trimmingCharacters(in: .newlines) }.filter { !$0.isEmpty }
        let tail = Self.closeUnbalancedInlineMarkdown(parts.last ?? "")
        return Snapshot(state: state, settledBlocks: settled, activeTail: tail, decodedChars: decodedChars)
    }

    /// Flushes all remaining buffered text (including holdback and unclosed `<plan>` if any)
    /// and returns the full cleaned text and decoded char count.
    func finishPart() -> (text: String, decodedChars: Int) {
        if state == .awaitingStart && !rawPrefixBuffer.isEmpty {
            let s = rawPrefixBuffer.trimmingCharacters(in: .whitespacesAndNewlines)
            rawPrefixBuffer = ""
            if !s.isEmpty {
                state = .inBody
                appendBody(s)
            }
        } else if state == .inPlan && !planBuffer.isEmpty {
            if let headingRange = planBuffer.range(of: "## ") {
                let after = String(planBuffer[headingRange.lowerBound...])
                planBuffer = ""
                confirmedPlanTag = false
                state = .inBody
                appendBody(after)
            } else {
                planBuffer = ""
                confirmedPlanTag = false
                state = .inBody
            }
        }
        drainHoldback(flushAll: true)
        return (settledBody.trimmingCharacters(in: .whitespacesAndNewlines), decodedChars)
    }

    /// Virtually closes unbalanced `` ` ``, `**`, `*` on the active tail for display only.
    static func closeUnbalancedInlineMarkdown(_ line: String) -> String {
        var result = line
        // Check `` ` `` first so code spans don't swallow `**`
        let backtickCount = result.filter { $0 == "`" }.count
        if backtickCount % 2 == 1 {
            result += "`"
        }
        // Check `**`
        let doubleStarCount = result.components(separatedBy: "**").count - 1
        if doubleStarCount % 2 == 1 {
            result += "**"
        }
        // Check single `*` (excluding `**` and leading/indented list bullets `* `)
        var withoutDouble = result.replacingOccurrences(of: "**", with: "")
        withoutDouble = withoutDouble.replacingOccurrences(of: #"(?m)^\s*\* "#, with: "", options: .regularExpression)
        let singleStarCount = withoutDouble.filter { $0 == "*" }.count
        if singleStarCount % 2 == 1 {
            result += "*"
        }
        return result
    }
}
