import Foundation
import Dispatch

/// The session a one-pass lane drives (Prime6, v6): a `ReaderLlm` that can also decode with the card's whole sampler
/// profile (repeat penalty, DRY, the min-length end-of-turn ban) and forget its KV cache outright.
protocol OnePassLlm: ReaderLlm {
    /// Decode the reply to the sequence so far with `sampler` (Android `ReaderLlm.generateWith`); `ban` = token ids that
    /// cannot be drawn during this call (the min-length rounds ban the end-of-turn ids, then `##`); `seed` overrides the
    /// card's. The reply's tokens join the sequence.
    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, onToken: (String) -> Void) -> String
    /// The same with a per-token `guard` that can end the call early (`RestartGuard.Online`); the reply goes through
    /// `guard.finish`. A session without streaming (the default) decodes the whole reply, then applies `finish`.
    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, guard g: GenerationGuard, onToken: (String) -> Void) -> String
    /// Whether the last `generateProfiled` ended on an end-of-turn id (the min-length rounds only extend a stopped reply).
    var lastStop: Bool { get }
    /// Forget the sequence AND the engine's cache: the next append prefills from position 0. A one-pass session never
    /// rewrites positions it already fed (sliding-window graphs, `mfa_set_append_only`), so a new part starts here.
    func hardReset()

    // SamplerProfile v2.1 (Prime6 v2, Option C, `OptionCDecoder`): the call with the per-call controls (the `<eos>` mask for a
    // minimum of body characters, the Kana ban), the ids it generated, what the engine's controller did, and the edit of the
    // session's reply (the cache is truncated back to `keep` tokens and the new text appended).
    func generateControlled(maxTokens: Int, sampler: ModelCard.Sampler, controls: DecodeControls, ban: Set<Int>, seed: Int,
                            guard g: GenerationGuard?, onToken: (String) -> Void) -> String
    var lastTokens: [Int] { get }
    var lastCtl: CtlInfo? { get }
    func replaceReply(keep: Int, text: String)
}

extension OnePassLlm {
    // The defaults serve the sessions without the v2.1 engine (the tests' fakes): the plain call, no controls.
    func generateControlled(maxTokens: Int, sampler: ModelCard.Sampler, controls: DecodeControls, ban: Set<Int>, seed: Int,
                            guard g: GenerationGuard?, onToken: (String) -> Void) -> String {
        if let g { return generateProfiled(maxTokens: maxTokens, sampler: sampler, ban: ban, seed: seed, guard: g, onToken: onToken) }
        return generateProfiled(maxTokens: maxTokens, sampler: sampler, ban: ban, seed: seed, onToken: onToken)
    }
    var lastTokens: [Int] { [] }
    var lastCtl: CtlInfo? { nil }
    func replaceReply(keep: Int, text: String) {}

    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, guard g: GenerationGuard, onToken: (String) -> Void) -> String {
        g.finish(generateProfiled(maxTokens: maxTokens, sampler: sampler, ban: ban, seed: seed, onToken: onToken))
    }
}

/// What a one-pass run leaves: the minutes (the meeting's summary; no notes, no actions) and its title.
struct OnePassResult: Equatable {
    var minutes: String
    var title: String?
    var parts: Int
}

/// The one-pass summarizer lane (Android `OnePassLane`), beside the note reader; chosen when the model card's mode is
/// `one_pass` (Prime6). It reads the transcript as ONE user turn per part (`card.onePass.prompt`) and writes the minutes.
///
/// Real time, strictly append-only: lines arrive in order once they are stable (the engine's frozen lines — JobRunner
/// hands over only the settled prefix, never the provisional live edge; `watermark` drops anything older than what was
/// already taken). The prompt head is prefilled at `start`, then each finished speaker turn is prefilled as it ends, so
/// at Stop only the last turn, the prompt tail and the reply remain. A turn is held until its speaker changes, which
/// is what lets a part end at the last speaker change without ever un-feeding a token: when the next turn would not
/// fit (context − reply − headroom − tail), the part is summarized and the KV cache is dropped (`hardReset`) before
/// the next part's head. A turn longer than `pendingMaxTokens` is prefilled line by line (a monologue would otherwise
/// hold the prefill back); a part may then end between two lines of the same speaker.
///
/// Batch (queue, import, re-summarize) runs the same code with every line offered at once: parts of at most the
/// context cut at speaker changes, one reply each with the min-length rule. `finish` then post-processes (plan line
/// out, self-notes cut, `[m:ss]` repaired against each part's lines, parts joined, `merge6`, list markers out of the
/// topics) and asks one TITLE call over the minutes. Not thread-safe: the reader worker calls everything.
final class OnePassLane: LineReader {
    private let llm: OnePassLlm
    private let card: ModelCard
    private let op: OnePassCard
    private let events: (AgentEvent) -> Void
    private let sanitizerFactory: () -> SummaryStreamSanitizer
    private let postProcessPart: (String) -> String
    /// Run the v2.1 guard on the whole reply after it ends (the reference's order) instead of as lines complete: the parity run.
    private let postHocGuard: Bool
    var estimatedParts: Int = 1
    private let clock: () -> UInt64
    /// The meeting's expected length (a file's duration), for the head's length range; nil = live (`liveAssumedS`).
    private let expectedSeconds: Int?

