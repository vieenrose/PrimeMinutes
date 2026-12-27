import Foundation

/// "Find and replace" in one meeting: the same text cases as Android's FindReplaceTest, then what only the iPhone does
/// (the screen shows a converted copy, the file keeps its own script) and the meeting's undo.
enum AppLanguage { case test; static let current = AppLanguage.test; var script: ChineseScript { .traditional } }   // OpenCC.swift's TextConv default
/// The fields of Library.swift's Session that a replacement reads or writes (the real one needs the whole app).
struct Session {
    var title: String, summary: String, lines: [Utterance], actionsEdited: String? = nil, derivedActions: String? = nil
    var speakerNames: [String: String]? = nil
    var titleUserSet: Bool? = nil, summaryUserSet: Bool? = nil, linesUserEdited: Bool? = nil
    var actionItems: String? { actionsEdited ?? derivedActions }
}

@main struct FindReplaceTests {
    typealias FR = FindReplace
    nonisolated(unsafe) static var fails = 0, n = 0
    static func eq<T: Equatable>(_ got: T, _ want: T, _ what: String) { n += 1; if got != want { fails += 1; print("FAIL \(what): \(got) != \(want)") } }
    static func src(_ t: String, _ f: FR.Field = .transcript) -> [FR.Source] { [.init(key: .init(field: f, line: 0), text: t)] }
    static func all(_ t: String, _ q: String, _ r: String, inside: Bool = false, _ f: FR.Field = .transcript) -> String {
        FR.replace(t, FR.find(src(t, f), q, insideWords: inside).matches, r)
    }

    static func main() {
        text(); preview(); converted(); meeting(); long()
        if fails > 0 { print("find-replace: \(fails) of \(n) failed"); exit(1) }
        print("find-replace: \(n) checks OK")
    }

    static func text() {
        eq(all("哈哈哈", "哈哈", "X"), "X哈", "overlap: once, from the left")
        eq(all("哈哈哈哈", "哈哈", "X"), "XX", "overlap: two")
        eq(all("banana", "anan", "X", inside: true), "bXa", "overlap: Latin")
        eq(all("ba a a", "a a", "X"), "ba X", "a refused match does not hide the one that overlaps it")
        eq(all("佩用佩付款", "佩", "佩佩"), "佩佩用佩佩付款", "replacement holds the query")
        eq(all("Alipay 與 Alipay", "alipay", "Alipay Pay"), "Alipay Pay 與 Alipay Pay", "replacement holds the query, Latin")
        eq(all("我們用佩付款", "佩", ""), "我們用付款", "empty replacement")
        let t = "佩[12:34]佩 [1:12:34]，12 [0:12, 3:12] 12。"
        eq(all(t, "佩", "支付寶", .summary), "支付寶[12:34]支付寶 [1:12:34]，12 [0:12, 3:12] 12。", "beside time tags")
        eq(all(t, "12", "十二", inside: true, .summary), "佩[12:34]佩 [1:12:34]，十二 [0:12, 3:12] 十二。", "never inside a time tag")
        eq(all("佩[12:34]", "[", "(", .summary), "佩[12:34]", "a tag's bracket")
        eq(all("佩[12:34]", "佩[", "x", .summary), "佩[12:34]", "across a tag's edge")
        eq(all("[2024]", "[2024]", "（2025）"), "（2025）", "a bracketed number is text")
        eq(all("S1 說 S1x", "S1x", "S 級", .summary), "S1 說 S 級", "beside a speaker mark")
        eq(all("S1 決定", "S1", "Mary", .summary), "S1 決定", "speaker mark of the summary")
        eq(all("S1 決定", "S1", "Mary"), "Mary 決定", "spoken text has no such marks")
        let w = "Ali uses Alipay, ali's ALI4 用Ali付", f = FR.find(src(w), "ali")
        eq(f.matches.count, 3, "whole words"); eq(f.insideWords, 2, "inside longer words")
        eq(all(w, "ali", "Bob"), "Bob uses Alipay, Bob's ALI4 用Bob付", "whole words only")
        eq(all(w, "ali", "Bob", inside: true), "Bob uses Bobpay, Bob's Bob4 用Bob付", "inside words when asked")
        eq(all("café caf", "CAFÉ", "café"), "café caf", "accented letters are letters")
        eq(FR.find(src("café caf"), "caf").matches.count, 1, "é continues the word")
        eq(FR.find(src("cafe\u{301}"), "cafe", insideWords: true).matches.count, 0, "a combining accent belongs to its letter")
        eq(all("2024 年 2 個", "2", "3"), "2024 年 3 個", "digits")
        eq(all("IPHONE iphone iPhone", "iphone", "iPhone"), "iPhone iPhone iPhone", "letter case")
        eq(all("👍佩👍", "佩", "👌"), "👍👌👍", "emoji around")
        let u = "佩服他用佩付款，佩很快", ms = FR.find(src(u), "佩").matches
        eq(ms.count, 3, "three")
        eq(FR.replace(u, Array(ms.dropFirst()), "Alipay"), "佩服他用Alipay付款，Alipay很快", "unticked stays")
        eq(FR.replace(u, [], "Alipay"), u, "none ticked")
    }

