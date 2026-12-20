import Foundation

/// The brief protocol (`ModelCard.Mode.brief`, Prime8 SUMMARY_BRIEF_500), post-hoc: the whole rendered transcript
/// (`[m:ss] S1: text` lines) goes into the card's brief prompt (after its `systemHeader`) in one user turn; the
/// reply, drawn with the brief's sampler and steered by the card's `BriefGuard` (the only call that uses it), is
/// the brief. The title (`title`) follows the card's title section (from the transcript for Prime8, sharing the
/// brief's prefix, or from an outline). Scaffolding: not wired into the reading pipeline until a brief model ships.
final class BriefWriter {
    private let llm: ReaderLlm, card: ModelCard, ctx: Int, bc: ModelCard.BriefCard
    private let events: (AgentEvent) -> Void
    private let sanitizerFactory: () -> SummaryStreamSanitizer
    private let postProcessPart: (String) -> String

    struct Result: Equatable { let brief: String?, title: String? }

    init(
        llm: ReaderLlm,
        card: ModelCard,
        ctx: Int,
        events: @escaping (AgentEvent) -> Void = { _ in },
        sanitizerFactory: @escaping () -> SummaryStreamSanitizer = { SummaryStreamSanitizer() },
        postProcessPart: @escaping (String) -> String = { $0 }
    ) {
        precondition(card.brief != nil, "\(card.name) has no brief section")
        self.llm = llm; self.card = card; self.ctx = ctx; self.bc = card.brief!
        self.events = events; self.sanitizerFactory = sanitizerFactory; self.postProcessPart = postProcessPart
    }

    func write(transcript: String, withTitle: Bool) -> Result {
        let trimmed = transcript.trimmingCharacters(in: .whitespacesAndNewlines)
        let briefToks = Self.tokenizePrompt(llm: llm, card: card, prompt: bc.prompt.replacingOccurrences(of: OnePassCard.transcript, with: trimmed))
        let briefFits = !trimmed.isEmpty && briefToks.count + bc.maxTokens + 8 <= ctx
        if withTitle && card.title.source == .transcript && briefFits {
            let titleToks = Self.tokenizePrompt(llm: llm, card: card, prompt: card.title.prompt.replacingOccurrences(of: OnePassCard.transcript, with: trimmed))
            if titleToks.count + card.title.maxTokens + 8 <= ctx {
                defer {
                    if let op = llm as? OnePassLlm { op.hardReset() } else { llm.reset() }
                }
                events(.phase(.generatingTitle, part: 1, totalPartsEst: 1))
                let t = Self.titleCallWithTokens(llm: llm, card: card, ctx: ctx, toks: titleToks, hardResetBefore: true, hardResetAfter: false)
                if let t, !t.isEmpty {
                    events(.titleReady(t))
                }
                let b = briefWithTokens(briefToks, hardResetBefore: false)
                return Result(brief: b, title: t)
            }
        }
        let b = briefFits ? briefWithTokens(briefToks, hardResetBefore: true) : nil
        let t = (withTitle && b != nil) ? title(transcript: trimmed, outline: Self.briefOutline(b!)) : nil
        if b != nil && t == nil {
            if let op = llm as? OnePassLlm { op.hardReset() } else { llm.reset() }
        }
        return Result(brief: b, title: t)
    }

    /// The brief, at most the card's max chars; nil when the prompt does not fit or the reply is blank.
    func brief(_ transcript: String, hardResetBefore: Bool = true) -> String? {
        let trimmed = transcript.trimmingCharacters(in: .whitespacesAndNewlines)
        let toks = Self.tokenizePrompt(llm: llm, card: card, prompt: bc.prompt.replacingOccurrences(of: OnePassCard.transcript, with: trimmed))
        guard !trimmed.isEmpty && toks.count + bc.maxTokens + 8 <= ctx else { return nil }
        return briefWithTokens(toks, hardResetBefore: hardResetBefore)
    }