    /// The moments the user marked, in audio seconds (`Bookmarks.promptNote`); none leaves the prompt unchanged.
    var bookmarks: () -> [Double] = { [] }
    /// Marks already written into an earlier part.
    private var noted = 0

    /// A one-pass lane writes no notes.
    var journal: [Note] { [] }

    /// Start time of the newest line taken: older lines (a revision behind the stable edge) are dropped.
    private(set) var watermark = Int.min / 2
    /// The streaming engine's provisional live edge (~5-10 s): lines inside it may still be revised.
    static let revisionWindowS = 10
    private(set) var dropped = 0
    /// The current speaker turn, not prefilled yet, and its tokens.
    private var pending: [(line: Line, toks: [Int])] = []
    /// Lines prefilled into the current part (their times are what the part's reply may cite).
    private(set) var partLines: [Line] = []
    private var partChars = 0
    /// Settled tokens not prefilled yet: appended once they reach `OnePassCard.feedSliceTokens`.
    private var slice: [Int] = []
    /// Tokens in the part so far, prefilled or held in `slice`.
    private var used: Int { llm.seqLength + slice.count }
    /// Every part's reply as written (raw) and the lines it read.
    private(set) var replies: [(raw: String, lines: [Line])] = []
    private var tailToks: [Int] = []
    private var started = false

    init(llm: OnePassLlm, card: ModelCard, expectedSeconds: Int? = nil, events: @escaping (AgentEvent) -> Void = { _ in },
         sanitizerFactory: @escaping () -> SummaryStreamSanitizer = { SummaryStreamSanitizer() },
         postProcessPart: @escaping (String) -> String = { $0 },
         postHocGuard: Bool = false,
         clock: @escaping () -> UInt64 = { DispatchTime.now().uptimeNanoseconds }) {
        precondition(card.mode == .onePass && card.onePass != nil, "OnePassLane needs a one_pass card")
        self.llm = llm; self.card = card; self.op = card.onePass!; self.events = events; self.sanitizerFactory = sanitizerFactory; self.postProcessPart = postProcessPart; self.postHocGuard = postHocGuard; self.clock = clock; self.expectedSeconds = expectedSeconds
    }

    /// Tokens a part may hold before its tail and reply: context − reply − slack − tail, and at most the head plus the
    /// card's `part_tokens` of transcript when it sets one.
    var partLimit: Int {
        let room = op.context - op.maxTokens - op.headroom - tailToks.count
        return op.partTokens > 0 ? min(room, headLen + op.partTokens) : room
    }
    private var headLen = 0

    /// Called before each piece of work of a line: a prefill slice, a token of a reply, a round that extends it. It may block
    /// (`ReaderAside`), so that a long turn or the end of a part stops within one slice.
    var hold: () -> Void = {}

    /// Prefill the first part's prompt head.
    func start() throws {
        tailToks = llm.tokenize(op.tail.replacingOccurrences(of: "{len}", with: lengthRange(from: 0)), special: false) + llm.tokenize(card.template.p2, special: true)
        started = true
        try openPart(from: 0)
        events(.state(.listening, window: 1, ctxTokens: llm.seqLength, windowMax: partLimit, ctxMax: op.context))
    }

