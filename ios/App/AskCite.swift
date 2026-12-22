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

    /// Words of a question (both scripts) that name nothing: a CJK run is cut around them.
    private static let stopCJK = ["多少", "什麼", "大約", "大概", "怎麼", "怎樣", "如何", "哪些", "哪個", "哪裡", "為何", "何時", "是否", "可以", "請問", "一下", "一天",
        "我們", "他們", "這個", "那個", "有沒有", "會議", "討論", "提到", "時候", "幾個", "最近", "目前", "負責", "決定", "重要", "待辦", "事項", "問題", "沒有", "解決",
        "完成", "話題", "一再", "出現", "需要", "應該", "關於", "內容", "事情", "大家", "公司", "部門", "時間", "地點", "進度", "結論",
        "什么", "大约", "怎么", "怎样", "哪个", "哪里", "为何", "何时", "请问", "我们", "他们", "这个", "那个", "有没有", "会议", "讨论", "时候", "几个", "负责", "决定",
        "待办", "事项", "问题", "没有", "解决", "话题", "出现", "应该", "关于", "内容", "时间", "地点", "进度", "结论", "部门"]
    /// Particles and question characters a name does not hold: a run is cut at them too.
    private static let cutCJK: Set<Character> = Set("的了是有還还在會会要做誰谁哪幾几何嗎吗呢吧啊麼么什怎沒没由之這这那我你他她們们也都")
    private static let stopLatin: Set<String> = Set("""
        about above action actions after again against also answer anything because been before being below between both \
        brief came come comes coming could decide decided decision decisions describe detail details discuss discussed \
        discussion does doing done during each explain from further gave give given gives have having here into item items \
        just keep keeps kept last latest list made main make makes many meeting meetings mention mentioned mentions more \
        most much need needs next only open other ours over owner owners owns please point points propose proposed question \
        questions recent recently said same says should some someone something still such suggest suggested summarize \
        summary take takes talk talked talking tell than that their them then there these they thing things think this \
        those through told topic topics under unresolved until very want wants were what when where whether which while \
        whom whose will with within would your yours
        """.split(whereSeparator: \.isWhitespace).map(String.init))

    static func isHan(_ c: Character) -> Bool { c.unicodeScalars.first.map { (0x4E00...0x9FFF).contains($0.value) || (0x3400...0x4DBF).contains($0.value) } ?? false }

    /// The Latin (and digit) words of a text; Han characters and punctuation separate them.
    private static func latinWords(_ text: String) -> [String] {
        text.split { isHan($0) || !($0.isLetter || $0.isNumber) }.map(String.init)
    }

    /// The question's distinctive strings: three-character CJK runs free of question words and particles, and Latin
    /// words of four letters or more. `fold`: the script/case folding the passages get (the stop words go through it too).
    static func anchors(_ question: String, fold: (String) -> String) -> [String] {
        var q = fold(question).lowercased()
        for w in stopCJK.map(fold) { q = q.replacingOccurrences(of: w, with: " ") }
        let cut = cutCJK.union(cutCJK.flatMap { fold(String($0)) })
        var out: [String] = []
        for run in q.split(whereSeparator: { !isHan($0) || cut.contains($0) }) where run.count >= 3 {
            let cs = Array(run)
            for i in 0...(cs.count - 3) { let g = String(cs[i..<(i + 3)]); if !out.contains(g) { out.append(g) } }
        }
        for w in latinWords(q) where w.count >= 4 && !stopLatin.contains(w) && !out.contains(w) { out.append(w) }
        return out
    }

    /// `ranked` with the (at most `top`) passages holding the question's rare strings moved to the front, so that
    /// the token budget cannot drop an exact proper noun that fusion ranked low (iPhone 17e Q2: 轟趴館).
    /// Rare: in at most `maxDF` of the candidates. The others keep their order. The `routed` meetings' passages and
    /// the others are reordered apart (routed first): an unrouted one never jumps ahead of a routed one.
    static func anchored<T>(_ ranked: [T], question: String, fold: (String) -> String, text: (T) -> String, top: Int = 2, maxDF: Int = 3,
                            routed: (T) -> Bool = { _ in true }) -> [T] {
        let grams = anchors(question, fold: fold)
        guard !grams.isEmpty else { return ranked }
        func lead(_ xs: [T]) -> [T] {
            guard xs.count > 1 else { return xs }
            let texts = xs.map { fold(text($0)).lowercased() }, words = texts.map { Set(latinWords($0)) }
            var score = [Float](repeating: 0, count: xs.count)
            for g in grams {
                // A Latin anchor is a whole word ("art" is not in "party").
                let han = g.contains(where: isHan)
                let at = texts.indices.filter { han ? texts[$0].contains(g) : words[$0].contains(g) }
                if at.isEmpty || at.count > maxDF { continue }
                for i in at { score[i] += 1 / Float(at.count) }
            }
            let first = score.indices.filter { score[$0] > 0 }.sorted { score[$0] != score[$1] ? score[$0] > score[$1] : $0 < $1 }.prefix(top)
            return first.map { xs[$0] } + xs.indices.filter { !first.contains($0) }.map { xs[$0] }
        }
        return lead(ranked.filter(routed)) + lead(ranked.filter { !routed($0) })
    }

    // MARK: - English questions

    /// An English question: the transcript leads the context (summary notes capped at 15 %), whatever the meeting's language.
    static func noteShare(questionIsEnglish: Bool) -> Double? { questionIsEnglish ? 0.15 : nil }

    /// Word (BM25) matches join the ranking when they mean something: a Chinese question, an English one over mostly
    /// non-Chinese passages, or no dense ranking to stand on. An English question's words in a Chinese transcript would
    /// only push up whichever lines happen to hold some English.
    static func usesKeywords(questionIsEnglish: Bool, densePassages: [String]) -> Bool {
        !questionIsEnglish || densePassages.isEmpty || densePassages.filter { $0.contains(where: isHan) }.count * 2 < densePassages.count
    }

    /// Where the keyword list means nothing (`usesKeywords` false), a passage holding one of the question's Latin anchors
    /// as a whole word ("LiteRT") still does: true for such a passage.
    static func holdsLatinAnchor(_ question: String, fold: @escaping (String) -> String) -> (String) -> Bool {
        let want = Set(anchors(question, fold: fold).filter { !$0.contains(where: isHan) })
        return { text in !want.isEmpty && latinWords(fold(text).lowercased()).contains(where: want.contains) }
    }

    /// The answer's system prompt: the English one says that the excerpts may be Chinese.
    static func systemPrompt(_ base: String, answerKey: String) -> String {
        answerKey == "en" ? base + " The excerpts may be in Chinese or English: answer in English from either, citing their tags." : base
    }

    // MARK: - Sources

    /// Positions in this turn's excerpts (the last `excerpts` entries of the `pool`) that the answer did not cite. By
    /// position: a note and a transcript passage at the same second share the id (session@sec).
    static func uncited(excerpts: Int, pool: Int, cited: [Int]) -> [Int] {
        let offset = pool - excerpts
        return (0..<excerpts).filter { !cited.contains($0 + offset) }
    }

    /// The second a citation link points to: `vox://<sec>` (summaries) or `voxask://<id>/<sec>` (answers).
    static func seconds(of url: URL) -> Int? {
        switch url.scheme {
        case "vox": return url.host.flatMap(Int.init)
        case "voxask": return Int(url.lastPathComponent)
        default: return nil
        }
    }

    // MARK: - Errors

    /// The engine says the prompt and the answer did not fit the model's context. Only explicit overflow messages: a
    /// cancelled or failed prefill ("one-pass prefill failed", "context" in an engine error) is not a long question.
    static func isContextError(_ message: String) -> Bool {
        let m = message.lowercased()
        if m.contains("cancel") { return false }
        return ["does not fit", "prompt too long", "prompt is too long", "input token ids are too long", "maximum number of tokens allowed",
                "exceeds the context", "exceeds context", "context window", "context length"].contains { m.contains($0) }
    }

    /// Seconds left of a job seen at `p0` and, `elapsed` seconds later, at `p` (0...1); nil until the rate shows.
    static func eta(p0: Double, p: Double, elapsed: Double) -> Int? {
        guard elapsed >= 3, p - p0 >= 0.03, p < 1 else { return nil }
        return Int(((1 - p) * elapsed / (p - p0)).rounded(.up))
    }
}
