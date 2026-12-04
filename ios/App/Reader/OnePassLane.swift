import Foundation
import Dispatch

/// The session a one-pass lane drives (Prime6, v6): a `ReaderLlm` that can also decode with the card's whole sampler
/// profile (repeat penalty, DRY, the min-length end-of-turn ban) and forget its KV cache outright.
protocol OnePassLlm: ReaderLlm {
    /// Decode the reply to the sequence so far with `sampler`; the end-of-turn tokens (the template's stop ids) are
    /// banned until the reply holds `minChars` characters (0 = no ban). The reply's tokens join the sequence.
    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, minChars: Int, onToken: (String) -> Void) -> String
    /// Forget the sequence AND the engine's cache: the next append prefills from position 0. A one-pass session never
    /// rewrites positions it already fed (sliding-window graphs, `mfa_set_append_only`), so a new part starts here.
    func hardReset()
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
    private let clock: () -> UInt64
    /// The meeting's expected length (a file's duration), for the head's length range; nil = live (`liveAssumedS`).
    private let expectedSeconds: Int?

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
    /// Every part's reply as written (raw) and the lines it read.
    private(set) var replies: [(raw: String, lines: [Line])] = []
    private var tailToks: [Int] = []
    private var started = false

    init(llm: OnePassLlm, card: ModelCard, expectedSeconds: Int? = nil, events: @escaping (AgentEvent) -> Void = { _ in },
         clock: @escaping () -> UInt64 = { DispatchTime.now().uptimeNanoseconds }) {
        precondition(card.mode == .onePass && card.onePass != nil, "OnePassLane needs a one_pass card")
        self.llm = llm; self.card = card; self.op = card.onePass!; self.events = events; self.clock = clock; self.expectedSeconds = expectedSeconds
    }

    /// Tokens a part may hold before its tail and reply: context − reply − slack − tail, and at most the head plus the
    /// card's `part_tokens` of transcript when it sets one.
    var partLimit: Int {
        let room = op.context - op.maxTokens - op.headroom - tailToks.count
        return op.partTokens > 0 ? min(room, headLen + op.partTokens) : room
    }
    private var headLen = 0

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
        if !partLines.isEmpty { try closePart(last: true) }
        events(.state(.summarizing, ctxMax: op.context))
        let minutes = Self.compose(replies.map { ($0.raw, $0.lines) }, card: op)
        let title = minutes.isEmpty ? nil : self.title(minutes)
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
        let head = llm.tokenize(card.template.userFirst, special: true) + llm.tokenize(op.head.replacingOccurrences(of: "{len}", with: lengthRange(from: startS)), special: false)
        try feed(head, "head")
        headLen = head.count; partLines = []; partChars = 0
    }

    /// Prefill the held turn, closing the part first when it does not fit (cut at the last speaker change).
    private func flush() throws {
        guard !pending.isEmpty else { return }
        let turn = pending; pending = []
        let n = turn.reduce(0) { $0 + $1.toks.count }
        if llm.seqLength + n > partLimit && !partLines.isEmpty { try closePart(last: false); try openPart(from: turn[0].line.startS) }
        if llm.seqLength + n <= partLimit {
            try take(turn.map(\.line), turn.flatMap(\.toks))
            return
        }
        // One turn longer than a whole part: line by line, a part ending between two lines of the same speaker.
        for (l, t) in turn {
            if llm.seqLength + t.count > partLimit && !partLines.isEmpty { try closePart(last: false); try openPart(from: l.startS) }
            try take([l], Array(t.prefix(max(0, partLimit - llm.seqLength))))
        }
    }

    private func take(_ lines: [Line], _ toks: [Int]) throws {
        try feed(toks, "segment")   // the Agent panel counts a part's tokens as its window's
        partLines += lines; partChars += lines.reduce(0) { $0 + $1.render().count + 1 }
    }

    private func feed(_ toks: [Int], _ what: String) throws {
        if toks.isEmpty { return }
        let t0 = clock()
        guard llm.append(toks) >= 0 else { throw ReaderError(description: "one-pass prefill failed (\(what), \(llm.seqLength) + \(toks.count) tokens)") }
        events(.fed(window: replies.count + 1, what: what, tokens: toks.count, ms: Int((clock() - t0) / 1_000_000), ctxTokens: llm.seqLength))
    }

    /// The part's tail, then its reply with the min-length rule; kept raw for `finish`.
    private func closePart(last: Bool) throws {
        try feed(tailToks, "tail")
        let minChars = op.minReplyChars(partChars: partChars)
        let k = replies.count + 1, t0 = clock()
        events(.state(.reading, window: k, ctxTokens: llm.seqLength, ctxMax: op.context))
        let raw = llm.generateProfiled(maxTokens: op.maxTokens, sampler: card.sampler, minChars: minChars) { events(.turnToken(window: k, piece: $0)) }
        events(.turnDone(window: k, reply: raw, kept: 0, ms: Int((clock() - t0) / 1_000_000)))
        replies.append((raw, partLines))
        partLines = []; partChars = 0
        if last { llm.hardReset() }
    }

    // MARK: title

    private func title(_ minutes: String) -> String? {
        llm.hardReset()
        let toks = llm.tokenize(card.template.userFirst, special: true) + llm.tokenize(card.title.render(minutes), special: false) + llm.tokenize(card.template.p2, special: true)
        guard llm.append(toks) >= 0 else { return nil }
        let raw = llm.generateContinue(maxTokens: card.title.maxTokens, stop: card.template.end, temp: card.sampler.temp) { _ in }
        llm.hardReset()
        return Self.cleanTitle(raw, card: card)
    }

    static func cleanTitle(_ raw: String, card: ModelCard) -> String? {
        let first = raw.components(separatedBy: card.template.end)[0].split(whereSeparator: \.isNewline)
            .map(String.init).first { !$0.trimmingCharacters(in: .whitespaces).isEmpty }
        let junk = CharacterSet(charactersIn: "「」\"*# ")
        guard var t = first?.trimmingCharacters(in: .whitespaces).trimmingCharacters(in: junk) else { return nil }
        if let label = card.title.label, find(label, t) { t = replace(label, t, "").trimmingCharacters(in: junk) }
        let cut = ReaderSummarizer.cutTitle(t)
        return cut.isEmpty ? nil : cut
    }

    // MARK: post-processing (pure)

    struct Section: Equatable { var title: String; var body: String }

    /// The parts' replies as one set of minutes: each reply cleaned (`clean`), the topics of every part in order, then
    /// the decisions and the actions of every part, `merge6` over the topics, list markers out of the topics.
    static func compose(_ parts: [(raw: String, lines: [Line])], card op: OnePassCard) -> String {
        var topics: [Section] = [], decided: [String] = [], actions: [String] = []
        for p in parts {
            let text = clean(p.raw, known: p.lines.map { ReaderProtocol.formatTs($0.startS) }, card: op)
            for s in sections(text) {
                let t = s.title.trimmingCharacters(in: .whitespaces)
                if t == op.decided { decided += items(s.body) } else if t == op.actions { actions += items(s.body) } else { topics.append(s) }
            }
        }
        topics = merge6(topics, max: op.maxTopics, join: op.mergeJoin)
        if op.stripLists { topics = topics.map { Section(title: $0.title, body: stripLists($0.body)) } }
        var out: [String] = []
        for s in topics where !s.body.isEmpty || !s.title.isEmpty {
            out.append((s.title.isEmpty ? "" : "## \(s.title)\n\n") + s.body)
        }
        let none = "- 無"
        if !decided.isEmpty || !actions.isEmpty || !topics.isEmpty {
            out.append("## \(op.decided)\n\n" + (decided.isEmpty ? none : decided.joined(separator: "\n")))
            out.append("## \(op.actions)\n\n" + (actions.isEmpty ? none : actions.joined(separator: "\n")))
        }
        return topics.isEmpty && decided.isEmpty && actions.isEmpty ? "" : out.joined(separator: "\n\n")
    }

    /// One reply made safe to show: the end-of-turn and what follows it out, the plan line out (`split_plan`), cut at the
    /// first self-note (a `metaGuard` line, or prose after the actions' list: what a model writes once the ban kept it
    /// going past its natural end), `[m:ss]` repaired against the part's line times (`ReaderProtocol.repairTimestamps`).
    static func clean(_ raw: String, known: [String], card op: OnePassCard, turnEnd: String = "<turn|>") -> String {
        var text = raw.components(separatedBy: turnEnd)[0]
        let ns = text as NSString
        if let m = op.plan.firstMatch(in: text, range: NSRange(location: 0, length: ns.length)) { text = ns.substring(from: m.range.location + m.range.length) }
        var kept: [String] = [], inActions = false, actionItems = 0
        for l in text.components(separatedBy: "\n") {
            let s = l.trimmingCharacters(in: .whitespaces)
            if s.hasPrefix("## ") {
                if inActions && actionItems > 0 { break }   // a new section after the last one: the model kept going
                inActions = s.dropFirst(3).trimmingCharacters(in: .whitespaces) == op.actions
            } else if inActions && !s.isEmpty {
                if isListItem(s) { actionItems += 1 } else if actionItems > 0 { break }
            }
            if let g = op.metaGuard, !s.hasPrefix("##"), find(g, s) { break }
            kept.append(l)
        }
        let repaired = ReaderProtocol.repairTimestamps(kept.joined(separator: "\n"), known: known)
        return repaired.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// `## ` sections in order; text before the first header is an untitled section.
    static func sections(_ text: String) -> [Section] {
        var out: [Section] = [], cur: Section? = nil, lead: [String] = []
        func close() { if var c = cur { c.body = c.body.trimmingCharacters(in: .whitespacesAndNewlines); out.append(c) } }
        for l in text.components(separatedBy: "\n") {
            let s = l.trimmingCharacters(in: .whitespaces)
            if s.hasPrefix("## ") {
                close(); cur = Section(title: String(s.dropFirst(3)).trimmingCharacters(in: .whitespaces), body: "")
            } else if cur != nil { cur!.body += l + "\n" } else { lead.append(l) }
        }
        close()
        let pre = lead.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        return pre.isEmpty ? out : [Section(title: "", body: pre)] + out
    }

    private static let listMarker = rx(#"^\s*(?:[-*•・]|\d{1,2}[.)、])\s+"#)
    static func isListItem(_ s: String) -> Bool { find(listMarker, s) }
    /// A decisions / actions section's items, "- 無" (none) left out.
    static func items(_ body: String) -> [String] {
        body.components(separatedBy: "\n").map { $0.trimmingCharacters(in: .whitespaces) }.filter { s in
            guard !s.isEmpty else { return false }
            let bare = replace(listMarker, s, "").trimmingCharacters(in: CharacterSet(charactersIn: " 。."))
            return bare != "無" && bare != "无" && !bare.isEmpty
        }.map { isListItem($0) ? $0 : "- " + $0 }
    }

    /// List markers taken out of a topic's paragraphs (the topics are prose; lists only in decisions / actions).
    static func stripLists(_ body: String) -> String {
        body.components(separatedBy: "\n").map { replace(listMarker, $0, "") }.joined(separator: "\n")
    }

    /// `merge6` (Android `OnePass.merge`): while there are more than `max` topics, the adjacent pair with the shortest
    /// bodies together (characters; the earliest pair on a tie) becomes one topic: titles joined with `join`, bodies one
    /// after the other. Sentences are never edited.
    static func merge6(_ topics: [Section], max: Int, join: String) -> [Section] {
        var t = topics
        while t.count > Swift.max(1, max) {
            var best = 0
            for k in 1..<(t.count - 1) where t[k].body.count + t[k + 1].body.count < t[best].body.count + t[best + 1].body.count { best = k }
            let a = t[best], b = t[best + 1]
            t[best] = Section(title: [a.title, b.title].filter { !$0.isEmpty }.joined(separator: join),
                              body: [a.body, b.body].filter { !$0.isEmpty }.joined(separator: "\n"))
            t.remove(at: best + 1)
        }
        return t
    }
}
