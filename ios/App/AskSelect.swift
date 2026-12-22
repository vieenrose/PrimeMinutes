import Foundation

/// Ask's choice of excerpts (Android AskEngine.select/routeMeetings/dedupeTags), free of app types so ios/tests can
/// run it. Meeting routing: the `routeMeetings` meetings ranked first by their passages give `routeDepth` candidates
/// per list instead of `perMeeting`, and their passages lead (near-duplicate meetings stole the slots of the one
/// asked about). Then `seeds` best passages (overlapping transcript passages of a meeting merge into one), each
/// widened `widen` times by the transcript chunk after it and the one before it while `budgetTokens` lasts.
enum AskSelect {
    /// Retrieval knobs, model-agnostic (Android AskEngine.Retrieval; same defaults).
    struct Retrieval: Sendable {
        /// budgetTokens: what 8 fused passages used to fill on the median (quality eval 2026-10, "Ask after fixes").
        var maxExcerpts = 8, budgetTokens = 800, perMeeting = 4, seeds = 8, widen = 0
        var routeMeetings = 2, routeDepth = 16
        /// The reciprocal-rank constant of the passage fusion.
        var rrfK: Float = 60
        /// The most of `budgetTokens` the notes may take while transcript excerpts are wanting it (nil: no cap) — 0.15
        /// keeps the context mostly transcript.
        var noteShare: Double? = nil
    }
    /// The tokens of an excerpt's header line (`[[k]] title · m:ss`) and spacing.
    static let headerTokens = 24

    /// One candidate excerpt: `meeting` identifies the meeting, `a`...`b` the utterances of a transcript passage (-1: a note).
    struct Item: Equatable, Sendable {
        var meeting: String, sec: Int, at: Double, text: String, score: Float, a = -1, b = -1
    }

    /// What select needs from the library.
    protocol Transcripts {
        /// A meeting's transcript chunks as indexed, in order.
        func chunks(_ meeting: String) -> [ClosedRange<Int>]
        /// The utterances a...b as one item (score 0), or nil.
        func span(_ meeting: String, _ a: Int, _ b: Int) -> Item?
    }

    /// `prompt`: the text the model reads for an item (speaker labels included): what the budget counts.
    static func select(_ ranked: [Item], _ p: Retrieval, tokens: (String) -> Int, src: Transcripts?, prompt: (Item) -> String = { $0.text }) -> [Item] {
        var out: [Item] = [], cost: [Int] = [], used = 0, noteUsed = 0, capped: [Item] = []
        let noteCap = p.noteShare.map { Int(Double(p.budgetTokens) * $0) }
        func price(_ x: Item) -> Int { tokens(prompt(x)) + headerTokens }
        /// Puts `x` in place of the items at `olds` (indices into out), if the budget allows.
        func replace(_ olds: [Int], _ x: Item) -> Bool {
            let n = price(x), freed = olds.reduce(0) { $0 + cost[$1] }
            if used - freed + n > p.budgetTokens { return false }
            let at = olds.min()!
            for i in olds.sorted(by: >) { out.remove(at: i); cost.remove(at: i) }
            out.insert(x, at: min(at, out.count)); cost.insert(n, at: min(at, cost.count)); used += n - freed
            return true
        }
        func widened(_ x: Item, _ a: Int, _ b: Int) -> Item? { src?.span(x.meeting, a, b).map { var y = $0; y.score = x.score; return y } }
        /// Indices of the excerpts of `m` overlapping or touching the utterances a...b.
        func touching(_ m: String, _ a: Int, _ b: Int) -> [Int] { out.indices.filter { out[$0].meeting == m && out[$0].a >= 0 && out[$0].a <= b + 1 && out[$0].b >= a - 1 } }
        for c in ranked {
            if out.count >= min(p.seeds, p.maxExcerpts) { break }
            // A note and its transcript chunk, or a meeting imported twice, can carry the same words: one excerpt is enough.
            if out.contains(where: { $0.text == c.text }) { continue }
            let near = c.a >= 0 ? touching(c.meeting, c.a, c.b) : []
            if !near.isEmpty {
                if near.count == 1, out[near[0]].a <= c.a, out[near[0]].b >= c.b { continue }   // already inside
                let a = min(c.a, near.map { out[$0].a }.min()!), b = max(c.b, near.map { out[$0].b }.max()!)
                if var w = widened(c, a, b) { w.score = near.map { out[$0].score }.max()!; _ = replace(near, w) }
                continue
            }
            let n = price(c)
            if used + n > p.budgetTokens { continue }
            if c.a < 0, let noteCap { if noteUsed + n > noteCap { capped.append(c); continue }; noteUsed += n }
            out.append(c); cost.append(n); used += n
        }
        /// Second pass: what the transcript excerpts left of the budget goes to the notes the cap skipped.
        func backfill() -> [Item] {
            for c in capped where out.count < p.maxExcerpts {
                let n = price(c)
                if used + n > p.budgetTokens || out.contains(where: { $0.text == c.text }) { continue }
                out.append(c); used += n
            }
            return out
        }
        guard let src else { return backfill() }
        for _ in 0..<p.widen {
            for dir in [1, -1] {
                for x in out {
                    guard let i = out.firstIndex(of: x), x.a >= 0 else { continue }
                    let cs = src.chunks(x.meeting)
                    let r = dir > 0 ? cs.first(where: { $0.upperBound > x.b && $0.lowerBound <= x.b + 1 })
                                    : cs.last(where: { $0.lowerBound < x.a && $0.upperBound >= x.a - 1 })
                    guard let r else { continue }
                    let a = min(x.a, r.lowerBound), b = max(x.b, r.upperBound)
                    let olds = [i] + touching(x.meeting, a, b).filter { $0 != i }
                    let a2 = min(a, olds.map { out[$0].a }.min()!), b2 = max(b, olds.map { out[$0].b }.max()!)
                    if let w = widened(x, a2, b2) { _ = replace(olds, w) }
                }
            }
        }
        return backfill()
    }

