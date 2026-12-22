import Foundation

/// Pure parts of Ask's answer handling (no app types, so ios/tests and the XCTest target compile them alone):
/// repairing the model's citations, telling which excerpts an answer cites, keeping the passage that holds the
/// question's rare words among the excerpts, and telling a context overflow from another engine error.
enum AskCite {
    // MARK: - Citation repair

    private static let bracketed = try! NSRegularExpression(pattern: #"[\[【［]{1,2}[ \t]*(\d{1,3}(?:[ \t]*[,，、;；][ \t]*\d{1,3})*)[ \t]*[\]】］]{1,2}"#)

    /// The model's text with every citation written `[[k]]` (run before tag expansion; idempotent).
    /// `known`: the tags of the conversation's excerpts. `current`: this turn's tags.
    /// - a list (`[[1, 2]]`) or full-width brackets (`【4】`) of known tags → one `[[k]]` each;
    /// - a double-bracketed number no excerpt carries, when this turn has a single excerpt, → that excerpt
    ///   (iPhone 17e Q5: `[[4]]` with one excerpt);
    /// - anything else is left as written.
    static func normalize(_ answer: String, known: Set<Int>, current: [Int]) -> String {
        let ns = answer as NSString
        var out = "", last = 0
        for m in bracketed.matches(in: answer, range: NSRange(location: 0, length: ns.length)) {
            let whole = ns.substring(with: m.range)
            let ks = ns.substring(with: m.range(at: 1)).split(whereSeparator: { !$0.isNumber }).compactMap { Int($0) }
            var repaired: String?
            if !ks.isEmpty, ks.allSatisfy(known.contains) {
                repaired = ks.map { "[[\($0)]]" }.joined()
            } else if ks.count == 1, current.count == 1, whole.hasPrefix("[[") || whole.hasPrefix("【") || whole.hasPrefix("［") {
                repaired = "[[\(current[0])]]"
            }
            out += ns.substring(with: NSRange(location: last, length: m.range.location - last)) + (repaired ?? whole)
            last = m.range.location + m.range.length
        }
        return out + ns.substring(from: last)
    }

    // MARK: - Cited excerpts

    struct Ref: Hashable, Sendable {
        let meeting: String, sec: Int
        init(_ meeting: String, _ sec: Int) { self.meeting = meeting.uppercased(); self.sec = sec }
    }

    private static let expanded = try! NSRegularExpression(pattern: #"\[\[([0-9A-Fa-f-]{36})@(\d+)\]\]"#)

    /// The expanded `[[id@sec]]` tags of an answer, in reading order.
    static func tags(in text: String) -> [Ref] {
        let ns = text as NSString
        return expanded.matches(in: text, range: NSRange(location: 0, length: ns.length)).map {
            Ref(ns.substring(with: $0.range(at: 1)), Int(ns.substring(with: $0.range(at: 2))) ?? 0)
        }
    }

    /// The excerpt a tag points to: the exact second, else the nearest excerpt of that meeting, else nil.
    static func resolve(_ tag: Ref, in excerpts: [Ref]) -> Int? {
        let same = excerpts.indices.filter { excerpts[$0].meeting == tag.meeting }
        return same.first { excerpts[$0].sec == tag.sec } ?? same.min { abs(excerpts[$0].sec - tag.sec) < abs(excerpts[$1].sec - tag.sec) }
    }

    /// Indices of the excerpts `answer` cites, each once, in the order first cited: citation n is `cited[n - 1]`.
    static func cited(_ answer: String, excerpts: [Ref]) -> [Int] {
        var out: [Int] = []
        for t in tags(in: answer) { if let i = resolve(t, in: excerpts), !out.contains(i) { out.append(i) } }
        return out
    }

    // MARK: - Rare-word retention

    private static let stopCJK = ["多少", "什麼", "大約", "大概", "怎麼", "怎樣", "哪些", "哪個", "哪裡", "如何", "是否", "可以", "請問", "為什麼", "一下", "我們", "他們", "這個", "那個", "有沒有", "會議", "討論", "提到", "時候", "幾個"]
    private static let stopLatin: Set<String> = ["what", "when", "where", "which", "about", "does", "there", "their", "they", "them", "have", "with", "that", "this", "from", "were", "will", "would", "could", "should", "much", "many", "meeting", "said", "says", "tell", "discussed", "mentioned"]

    private static func isHan(_ c: Character) -> Bool { c.unicodeScalars.first.map { (0x4E00...0x9FFF).contains($0.value) || (0x3400...0x4DBF).contains($0.value) } ?? false }

    /// The question's distinctive strings: three-character CJK runs free of question words, and Latin words of
    /// four letters or more. `fold`: the script/case folding the passages get (the stop words go through it too).
    static func anchors(_ question: String, fold: (String) -> String) -> [String] {
        let stops = stopCJK.map(fold)
        var out: [String] = [], run: [Character] = [], word = ""
        func flush() {
            if run.count >= 3 {
                for i in 0...(run.count - 3) {
                    let g = String(run[i..<(i + 3)])
                    if !stops.contains(where: g.contains), !out.contains(g) { out.append(g) }
                }
            }
            if word.count >= 4, !stopLatin.contains(word), !out.contains(word) { out.append(word) }
            run = []; word = ""
        }
        for c in fold(question).lowercased() {
            if isHan(c) { if !word.isEmpty { flush() }; run.append(c) }
            else if c.isLetter || c.isNumber { if !run.isEmpty { flush() }; word.append(c) }
            else { flush() }
        }
        flush()
        return out
    }

    /// `ranked` with the (at most `top`) passages holding the question's rare strings moved to the front, so that
    /// the token budget cannot drop an exact proper noun that fusion ranked low (iPhone 17e Q2: 轟趴館).
    /// Rare: in at most `maxDF` of the candidates. The others keep their order.
    static func anchored<T>(_ ranked: [T], question: String, fold: (String) -> String, text: (T) -> String, top: Int = 2, maxDF: Int = 3) -> [T] {
        let grams = anchors(question, fold: fold)
        guard !grams.isEmpty, ranked.count > 1 else { return ranked }
        let texts = ranked.map { fold(text($0)).lowercased() }
        var score = [Float](repeating: 0, count: ranked.count)
        for g in grams {
            let at = texts.indices.filter { texts[$0].contains(g) }
            if at.isEmpty || at.count > maxDF { continue }
            for i in at { score[i] += 1 / Float(at.count) }
        }
        let lead = score.indices.filter { score[$0] > 0 }.sorted { score[$0] != score[$1] ? score[$0] > score[$1] : $0 < $1 }.prefix(top)
        return lead.map { ranked[$0] } + ranked.indices.filter { !lead.contains($0) }.map { ranked[$0] }
    }

    /// An English question over transcripts that are mostly not Chinese: the transcript itself leads the context.
    static func transcriptFirst(questionIsEnglish: Bool, transcriptPassages: [String]) -> Bool {
        questionIsEnglish && !transcriptPassages.isEmpty && transcriptPassages.filter { $0.contains(where: isHan) }.count * 2 < transcriptPassages.count
    }

    // MARK: - Errors

    /// The engine's message means the prompt and the answer did not fit the model's context.
    static func isContextError(_ message: String) -> Bool {
        let m = message.lowercased()
        return ["does not fit", "context", "exceed", "too long", "prefill failed"].contains { m.contains($0) }
    }

    /// Seconds left of a job seen at `p0` and, `elapsed` seconds later, at `p` (0...1); nil until the rate shows.
    static func eta(p0: Double, p: Double, elapsed: Double) -> Int? {
        guard elapsed >= 3, p - p0 >= 0.03, p < 1 else { return nil }
        return Int(((1 - p) * elapsed / (p - p0)).rounded(.up))
    }
}