    private func briefWithTokens(_ toks: [Int], hardResetBefore: Bool) -> String? {
        if hardResetBefore, let op = llm as? OnePassLlm { op.hardReset() } else { llm.reset() }
        guard toks.count + bc.maxTokens + 8 <= ctx, llm.append(toks) >= 0 else { return nil }
        let sampler = bc.sampler ?? card.sampler
        let end = llm.template.end
        let g = bc.guard.map { BriefGuard($0) }
        events(.phase(.writingSummary, part: 1, totalPartsEst: 1))
        let sanitizer = sanitizerFactory()
        var lastEmitNs: UInt64 = 0
        let raw = llm.generateGuarded(maxTokens: bc.maxTokens, stop: end, sampler: sampler, ban: [], guard: g) { piece in
            sanitizer.push(piece)
            let now = DispatchTime.now().uptimeNanoseconds
            if sanitizer.state == .inBody && now &- lastEmitNs >= 75_000_000 {
                lastEmitNs = now
                let snap = sanitizer.snapshot()
                events(.streamUpdate(part: 1, settledBlocks: snap.settledBlocks, activeTail: snap.activeTail, decodedChars: snap.decodedChars))
            }
        }
        let (_, finalDecodedChars) = sanitizer.finishPart()
        let finalSnap = sanitizer.snapshot()
        if finalSnap.state == .inBody {
            events(.streamUpdate(part: 1, settledBlocks: finalSnap.settledBlocks, activeTail: finalSnap.activeTail, decodedChars: finalDecodedChars))
        }
        let trimmed = raw.components(separatedBy: end)[0].trimmingCharacters(in: .whitespacesAndNewlines)
        let cut = trimmed.count > bc.maxChars ? String(trimmed.prefix(bc.maxChars)).trimmingCharacters(in: .whitespacesAndNewlines) : trimmed
        if !cut.isEmpty {
            events(.partReady(part: 1, totalPartsEst: 1, cleanMarkdown: postProcessPart(cut)))
        }
        return cut.isEmpty ? nil : cut
    }

    /// The card's title call, filled from `transcript` or `outline` per its source (never guarded).
    func title(transcript: String, outline: String) -> String? {
        Self.titleCall(llm: llm, card: card, ctx: ctx, transcript: transcript, outline: outline)
    }

