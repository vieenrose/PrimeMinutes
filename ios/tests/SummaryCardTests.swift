import CoreText
import Foundation
import ImageIO

// #102: the summary cut into paragraphs, and what the card of one says.
@main struct SummaryCardTests {
    static func check(_ c: Bool, _ m: String) { if !c { print("FAIL: \(m)"); exit(1) } }
    static func texts(_ s: String) -> [String] { SummaryCard.paragraphs(s).map(\.text) }

    static func main() async throws {
        // Paragraphs.
        check(SummaryCard.paragraphs("甲。\n\n乙。\n丙。\n") == [.init(text: "甲。", spaced: false), .init(text: "乙。", spaced: true), .init(text: "丙。", spaced: false)], "one per line")
        check(texts("## Budget\n\nAgreed.\n\nNext.") == ["## Budget\n\nAgreed.", "Next."], "a heading goes with its text")
        check(texts("To do:\n- a\n- b\n1. c\n\nEnd.") == ["To do:\n- a\n- b\n1. c", "End."], "a list goes with its first line")
        check(texts("- a\n- b") == ["- a\n- b"] && texts("\n \n").isEmpty, "a list alone; nothing")
        let all = "# T\nA [0:01]\n\n- b\n- c\n\nD\r\nE"
        let kept = { (s: String) in s.filter { !$0.isWhitespace } }
        check(kept(texts(all).joined()) == kept(all), "no text is lost")

        // The card.
        let c = SummaryCard(title: " Launch ", paragraph: "We agreed the budget [0:06]. It moves [0:12, 0:18] to March [0:06].")
        check(c?.title == "Launch" && c?.text == "We agreed the budget. It moves to March.", "marks out of the text: \(c?.text ?? "-")")
        check(c?.timesLine == "0:06 · 0:12 · 0:18", "in order, once each: \(c?.timesLine ?? "-")")
        let h = SummaryCard(title: "週會", paragraph: "預算照案通過\u{2060}[1:02:03、1:05:00]。三月上線[59:10]，由王小明負責。")
        check(h?.text == "預算照案通過。三月上線，由王小明負責。" && h?.times == ["1:02:03", "1:05:00", "59:10"], "Han: \(h?.text ?? "-")")
        check(SummaryCard(title: "", paragraph: "Agreed.[0:06]The launch")?.text == "Agreed. The launch", "words stay apart")
        check(SummaryCard(title: "", paragraph: "Version [2] at 10:30")?.text == "Version [2] at 10:30", "only time marks go")
        check(SummaryCard(title: "x", paragraph: "[0:06] [0:12]") == nil, "nothing to read: no card")
        let long = String(repeating: "很長的一段。", count: 2_000)
        check(SummaryCard(title: "", paragraph: long)?.text == long, "a long paragraph is whole")

        check(SummaryCard(title: "A\nB", paragraph: "x")?.title == "A B", "a title is one line of text")

        try await pictures()
        print("SummaryCardTests OK")
    }

    static let notice = "AI 摘要，可能有誤"
    static func set(_ s: String, _ size: Double) -> NSAttributedString {
        NSAttributedString(string: s, attributes: [.init(kCTFontAttributeName as String): CTFontCreateUIFontForLanguage(.system, size, nil)!])
    }
    /// At the largest text the card takes, unless said.
    static func pages(_ title: String, _ text: String, _ times: [String] = [], big: Double = 2) -> SummaryCardPages {
        SummaryCardPages(title: set(title, 20 * big), text: set(text, 17 * big), times: set(times.joined(separator: " · "), 13 * big), name: set("Prime Minutes", 12 * big), notice: set(notice, 12 * big),
                         paper: CGColor(gray: 1, alpha: 1), rule: CGColor(gray: 0.8, alpha: 1))
    }
    /// No picture too tall; every character and every line on exactly one picture, in order.
    static func whole(_ p: SummaryCardPages, _ text: String, _ times: [String], _ what: String) {
        check(p.pages.allSatisfy { $0.height * SummaryCardPages.scale <= 2400 }, "\(what): heights \(p.pages.map(\.height))")
        check(p.pages.flatMap { Array($0.body) } == Array(p.body.indices) && p.pages.flatMap { Array($0.times) } == Array(p.times.indices), "\(what): each line once")
        for (lines, s) in [(p.body, text), (p.times, times.joined(separator: " · "))] {
            var at = 0
            for l in lines { check(l.range.location == at, "\(what): a hole at \(at)"); at = l.range.upperBound }
            check(at == (s as NSString).length, "\(what): all of the text")
        }
        check((p.title + p.body + p.times).allSatisfy { CTLineGetTypographicBounds($0.ct, nil, nil, nil) - CTLineGetTrailingWhitespaceWidth($0.ct) <= SummaryCardPages.inner + 0.5 }, "\(what): within the margins")
    }