    static func preview() {
        let t = "## 決議\n- **佩**付款上線 [3:20]\n其他", c = FR.context(t, FR.find(src(t, .summary), "佩").matches[0])
        eq([c.before, c.hit, c.after], ["", "佩", "付款上線 [3:20]"], "its own line, no Markdown marks")
        let l = String(repeating: "一", count: 100) + "佩二", d = FR.context(l, FR.find(src(l), "佩").matches[0])
        eq(d.before, "…" + String(repeating: "一", count: 24), "long run before is cut"); eq(d.after, "二", "after")
    }

    /// Replace `q` by `r` in `stored` as read on a `script` screen: the new stored text.
    static func stored(_ stored: String, _ script: ChineseScript, _ q: String, _ r: String, _ f: FR.Field = .transcript, skip: Int = 0) -> String {
        let on = ScreenScript.of(script), off = ScreenScript.of(script == .traditional ? .simplified : .traditional)
        let show: (FR.Field, String) -> String = { $0 == .transcript ? on.tr($1) : on.gen($1) }
        let a = src(stored, f), b = src(show(f, stored), f)
        let ms = FR.findShown(b, q, insideWords: false) { on.query($0) }.matches.dropFirst(skip)
        let out = FR.apply(stored: a, shown: b, Array(ms), r, show: show, toOther: { off.tr($0) }).texts[a[0].key] ?? stored
        // Whatever is stored, the screen then reads as the preview promised.
        let want = FR.replace(b[0].text, Array(ms), r)
        n += 1; if show(f, out) != want && show(f, out) != show(f, want) { fails += 1; print("FAIL screen after \(q)→\(r): \(show(f, out)) != \(want)") }
        return out
    }

    static func converted() {
        // Simplified file read on a Traditional screen, and the other way: the rest of the line keeps its script.
        eq(stored("这个语音识别很准，语音很清楚", .traditional, "語音", "錄音"), "这个录音识别很准，录音很清楚", "Simplified file, Traditional screen")
        eq(stored("這個語音識別很準，語音很清楚", .simplified, "语音", "录音"), "這個錄音識別很準，錄音很清楚", "Traditional file, Simplified screen")
        eq(stored("這個語音識別很準", .simplified, "語音", "錄音"), "這個錄音識別很準", "query typed in the other script")
        eq(stored("这个语音识别很准，语音很清楚", .traditional, "語音", "錄音", skip: 1), "这个语音识别很准，录音很清楚", "unticked, converted")
        eq(stored("我们用佩付款，这样很快。", .traditional, "佩", "Alipay"), "我们用Alipay付款，这样很快。", "Latin into a converted line")
        eq(stored("我们用佩付款", .traditional, "佩", ""), "我们用付款", "deleted from a converted line")
        eq(stored("會議 [12:34] 用佩付款", .simplified, "佩", "支付宝", .summary), "會議 [12:34] 用支付寶付款", "time tag kept")
        // Word conversions that change the length (generated text: 网络 → 網路, 打印机 → 印表機, 软件 → 軟體).
        for (t, q, r) in [("我们的软件和网络打印机都由佩管理", "佩", "陳經理"), ("佩负责信息安全和内存，佩很忙", "佩", "佩佩"), ("服务器的默认程序由佩写", "佩", "Peggy")] {
            _ = stored(t, .traditional, q, r, .summary)
        }
        eq(stored("我們用佩付款", .traditional, "佩", "支付寶"), "我們用支付寶付款", "same script: as typed")
        // A line without a telling character follows the rest of the meeting.
        let on = ScreenScript.of(.traditional), off = ScreenScript.of(.simplified)
        let a = ["佩付款", "这个会议讨论语音识别", "说明一下"].enumerated().map { FR.Source(key: .init(field: .transcript, line: $0.offset), text: $0.element) }
        let b = a.map { FR.Source(key: $0.key, text: on.tr($0.text)) }
        let r = FR.apply(stored: a, shown: b, FR.find(b, "佩").matches, "支付寶", show: { on.tr($1) }, toOther: { off.tr($0) })
        eq(r.texts, [a[0].key: "支付宝付款"], "neutral line in a Simplified meeting")
    }

