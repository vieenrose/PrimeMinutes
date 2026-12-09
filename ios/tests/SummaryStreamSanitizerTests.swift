import Foundation

@main
enum SummaryStreamSanitizerTests {
    static func main() {
        testPlanGatingAndSafetyValve()
        testHoldbackAndSpeakerResolution()
        testUnbalancedMarkdown()
        testSettledBlocksAndFlush()
        print("SummaryStreamSanitizerTests: PASS")
    }

    private static func assert(_ cond: Bool, _ msg: String) {
        if !cond { fatalError("FAIL: \(msg)") }
    }

    private static func testPlanGatingAndSafetyValve() {
        let s = SummaryStreamSanitizer()
        s.push("<pl")
        assert(s.state == .awaitingStart, "Partial <plan prefix should stay awaitingStart")
        s.push("an>\n- topic 1\n</plan>\n\n## Summary\nHello")
        assert(s.state == .inBody, "Should transition to inBody after </plan>")
        let (text, _) = s.finishPart()
        assert(text == "## Summary\nHello", "Plan should be stripped: got \(text)")

        // 600-char safety valve
        let s2 = SummaryStreamSanitizer()
        s2.push("<plan>")
        s2.push(String(repeating: "x", count: 605))
        s2.push("## Recovered\nBody")
        assert(s2.state == .inBody, "600-char safety valve should recover at ## ")
    }

    private static func testHoldbackAndSpeakerResolution() {
        let s = SummaryStreamSanitizer(resolveSpeakers: { $0.replacingOccurrences(of: "S1", with: "Alice") })
        s.push("Hello S")
        let snap1 = s.snapshot()
        assert(!snap1.activeTail.contains("S"), "Trailing S should be held back")
        s.push("1 said [01:2")
        let snap2 = s.snapshot()
        assert(snap2.activeTail.contains("Alice"), "S1 should resolve to Alice")
        assert(!snap2.activeTail.contains("[01:2"), "Incomplete [01:2 should be held back")
        s.push("3].")
        let (finalText, _) = s.finishPart()
        assert(finalText == "Hello Alice said [01:23].", "Final text mismatch: \(finalText)")
    }

    private static func testUnbalancedMarkdown() {
        let closed = SummaryStreamSanitizer.closeUnbalancedInlineMarkdown("This is **bold and `code")
        assert(closed == "This is **bold and `code**`", "Should virtually close ** and `")
    }

    private static func testSettledBlocksAndFlush() {
        let s = SummaryStreamSanitizer()
        s.push("## Part 1\n\nFirst paragraph.\n\nSecond")
        let snap = s.snapshot()
        assert(snap.settledBlocks == ["## Part 1", "First paragraph."], "Settled blocks mismatch: \(snap.settledBlocks)")
        assert(snap.activeTail == "Second", "Active tail mismatch: \(snap.activeTail)")
    }
}