    private static let headingLineRx = rx(#"^\s*(?:#{2,6}\s*|#\s+)"#)
    private static let inlineHashesRx = rx(#"#{2,}"#)

    /// A brief as an outline (its anchors and headings dropped), for a card titling from an outline.
    static func briefOutline(_ brief: String) -> String {
        brief.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline).map { line -> String in
            var s = replace(BriefGuard.ts, String(line), "")
            s = replace(headingLineRx, s, "")
            s = replace(inlineHashesRx, s, "")
            return s.trimmingCharacters(in: .whitespacesAndNewlines)
        }.filter { !$0.isEmpty }.joined(separator: "\n")
    }

    private static func tokenizePrompt(llm: ReaderLlm, card: ModelCard, prompt: String) -> [Int] {
        llm.tokenize(llm.template.userFirst, special: true)
            + llm.tokenize(card.withHeader(prompt), special: false)
            + llm.tokenize(llm.template.p2, special: true)
    }

    /// One title call (shared by the one-pass lane and the brief): the card's title prompt with `{outline}` (/`{notes}`)
    /// or `{transcript}` filled per `ModelCard.TitleCard.source`, after the card's header, temperature 0, the title
    /// grammar from the card (excluded characters banned, the reply cut by `ModelCard.TitleCard.clean`); the reply
    /// also ends at the card's `stop` string. When `source == .transcript` exceeds `ctx`, falls back to `longPrompt`
    /// filled with `outline` (returning `nil` if `longPrompt` is nil).
    static func titleCall(llm: ReaderLlm, card: ModelCard, ctx: Int, transcript: String?, outline: String, hardResetBefore: Bool = false, hardResetAfter: Bool = true) -> String? {
        let tc = card.title
        let toks: [Int]
        var usedTranscript = false
        switch tc.source {
        case .outline:
            let cleanOutline = outline.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !cleanOutline.isEmpty else { return nil }
            let filled = tc.prompt.replacingOccurrences(of: "{outline}", with: cleanOutline).replacingOccurrences(of: "{notes}", with: cleanOutline)
            toks = tokenizePrompt(llm: llm, card: card, prompt: filled)
        case .transcript:
            let tx = transcript?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let txFilled = tc.prompt.replacingOccurrences(of: OnePassCard.transcript, with: tx)
            let txToks = tx.isEmpty ? [] : tokenizePrompt(llm: llm, card: card, prompt: txFilled)
            if !tx.isEmpty && txToks.count + tc.maxTokens + 8 <= ctx {
                toks = txToks
                usedTranscript = true
            } else {
                let cleanOutline = outline.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !cleanOutline.isEmpty, let fallback = tc.longPrompt else { return nil }
                let filled = fallback.replacingOccurrences(of: "{outline}", with: cleanOutline).replacingOccurrences(of: "{notes}", with: cleanOutline)
                toks = tokenizePrompt(llm: llm, card: card, prompt: filled)
            }
        }
        return titleCallWithTokens(llm: llm, card: card, ctx: ctx, toks: toks, hardResetBefore: hardResetBefore || !usedTranscript, hardResetAfter: hardResetAfter)
    }

    private static func titleCallWithTokens(llm: ReaderLlm, card: ModelCard, ctx: Int, toks: [Int], hardResetBefore: Bool, hardResetAfter: Bool) -> String? {
        let tc = card.title
        if hardResetBefore, let op = llm as? OnePassLlm { op.hardReset() } else { llm.reset() }
        guard toks.count + tc.maxTokens + 8 <= ctx, llm.append(toks) >= 0 else { return nil }
        var ban = tc.excludeChars.isEmpty ? Set<Int>() : llm.idsContaining(tc.excludeChars).subtracting(llm.template.stopIds)
        if tc.scriptBan { ban.formUnion(llm.idsWhere("title-script", TitleLength.hasForeign)) }
        let end = llm.template.end
        let raw: String
        if let lc = tc.lengthCtl, let op = llm as? OnePassLlm {
            raw = lengthControlled(llm: op, tc: tc, lc: lc, ban: ban)
        } else if ban.isEmpty {
            raw = llm.generateContinue(maxTokens: tc.maxTokens, stop: end, temp: 0) { _ in }
        } else {
            raw = llm.generateGuarded(maxTokens: tc.maxTokens, stop: end, sampler: greedy, ban: ban, guard: nil) { _ in }
        }
        if hardResetAfter {
            if let op = llm as? OnePassLlm { op.hardReset() } else { llm.reset() }
        }
        var reply = raw.components(separatedBy: end)[0]
        if let s = tc.stop {
            let trimmed = String(reply.drop(while: \.isWhitespace))
            reply = trimmed.contains(s) ? trimmed.components(separatedBy: s)[0] : trimmed
        }
        return tc.clean(reply)
    }

    /// Item 245: the title in two greedy phases on the same sequence (twin of Android `BriefWriter.lengthControlled`).
    private static func lengthControlled(llm: OnePassLlm, tc: ModelCard.TitleCard, lc: ModelCard.TitleCard.LengthCtl, ban: Set<Int>) -> String {
        let end = llm.template.end
        let g1 = TitleLength.UpTo(c: lc)
        let first = llm.generateControlled(maxTokens: tc.maxTokens, sampler: greedy, controls: DecodeControls(), ban: ban, seed: 0, guard: g1) { _ in }
        let used = llm.lastTokens.count
        if !g1.reached || first.contains(end) || llm.lastStop || used >= tc.maxTokens { return first }
        let conn = llm.idsWhere("title-conn:" + lc.connectors.joined(separator: "|")) { TitleLength.startsWithConnector($0, lc.connectors) }.subtracting(ban)
        var sp = greedy
        sp.logitBias = Dictionary(uniqueKeysWithValues: conn.map { ($0, -lc.connectorPenalty) })
        let second = llm.generateControlled(maxTokens: tc.maxTokens - used, sampler: sp, controls: DecodeControls(), ban: ban, seed: 0, guard: TitleLength.Ramp(c: lc, prefix: first)) { _ in }
        return first + second
    }

    private static let greedy = ModelCard.Sampler(topK: 1, topP: 1, temp: 0)
}

/// The title's length controller (item 245, `ModelCard.TitleCard.LengthCtl`): twin of Android `TitleLength.kt`.
/// Shared vectors in `tests/golden/title_length_vectors.json`.
enum TitleLength {
    /// Display units: a Han, Kana/Hangul or fullwidth character (U+2E80 and above, except halfwidth forms) is 2, newline 0, else 1.
    static func units(_ t: String) -> Int {
        var n = 0
        for s in t.unicodeScalars {
            let c = s.value
            if c >= 0x2E80 && !(0xFF61...0xFFDC).contains(c) { n += 2 }
            else if c != 0x0A { n += 1 }
        }
        return n
    }