    func offer(_ line: Line) throws {
        guard started else { throw ReaderError(description: "start() first") }
        // A line starting more than the provisional window before the newest one taken can only be settled content
        // offered again (a revision behind the stable edge, a resume's prefix): never fed twice. Overlapping speakers'
        // lines may start a little out of order, hence the window rather than a strict order.
        guard line.startS + Self.revisionWindowS >= watermark else { dropped += 1; return }
        watermark = max(watermark, line.startS)
        if let last = pending.last, last.line.speaker != line.speaker { try flush() }   // the previous turn is over
        pending.append((line, llm.tokenize(line.render() + "\n", special: false)))
        if pending.reduce(0, { $0 + $1.toks.count }) > op.pendingMaxTokens { try flush() }
    }

    /// End of the meeting: the last turn, the last part's reply, the post-processing and the title.
    func finish() throws -> OnePassResult {
        guard started else { throw ReaderError(description: "start() first") }
        try flush()
        if !partLines.isEmpty { try closePart(last: true, until: .max) }
        events(.state(.summarizing, ctxMax: op.context))
        let minutes = Self.compose(replies.map { ($0.raw, $0.lines) }, card: op, turnEnd: card.template.end)
        let totalParts = max(estimatedParts, replies.count)
        events(.phase(.generatingTitle, part: replies.count, totalPartsEst: totalParts))
        let title = minutes.isEmpty ? nil : self.title(minutes)
        if let title, !title.isEmpty {
            events(.titleReady(title))
        }
        if card.title.source == .transcript && title == nil { llm.hardReset() }
        events(.phase(.finalizing, part: replies.count, totalPartsEst: totalParts))
        events(.state(.done))
        return OnePassResult(minutes: minutes, title: title, parts: replies.count)
    }

    // MARK: parts

    private func lengthRange(from startS: Int) -> String {
        let s = expectedSeconds.map { max(0, $0 - startS) } ?? op.liveAssumedS
        return op.lengthRange(seconds: s)
    }

    /// A fresh cache with the prompt head (its length range is fixed for the whole part: the cached prefix stays valid).
    private func openPart(from startS: Int) throws {
        llm.hardReset()
        slice.removeAll(keepingCapacity: true)
        let head = llm.tokenize(card.template.userFirst, special: true) + llm.tokenize(op.head.replacingOccurrences(of: "{len}", with: lengthRange(from: startS)), special: false)
        slice += head
        headLen = head.count; partLines = []; partChars = 0
        try feedExactSlices()
    }

    /// Prefill the held turn, closing the part first when it does not fit (cut at the last speaker change).
    private func flush() throws {
        guard !pending.isEmpty else { return }
        let turn = pending; pending = []
        let n = turn.reduce(0) { $0 + $1.toks.count }
        if used + n > partLimit && !partLines.isEmpty { try closePart(last: false, until: turn[0].line.startS); try openPart(from: turn[0].line.startS) }
        if used + n <= partLimit {
            try take(turn.map(\.line), turn.flatMap(\.toks))
            return
        }
        // One turn longer than a whole part: line by line, a part ending between two lines of the same speaker.
        for (l, t) in turn {
            if used + t.count > partLimit && !partLines.isEmpty { try closePart(last: false, until: l.startS); try openPart(from: l.startS) }
            try take([l], Array(t.prefix(max(0, partLimit - used))))
        }
    }

    private func take(_ lines: [Line], _ toks: [Int]) throws {
        slice += toks
        partLines += lines; partChars += lines.reduce(0) { $0 + $1.render().count + 1 }
        try feedExactSlices()
    }

    private func feedExactSlices() throws {
        let step = op.feedSliceTokens
        if step <= 0 { try feedSlice(); return }
        while slice.count >= step {
            let block = Array(slice.prefix(step))
            slice.removeFirst(step)
            try feed(block, "segment")   // the Agent panel counts a part's tokens as its window's
        }
    }

    private func feedSlice() throws {
        guard !slice.isEmpty else { return }
        let t = slice; slice.removeAll(keepingCapacity: true)
        try feed(t, "segment")   // the Agent panel counts a part's tokens as its window's
    }

    private func feed(_ toks: [Int], _ what: String) throws {
        if toks.isEmpty { return }
        hold()
        let t0 = clock()
        guard llm.append(toks) >= 0 else { throw ReaderError(description: "one-pass prefill failed (\(what), \(llm.seqLength) + \(toks.count) tokens)") }
        events(.fed(window: replies.count + 1, what: what, tokens: toks.count, ms: Int((clock() - t0) / 1_000_000), ctxTokens: llm.seqLength))
    }