    /// Meeting routing: the `n` meetings ranked first by reciprocal-rank fusion (k 60) of two meeting scores — the mean
    /// cosine of its 3 best passages (`dense`, summaries left out) and the sum of its 3 best BM25 scores (`keyword`), each
    /// list given in its meetings' order with their passage scores. Empty when n ≤ 0.
    /// "What did Mark say" (Android AskEngine.retrieve): the meetings `people` (meeting ids where a person the question
    /// names is linked) are routed first, at least one of them; when none of them has a passage, the usual routing.
    static func routeMeetings(dense: [(String, [Float])], keyword: [(String, [Float])], _ n: Int, people: Set<String>) -> Set<String> {
        if !people.isEmpty {
            let r = routeMeetings(dense: dense.filter { people.contains($0.0) }, keyword: keyword.filter { people.contains($0.0) }, max(n, 1))
            if !r.isEmpty { return r }
        }
        return routeMeetings(dense: dense, keyword: keyword, n)
    }

    /// A passage's rank score in the dense list: a note, or a transcript chunk spoken by a person the question names,
    /// gets `bonus` (Android AskEngine.fuse: retrieval only, the excerpts already carry "Mark:").
    static func denseScore(_ score: Float, note: Bool, namedSpeaker: Bool, bonus: Float) -> Float {
        score + (note ? bonus : 0) + (namedSpeaker ? bonus : 0)
    }

    static func routeMeetings(dense: [(String, [Float])], keyword: [(String, [Float])], _ n: Int) -> Set<String> {
        guard n > 0 else { return [] }
        var score: [String: Float] = [:], seen: [String: Int] = [:]
        func add(_ per: [(String, Float)]) {
            // Stable: ties keep the list order (Kotlin's sortedByDescending).
            for (r, e) in per.enumerated().sorted(by: { $0.element.1 != $1.element.1 ? $0.element.1 > $1.element.1 : $0.offset < $1.offset }).enumerated() {
                if seen[e.element.0] == nil { seen[e.element.0] = seen.count }
                score[e.element.0, default: 0] += 1 / (60 + Float(r + 1))
            }
        }
        add(dense.compactMap { m, ss in ss.isEmpty ? nil : (m, ss.sorted(by: >).prefix(3).reduce(0, +) / 3) })
        add(keyword.map { m, ss in (m, ss.sorted(by: >).prefix(3).reduce(0, +)) })
        return Set(score.sorted { $0.value != $1.value ? $0.value > $1.value : seen[$0.key]! < seen[$1.key]! }.prefix(n).map(\.key))
    }

    /// A run of citations naming the same passage twice (`[[x@879]], [[x@879]]`) keeps it once.
    static func dedupeTags(_ text: String) -> String {
        let tag = #"\[\[[^\[\]@]+@\d+\]\]"#
        let run = try! NSRegularExpression(pattern: tag + #"(?:[ \t]*[,，、;；]?[ \t]*"# + tag + ")+")
        let one = try! NSRegularExpression(pattern: tag)
        let ns = text as NSString
        var out = "", last = 0
        for m in run.matches(in: text, range: NSRange(location: 0, length: ns.length)) {
            out += ns.substring(with: NSRange(location: last, length: m.range.location - last))
            let s = ns.substring(with: m.range), sn = s as NSString
            let ts = one.matches(in: s, range: NSRange(location: 0, length: sn.length))
            let tags = ts.map { sn.substring(with: $0.range) }
            var seen = Set<String>(), distinct: [String] = []
            for t in tags where seen.insert(t).inserted { distinct.append(t) }
            if distinct.count == tags.count { out += s } else {
                let sepStart = ts[0].range.location + ts[0].range.length
                out += distinct.joined(separator: sn.substring(with: NSRange(location: sepStart, length: ts[1].range.location - sepStart)))
            }
            last = m.range.location + m.range.length
        }
        return out + ns.substring(from: last)
    }
}

/// Ask answers in the language of the question, not the interface's (Android AskEngine.answerLanguage /
/// asked). Keys are the model card's answer-language keys (`zh-Hans`, `zh-Hant`, `en`).
enum AskLanguage {
    /// The key the answer is written in: the question's language (`MeetingLanguage` on the question); a
    /// question too short or too mixed to tell, or Chinese on a Chinese interface, follows the interface.
    static func answerKey(_ question: String, ui: String) -> String {
        switch MeetingLanguage.detect([question], minUnits: MeetingLanguage.questionUnits) {
        case "en": return "en"
        case "zh": return ui.hasPrefix("zh") ? ui : "zh-Hant"
        default: return ui
        }
    }

    /// The question as the model reads it in a conversation whose system prompt is `system`'s (the first
    /// question's language): followed by the card's word for the answer's language (`ask.answer_in`) when
    /// that differs, so the conversation's cached prefix stays as it is.
    static func asked(_ question: String, ui: String, system: String, answerIn: [String: String]) -> String {
        let q = question.trimmingCharacters(in: .whitespacesAndNewlines)
        let want = answerKey(q, ui: ui)
        return want == system ? q : q + (answerIn[want] ?? "")
    }
}
