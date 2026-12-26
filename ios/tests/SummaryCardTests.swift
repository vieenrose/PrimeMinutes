import Foundation

// #102: the summary cut into paragraphs, and what the card of one says.
@main struct SummaryCardTests {
    static func check(_ c: Bool, _ m: String) { if !c { print("FAIL: \(m)"); exit(1) } }
    static func texts(_ s: String) -> [String] { SummaryCard.paragraphs(s).map(\.text) }

    static func main() {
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

        // Its size.
        check(SummaryCard.scale(height: 800) == 3 && SummaryCard.scale(height: 12_000) == 2 && SummaryCard.scale(height: 1e6) == 1, "scale")
        print("SummaryCardTests OK")
    }
}