    /// The part's tail, then its reply with the min-length rule; kept raw for `finish`.
    private func closePart(last: Bool, until: Int) throws {
        try feedSlice()
        let due = bookmarks().sorted().dropFirst(noted).prefix { $0 < Double(until) }
        noted += due.count
        if let note = Bookmarks.promptNote(times: Array(due), lineStarts: partLines.map(\.startS), format: ReaderProtocol.formatTs) {
            let t = llm.tokenize(note, special: false)
            if llm.seqLength + t.count + tailToks.count + op.maxTokens <= op.context { try feed(t, "tail") }
        }
        try feed(tailToks, "tail")
        let minChars = op.minReplyChars(partChars: partLines.map { $0.render() }.joined(separator: "\n").count)
        let k = replies.count + 1, t0 = clock()
        let totalParts = max(estimatedParts, k)
        events(.state(.reading, window: k, ctxTokens: llm.seqLength, ctxMax: op.context))
        let sanitizer = sanitizerFactory()
        var lastEmitNs: UInt64 = 0
        var emittedPhase: SummaryPhase? = nil
        let prefillToks = llm.seqLength
        let raw = generatePart(minChars: minChars, onContinuation: { self.hold(); sanitizer.resumeContinuation() }) { piece in
            self.hold()
            events(.turnToken(window: k, piece: piece))
            let prevState = sanitizer.state
            let nextState = sanitizer.push(piece)
            if nextState != prevState {
                if nextState == .inPlan && emittedPhase != .structuring {
                    emittedPhase = .structuring
                    events(.phase(.structuring, part: k, totalPartsEst: totalParts, prefillTokens: prefillToks))
                } else if nextState == .inBody && emittedPhase != .writingSummary {
                    emittedPhase = .writingSummary
                    events(.phase(.writingSummary, part: k, totalPartsEst: totalParts, prefillTokens: prefillToks))
                }
            }
            let now = DispatchTime.now().uptimeNanoseconds
            if nextState == .inBody && now &- lastEmitNs >= 75_000_000 {
                lastEmitNs = now
                let snap = sanitizer.snapshot()
                events(.streamUpdate(part: k, settledBlocks: snap.settledBlocks, activeTail: snap.activeTail, decodedChars: snap.decodedChars))
            }
        }
        let (_, finalDecodedChars) = sanitizer.finishPart()
        let finalSnap = sanitizer.snapshot()
        if finalSnap.state == .inBody {
            events(.streamUpdate(part: k, settledBlocks: finalSnap.settledBlocks, activeTail: finalSnap.activeTail, decodedChars: finalDecodedChars))
        }
        let cleanedPart = postProcessPart(op.postProc == .v2NoCap
            ? PostProcV2.partProse(SelfNotes.strip(raw.components(separatedBy: card.template.end)[0]), maxTopics: op.maxTopics, join: op.mergeJoin).prose
            : Self.cleanPart(raw, known: partLines.map { ReaderProtocol.formatTs($0.startS) }, card: op, turnEnd: card.template.end).minutes)
        events(.partReady(part: k, totalPartsEst: totalParts, cleanMarkdown: cleanedPart))
        events(.turnDone(window: k, reply: raw, kept: 0, ms: Int((clock() - t0) / 1_000_000)))
        replies.append((raw, partLines))
        partLines = []; partChars = 0
        if last && card.title.source != .transcript { llm.hardReset() }
    }

    /// One part's reply with the ML07G minimum-length rule (Android `OnePassLane.generatePart`, integration note §12 Q8,
    /// onepass_summary.py): the reply as the model ends it; while it stopped below `minChars` body characters (anchors
    /// and plan excluded), up to `minRounds` rounds of (1) a continuation with the end-of-turn ids banned for
    /// max(48, 1.1 × the missing characters) tokens, `##` banned too once every plan item has its section, (2) a
    /// 300-token continuation without the ban. The meta guard cuts an appended self-note and ends the reply.
    /// With the card's opt-in `restart_guard` (v1, onepass_v6_guard.py): a restart already inside the first reply is cut and
    /// the reply is final (no extension); a restart inside a continuation is cut from the reply so far and ends it too.
    /// Where the restart guard cut the last part's reply (`pass1:<reason>` / `ext:<reason>`), or nil. Diagnostics and tests.
    private(set) var lastRestartCut: String?

