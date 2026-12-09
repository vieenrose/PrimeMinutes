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
        assert(s.state == .inPlan, "Partial <plan prefix should transition to inPlan early")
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

        // Outline: untagged plan guard
        let s3 = SummaryStreamSanitizer()
        s3.push("Outline: internal\n## Real\nText")
        let (t3, _) = s3.finishPart()
        assert(t3 == "## Real\nText", "Outline: should be stripped: got \(t3)")

        // finishPart() ## recovery
        let s4 = SummaryStreamSanitizer()
        s4.push("<plan>unclosed\n## Saved\nContent")
        let (t4, _) = s4.finishPart()
        assert(t4 == "## Saved\nContent", "finishPart should recover ## from unclosed plan: got \(t4)")

        // Non-plan `<` recovery (`<10% growth`)
        let s5 = SummaryStreamSanitizer()
        s5.push("<")
        s5.push("10% growth")
        assert(s5.state == .inBody, "Non-plan `<10% growth` should recover to inBody")
        let (t5, _) = s5.finishPart()
        assert(t5 == "<10% growth", "Expected `<10% growth`, got \(t5)")

        // <plan> containing <10% should stay inPlan until </plan>
        let s6 = SummaryStreamSanitizer()
        s6.push("<plan><10% growth</plan>## Real")
        let (t6, _) = s6.finishPart()
        assert(t6 == "## Real", "Expected `## Real`, got \(t6)")

        // Indented * bullet + resumeContinuation
        let indentedBullet = SummaryStreamSanitizer.closeUnbalancedInlineMarkdown("  * indented item")
        assert(indentedBullet == "  * indented item", "Indented bullet should not close as italic: got \(indentedBullet)")

        let s7 = SummaryStreamSanitizer(stopToken: "<turn|>")
        s7.push("Part A<turn|>")
        s7.resumeContinuation()
        s7.push(" Part B")
        let (t7, _) = s7.finishPart()
        assert(t7 == "Part A Part B", "Continuation after stopToken failed: got \(t7)")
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
        assert(closed == "This is **bold and `code`**", "Should virtually close ` and **")

        let bullet = SummaryStreamSanitizer.closeUnbalancedInlineMarkdown("* bullet item")
        assert(bullet == "* bullet item", "Bullet * should not be closed as italic: got \(bullet)")

        let s = SummaryStreamSanitizer(stopToken: "<turn|>")
        s.push("Hello world<turn")
        assert(!s.snapshot().activeTail.contains("<turn"), "Stop token prefix should be held back")
        s.push("|>")
        let (finalText, _) = s.finishPart()
        assert(finalText == "Hello world", "Stop token should be stripped: got \(finalText)")
    }

    private static func testSettledBlocksAndFlush() {
        let s = SummaryStreamSanitizer()
        s.push("## Part 1\n\nFirst paragraph.\n\nSecond")
        let snap = s.snapshot()
        assert(snap.settledBlocks == ["## Part 1", "First paragraph."], "Settled blocks mismatch: \(snap.settledBlocks)")
        assert(snap.activeTail == "Second", "Active tail mismatch: \(snap.activeTail)")
    }
}