    static func pictures() async throws {
        let one = pages("Weekly", "We agreed the budget.", ["0:06"], big: 1)
        whole(one, "We agreed the budget.", ["0:06"], "short")
        check(one.pages.count == 1 && one.spoken(0, title: "Weekly") == "Weekly\nWe agreed the budget.\n0:06\nPrime Minutes\n\(notice)", "one picture, no number: \(one.spoken(0, title: "Weekly"))")

        // A very long paragraph: Han, Latin, list lines, one endless word.
        let long = String(repeating: "很長的一段，預算照案通過。", count: 900) + "\n\n" + String(repeating: "The launch moves to March. ", count: 200) + "\n•  a\n•  b\n" + String(repeating: "x", count: 1_500)
        let p = pages("週會", long, ["0:06", "0:12"]), n = p.pages.count
        whole(p, long, ["0:06", "0:12"], "long paragraph")
        check(n > 10 && (0..<n).allSatisfy { p.spoken($0, title: "").hasSuffix("Prime Minutes  ·  \($0 + 1)/\(n)\n\(notice)") }, "numbered: \(n)")
        check(p.pages.dropLast().allSatisfy { $0.height > 700 }, "pictures are filled")
        let kept = { (s: String) in s.filter { !$0.isWhitespace } }
        let read = (0..<n).map { kept(p.spoken($0, title: "").components(separatedBy: "\n").dropLast(2).joined()) }.joined()
        check(read == kept(long + "0:06 · 0:12"), "read in full, once")

        // A very long title: three lines, the rest told by "…".
        let title = String(repeating: "很長的標題 long title ", count: 200), t = pages(title, long, [])
        whole(t, long, [], "long title")
        check(t.title.count == 3 && t.pages.count < 2 * n, "title in 3 lines: \(t.title.count), \(t.pages.count) pictures")
        let dots = SummaryCardPages.lines(set("…", 40))[0].ct
        func glyphs(_ l: CTLine) -> [CGGlyph] { (CTLineGetGlyphRuns(l) as! [CTRun]).flatMap { r in var g = [CGGlyph](repeating: 0, count: CTRunGetGlyphCount(r)); CTRunGetGlyphs(r, CFRange(), &g); return g } }
        check(glyphs(t.title[2].ct).last == glyphs(dots).last, "and an ellipsis")
        check(SummaryCardPages.lines(set("Weekly", 20), atMost: 3).count == 1, "a short title is one line")

        // A very long list of times goes on in the next pictures.
        let times = (0..<900).map { String(format: "%d:%02d", $0 / 60, $0 % 60) }, m = pages("週會", "短。", times)
        whole(m, "短。", times, "long times")
        check(m.pages.count > 2 && m.pages[0].body.count == 1 && !m.pages[0].times.isEmpty, "times on several pictures: \(m.pages.count)")
        // Around the exact fit, one line more or less.
        for k in 1...60 { let s = Array(repeating: "甲", count: k).joined(separator: "\n"); whole(pages("週會", s, ["0:06"]), s, ["0:06"], "\(k) lines") }

        // The pictures themselves.
        for (i, page) in p.pages.enumerated().prefix(2) {
            let full = p.image(i)!, small = p.image(i, scale: 2)!
            check(full.width == 1080 && full.height <= 2400 && full.height == Int(page.height * 3) && small.width == 720, "size \(full.width)×\(full.height)")
        }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("card-tests-\(getpid())"), old = dir.appendingPathComponent("old.png")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true); try Data([1]).write(to: old)
        defer { try? FileManager.default.removeItem(at: dir) }
        let files = try await p.write(to: dir)
        check(files.count == n && files[0].lastPathComponent == "Prime Minutes 1.png" && !FileManager.default.fileExists(atPath: old.path), "one file per picture, the old ones gone")
        for f in files {
            let s = CGImageSourceCreateWithURL(f as CFURL, nil).flatMap { CGImageSourceCopyPropertiesAtIndex($0, 0, nil) as? [CFString: Any] }
            check(s?[kCGImagePropertyPixelWidth] as? Int == 1080 && (s?[kCGImagePropertyPixelHeight] as? Int ?? 9999) <= 2400, "\(f.lastPathComponent): \(s ?? [:])")
        }
        if let out = ProcessInfo.processInfo.environment["CARD_OUT"] { for f in files.prefix(2) + files.suffix(1) { try? FileManager.default.copyItem(at: f, to: URL(fileURLWithPath: out).appendingPathComponent(f.lastPathComponent)) } }
        let single = try await one.write(to: dir)
        let left = try FileManager.default.contentsOfDirectory(atPath: dir.path)
        check(single.map(\.lastPathComponent) == ["Prime Minutes.png"] && left == ["Prime Minutes.png"], "a new card replaces the old files")
        let stopped = Task { while !Task.isCancelled { await Task.yield() }; return try await p.write(to: dir) }
        stopped.cancel()
        do { _ = try await stopped.value; check(false, "a cancelled share writes nothing") } catch { check(error is CancellationError && !FileManager.default.fileExists(atPath: dir.path), "cancelled: \(error)") }
    }
}