    /// What `OptionCDecoder` did for each closed part (SamplerProfile v2.1 cards; diagnostics, the parity run).
    private(set) var optionCInfo: [OptionCDecoder.Info] = []

    /// The part's reply under SamplerProfile v2.1 (`OptionCDecoder`); the session's cache holds the part's prompt.
    private func generatePartV21(onContinuation: () -> Void, onToken: (String) -> Void) -> String {
        let d = OptionCDecoder(llm: llm, card: card, op: op, postHoc: postHocGuard)
        lastRestartCut = nil
        let raw = d.decode(partText: partLines.map { $0.render() }.joined(separator: "\n"), known: partLines.map { ReaderProtocol.formatTs($0.startS) },
                           onToken: onToken, beforeRound: onContinuation)
        if let i = d.info { optionCInfo.append(i); lastRestartCut = i.cut }
        return raw
    }

    private func generatePart(minChars: Int, onContinuation: () -> Void = {}, onToken: (String) -> Void) -> String {
        if op.restartGuard == .v21 { return generatePartV21(onContinuation: onContinuation, onToken: onToken) }
        let end = card.template.end, seed0 = card.sampler.seed
        lastRestartCut = nil
        func before(_ t: String) -> String { t.components(separatedBy: end)[0] }
        var raw: String
        if op.restartGuard == .v1 {
            // Checked as each line completes: the engine stops at the first restart line instead of writing the second draft.
            let g = RestartGuard.Online()
            raw = before(llm.generateProfiled(maxTokens: op.maxTokens, sampler: card.sampler, ban: [], seed: seed0, guard: g, onToken: onToken))
            if let why = g.cutReason {
                lastRestartCut = "pass1:\(why)"
                StatusLog.add("trace restart guard cut the first reply (\(why)\(g.stopped ? ", generation stopped there" : ""))")
                return raw
            }
        } else {
            raw = before(llm.generateProfiled(maxTokens: op.maxTokens, sampler: card.sampler, ban: [], seed: seed0, onToken: onToken))
        }
        var stopped = llm.lastStop
        if !stopped || minChars <= 0 || Self.bodyChars(raw) >= minChars { return raw }
        for it in 0..<op.minRounds {
            if !stopped || Self.bodyChars(raw) >= minChars { break }
            var cut = false
            for ban in [true, false] {
                onContinuation()
                let full = Self.sectionCount(raw) >= Self.planItems(raw)
                let ids = (ban ? op.banUntilMin : []).union(full ? op.banSectionAfterPlan : [])
                let n = ban ? max(48, Int(1.1 * Double(minChars - Self.bodyChars(raw)))) : 300
                let new = before(llm.generateProfiled(maxTokens: n, sampler: card.sampler, ban: ids, seed: seed0 + 1000 * it + (ban ? 1 : 0), onToken: onToken))
                let (kept, hit) = Self.metaGuard(new, op.metaGuard)
                if hit { raw = Self.dropDividers(raw + kept); stopped = true; cut = true; break }
                if let r = op.restartGuard.apply(raw + new) {   // after the meta guard, as upstream (it takes precedence)
                    lastRestartCut = "ext:\(r.reason)"
                    StatusLog.add("trace restart guard cut the continuation (\(r.reason))")
                    raw = RestartGuard.pyRstrip(r.text); stopped = true; cut = true; break
                }
                raw += new
                stopped = !ban && llm.lastStop
            }
            if cut { break }
        }
        return raw
    }

    // MARK: title

    /// One title call (distill/v5_title.py): the card's title prompt over the minutes' outline (`- 標題：首句` lines),
    /// temperature 0, the card's title grammar applied (excluded chars banned while sampling, then `TitleCard.clean`).
    private func title(_ minutes: String) -> String? {
        if card.title.source == .transcript {
            let tx = replies.flatMap(\.lines).map { $0.render() }.joined(separator: "\n")
            return BriefWriter.titleCall(llm: llm, card: card, ctx: op.context, transcript: tx, outline: BriefWriter.briefOutline(minutes))
        }
        let outline = Self.titleOutline(minutes)
        guard !outline.isEmpty else { return nil }
        return BriefWriter.titleCall(llm: llm, card: card, ctx: op.context, transcript: nil, outline: outline)
    }