    static func step(_ c: ModelCard.TitleCard.LengthCtl, units: Int) -> GenerationGuardStep {
        if units >= 2 * c.hardStop { return GenerationGuardStep(eosBoost: 0, stop: true) }
        if units < 2 * c.eosFrom || c.boost.isEmpty { return GenerationGuardStep() }
        let idx = min(c.boost.count - 1, (units - 2 * c.eosFrom) / 2)
        return GenerationGuardStep(eosBoost: c.boost[idx], stop: false)
    }

    final class Ramp: GenerationGuard {
        private let c: ModelCard.TitleCard.LengthCtl
        private let prefix: String
        init(c: ModelCard.TitleCard.LengthCtl, prefix: String) { self.c = c; self.prefix = prefix }
        func step(_ text: String) -> GenerationGuardStep { TitleLength.step(c, units: TitleLength.units(prefix + text)) }
    }

    final class UpTo: GenerationGuard {
        private let c: ModelCard.TitleCard.LengthCtl
        private(set) var reached = false
        init(c: ModelCard.TitleCard.LengthCtl) { self.c = c }
        func step(_ text: String) -> GenerationGuardStep {
            if TitleLength.units(text) >= 2 * c.eosFrom { reached = true; return GenerationGuardStep(eosBoost: 0, stop: true) }
            return GenerationGuardStep()
        }
    }

    /// A scalar the title may not hold (Hangul, Kana except ・ U+30FB, Cyrillic, Arabic, Thai, Devanagari).
    static func foreign(_ c: UInt32) -> Bool {
        (0xAC00...0xD7AF).contains(c) || (0x1100...0x11FF).contains(c) || (0x3130...0x318F).contains(c) ||
            (0xA960...0xA97F).contains(c) || (0xD7B0...0xD7FF).contains(c) || (0xFFA0...0xFFDC).contains(c) ||
            (0x3040...0x309F).contains(c) || ((0x30A0...0x30FF).contains(c) && c != 0x30FB) ||
            (0x31F0...0x31FF).contains(c) || (0xFF66...0xFF9F).contains(c) || (0x0400...0x052F).contains(c) ||
            (0x0600...0x06FF).contains(c) || (0x0900...0x097F).contains(c) || (0x0E00...0x0E7F).contains(c)
    }

    static func hasForeign(_ t: String) -> Bool { t.unicodeScalars.contains { foreign($0.value) } }

    static func startsWithConnector(_ t: String, _ connectors: [String]) -> Bool {
        let s = String(t.drop { $0 == " " })
        return !s.isEmpty && connectors.contains { s.hasPrefix($0) }
    }
}