    static func meeting() {
        let u = [Utterance(speaker: 0, start: 0, end: 2, text: "佩服大家"), Utterance(speaker: 1, start: 2, end: 5, text: "用佩付款"), Utterance(speaker: 1, start: 5, end: 6, text: "佩")]
        let s = Session(title: "佩上線", summary: "- S1 說佩可用 [0:02]", lines: u, derivedActions: "- 測試佩 [0:05]", speakerNames: ["0": "佩佩"])
        let ms = FR.find(FR.sources(s), "佩").matches
        eq(ms.map(\.key.field.rawValue), [0, 0, 0, 1, 2, 3], "every text of the meeting, in order")
        guard let r = FR.apply(s, shown: s, Array(ms.dropFirst()), "Alipay", script: .traditional) else { fails += 1; print("FAIL nothing applied"); return }
        eq(r.session.lines.map(\.text), ["佩服大家", "用Alipay付款", "Alipay"], "lines"); eq(r.count, 5, "count"); eq(r.lines, true, "lines changed")
        eq([r.session.title, r.session.summary, r.session.actionItems ?? ""], ["Alipay上線", "- S1 說Alipay可用 [0:02]", "- 測試Alipay [0:05]"], "title, summary, actions")
        eq(r.session.lines.map(\.start), u.map(\.start), "starts"); eq(r.session.lines.map(\.end), u.map(\.end), "ends"); eq(r.session.lines.map(\.speaker), u.map(\.speaker), "speakers")
        eq(r.session.speakerNames, s.speakerNames, "speaker names")
        eq([r.session.titleUserSet, r.session.summaryUserSet, r.session.linesUserEdited], [true, true, true], "hand-edit marks")
        // Undo, redo, undo: everything back, marks included.
        let before = SessionTexts(s), after = SessionTexts(r.session)
        var x = r.session; x.lines = s.lines; before.restore(&x, from: after)
        eq(SessionTexts(x), before, "undo"); eq(x.lines.map(\.text), u.map(\.text), "undo lines")
        after.restore(&x, from: before); eq(SessionTexts(x), after, "redo")
        // A summary written since stays; the title still goes back.
        x.summary = "新摘要"; before.restore(&x, from: after)
        eq([x.summary, x.title], ["新摘要", "佩上線"], "undo after a new summary")
        // A line that would be left blank keeps its text and is not counted.
        let d = FR.apply(s, shown: s, FR.find(FR.sources(s), "佩").matches, "", script: .traditional)
        eq(d?.session.lines.map(\.text) ?? [], ["服大家", "用付款", "佩"], "blank refused"); eq(d?.count ?? 0, 5, "blank not counted")
        eq(FR.apply(s, shown: s, [], "x", script: .traditional) == nil, true, "nothing ticked")
    }

    /// Six hours of speech, a line every four seconds, one common character; then the same meeting converted.
    static func long() {
        let on = ScreenScript.of(.traditional), off = ScreenScript.of(.simplified)
        for (what, line) in [("as stored", "我們今天討論佩付款的進度，Alipay 的 API 已經在測試環境 # 上線了，佩服大家"), ("converted", "我们今天讨论佩付款的进度，Alipay 的 API 已经在测试环境 # 上线了，佩服大家")] {
            let a = (0..<5400).map { FR.Source(key: .init(field: .transcript, line: $0), text: line.replacingOccurrences(of: "#", with: "\($0)")) }
            let b = a.map { FR.Source(key: $0.key, text: on.tr($0.text)) }   // on screen already
            var t = Date(); let ms = FR.find(b, "佩").matches; let find = Date().timeIntervalSince(t) * 1000
            t = Date(); let r = FR.apply(stored: a, shown: b, ms, "支付寶", show: { on.tr($1) }, toOther: { off.tr($0) }); let apply = Date().timeIntervalSince(t) * 1000
            print(String(format: "find-replace 6 h %@: %d matches, find %.0f ms, replace %.0f ms", what, ms.count, find, apply))
            eq(ms.count, 10800, "matches"); eq(r.count, 10800, "replaced"); eq(r.texts.values.contains { $0.contains("佩") }, false, "none left")
            n += 1; if find > 1500 || apply > 5000 { fails += 1; print("FAIL too slow") }
        }
    }
}