    // MARK: post-processing (pure, Android `OnePass`)

    struct Section: Equatable { var title: String; var body: String }

    private static let planRx = rx(#"^\s*(# ?計畫[：:][^\n]*)\n+"#)
    private static let anchorRx = rx(#"\s*\[[\d:, ]+\]"#)

    /// Upstream `split_plan`: the plan line (`# 計畫：…`) and the summary without it.
    static func splitPlan(_ text: String) -> (plan: String?, body: String) {
        let ns = text as NSString
        guard let m = planRx.firstMatch(in: text, range: NSRange(location: 0, length: ns.length)) else { return (nil, text) }
        return (ns.substring(with: m.range(at: 1)), ns.substring(from: m.range.location + m.range.length).trimmingCharacters(in: .whitespacesAndNewlines))
    }
    /// Upstream `nch`: the reply's characters without the plan line and without `[m:ss]` anchors.
    static func bodyChars(_ text: String) -> Int { replace(anchorRx, splitPlan(text).body, "").count }
    /// Plan items (`；` + 1), or 6 without a plan line.
    static func planItems(_ text: String) -> Int { splitPlan(text).plan.map { $0.filter { $0 == "；" }.count + 1 } ?? 6 }
    static func sectionCount(_ text: String) -> Int {
        splitPlan(text).body.components(separatedBy: "\n").filter { $0.hasPrefix("##") && $0.dropFirst(2).first?.isWhitespace == true }.count
    }
    /// Upstream meta guard on a continuation: on a match, `new` up to the last newline before it (nothing when none).
    static func metaGuard(_ new: String, _ guardRx: NSRegularExpression?) -> (String, Bool) {
        let ns = new as NSString
        guard let g = guardRx, let m = g.firstMatch(in: new, range: NSRange(location: 0, length: ns.length)) else { return (new, false) }
        let head = ns.substring(to: m.range.location)
        guard let nl = head.range(of: "\n", options: .backwards) else { return ("", true) }
        return (String(head[..<nl.upperBound]).replacingOccurrences(of: #"\s+$"#, with: "", options: .regularExpression), true)
    }
    /// Trailing markdown dividers left by a meta cut (`---`, `***`, `___`).
    static func dropDividers(_ text: String) -> String {
        text.replacingOccurrences(of: #"\s+$"#, with: "", options: .regularExpression)
            .replacingOccurrences(of: #"(?:\n\s*(?:-{3,}|\*{3,}|_{3,})\s*)+$"#, with: "", options: .regularExpression)
    }

    /// The parts' replies as minutes: each part cleaned (`cleanPart`: plan out, anchors repaired, merge6, lists out),
    /// then joined in order with a blank line (`v5_budget_merge merge`).
    static func compose(_ parts: [(raw: String, lines: [Line])], card op: OnePassCard, turnEnd: String) -> String {
        if op.postProc == .v2NoCap {   // the Option C chain: merge6 per part, then merge_meeting without a ceiling
            let proses = parts.map { PostProcV2.partProse(SelfNotes.strip($0.raw.components(separatedBy: turnEnd)[0]), maxTopics: op.maxTopics, join: op.mergeJoin).prose }
                .filter { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
            return PostProcV2.mergeMeeting(proses).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        return parts.map { cleanPart($0.raw, known: $0.lines.map { ReaderProtocol.formatTs($0.startS) }, card: op, turnEnd: turnEnd).minutes }
            .filter { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }.joined(separator: "\n\n")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// A part's reply made into minutes: cut at end-of-turn, plan line removed, timestamps checked against the part's
    /// line times (`ReaderProtocol.repairTimestamps`), merge6, list markers out.
    static func cleanPart(_ raw: String, known: [String], card op: OnePassCard, turnEnd: String) -> (plan: String?, minutes: String) {
        let (plan, body) = splitPlan(SelfNotes.strip(raw.components(separatedBy: turnEnd)[0]).trimmingCharacters(in: .whitespacesAndNewlines))
        var t = ReaderProtocol.repairTimestamps(body, known: known)
            .replacingOccurrences(of: #"[ \t]+([。，、；：！？.,;:!?])"#, with: "$1", options: .regularExpression)
        t = merge(t, maxTopics: op.maxTopics, join: op.mergeJoin)
        if op.stripLists { t = stripLists(t) }
        let lines = t.components(separatedBy: "\n").map { $0.replacingOccurrences(of: #"\s+$"#, with: "", options: .regularExpression) }
        return (plan, lines.joined(separator: "\n").replacingOccurrences(of: #"\n{3,}"#, with: "\n\n", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines))
    }

    /// The text before the first `## ` heading and the sections (Android `OnePass.sections`).
    static func sections(_ text: String) -> (pre: String, sections: [Section]) {
        var pre = "", out: [Section] = [], head: String? = nil, body = ""
        func close() { if let h = head { out.append(Section(title: h, body: body.trimmingCharacters(in: .whitespacesAndNewlines))) }; body = "" }
        for l in text.components(separatedBy: "\n") {
            if l.hasPrefix("## ") { close(); head = String(l.dropFirst(3)).trimmingCharacters(in: .whitespaces) }
            else if head == nil { pre += l + "\n" } else { body += l + "\n" }
        }
        close()
        return (pre.trimmingCharacters(in: .whitespacesAndNewlines), out)
    }

    private static let listMarker = rx(#"^\s*(?:[-*•‧·]|\d{1,2}[.、)）]|[（(]\d{1,2}[)）])\s+"#)
    /// List markers removed (the item's text stays, as a sentence of its section).
    static func stripLists(_ text: String) -> String {
        text.components(separatedBy: "\n").map { replace(listMarker, $0, "") }.joined(separator: "\n")
    }

    /// merge6's section length: characters without whitespace and without `[m:ss]` anchors (§12 Q9).
    static func len(_ s: Section) -> Int { replace(anchorRx, s.body, "").filter { !$0.isWhitespace }.count }

    /// merge6 (§12 Q9) on a part: while there are more than `maxTopics` sections, the adjacent pair with the smallest
    /// combined `len` (the earliest pair on a tie) becomes one section titled `A；B` (`join`), paragraphs in order.
    static func merge(_ text: String, maxTopics: Int = 6, join: String = "；") -> String {
        let (pre, s0) = sections(text)
        let secs = merge6(s0, max: maxTopics, join: join)
        let body = secs.map { "## \($0.title)" + ($0.body.isEmpty ? "" : "\n\n\($0.body)") }.joined(separator: "\n\n")
        return [pre, body].filter { !$0.isEmpty }.joined(separator: "\n\n")
    }
    static func merge6(_ topics: [Section], max: Int, join: String) -> [Section] {
        var t = topics
        while t.count > Swift.max(1, max) {
            var best = 0
            for k in 1..<(t.count - 1) where len(t[k]) + len(t[k + 1]) < len(t[best]) + len(t[best + 1]) { best = k }
            let a = t[best], b = t[best + 1]
            t[best] = Section(title: a.title + join + b.title, body: [a.body, b.body].filter { !$0.isEmpty }.joined(separator: "\n\n"))
            t.remove(at: best + 1)
        }
        return t
    }

    /// `v5_title.outline`: `- 標題：首句` per `##` section (決定 / 待辦 skipped), anchors out, first sentence.
    static func titleOutline(_ minutes: String) -> String {
        let r = try! NSRegularExpression(pattern: #"^##\s*(.+)\n+([^\n]*)"#, options: [.anchorsMatchLines])
        let ns = minutes as NSString
        return r.matches(in: minutes, range: NSRange(location: 0, length: ns.length)).compactMap { m -> String? in
            let t = ns.substring(with: m.range(at: 1)).trimmingCharacters(in: .whitespaces)
            if t.hasPrefix("決定") || t.hasPrefix("待辦") { return nil }
            let first = ns.substring(with: m.range(at: 2)).replacingOccurrences(of: #"\[[\d:]+\]"#, with: "", options: .regularExpression)
            return "- \(t)：" + first.components(separatedBy: "。")[0].trimmingCharacters(in: .whitespaces)
        }.joined(separator: "\n")
    }

    /// The title grammar `root ::= [^\n#\[\]「」"]{4,36}` applied after the fact: the reply up to its first excluded
    /// character, at most 36 characters, nil under 4.
    static func titleOf(_ reply: String) -> String? {
        let t = String(String(reply.prefix { !"\n#[]「」\"".contains($0) }).prefix(36)).trimmingCharacters(in: .whitespaces)
        return t.count >= 4 ? t : nil
    }
}
