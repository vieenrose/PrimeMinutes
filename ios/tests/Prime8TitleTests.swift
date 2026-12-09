import XCTest
@testable import VoxSum

final class Prime8TitleTests: XCTestCase {
    private func loadCard(_ name: String) throws -> ModelCard {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("App/Resources/model_cards/\(name).json")
        return try ModelCard.parse(Data(contentsOf: url))
    }

    func testSharedPrefixByteForByteAlignment() throws {
        let card = try loadCard("prime8-d4e")
        let tx = "[0:00] S1: 討論第三季產品路線圖與時程。\n[0:15] S2: 預計十月上線。"
        let briefPrompt = card.withHeader(card.brief!.prompt.replacingOccurrences(of: OnePassCard.transcript, with: tx))
        let titlePrompt = card.withHeader(card.title.prompt.replacingOccurrences(of: OnePassCard.transcript, with: tx))
        let expectedShared = card.systemHeader + "[逐字稿]\n" + tx + "\n[任務: "
        XCTAssertTrue(briefPrompt.hasPrefix(expectedShared))
        XCTAssertTrue(titlePrompt.hasPrefix(expectedShared))
        XCTAssertEqual(Data(briefPrompt.prefix(expectedShared.count).utf8), Data(titlePrompt.prefix(expectedShared.count).utf8))
    }

    func testHotKvReuseRunsTitleFirstWithResetNotHardReset() throws {
        let card = try loadCard("prime8-d4e")
        let llm = MockBriefLlm(template: card.template)
        llm.cannedReplies = ["第三季產品路線圖會議<turn|>", "## 會議重點\n- 預計十月上線。<turn|>"]
        let writer = BriefWriter(llm: llm, card: card, ctx: 4096)
        let res = writer.write(transcript: "[0:00] S1: 討論第三季產品路線圖。", withTitle: true)
        XCTAssertEqual(res.title, "第三季產品路線圖會議")
        XCTAssertEqual(res.brief, "## 會議重點\n- 預計十月上線。")
        // Title ran first (1st append), then reset() (not hardReset()), then brief (2nd append).
        XCTAssertEqual(llm.appendedPrompts.count, 2)
        XCTAssertTrue(llm.appendedPrompts[0].contains("全場會議標題"))
        XCTAssertTrue(llm.appendedPrompts[1].contains("精簡執行簡報500字"))
        XCTAssertEqual(llm.hardResetCount, 1) // only before title
        XCTAssertGreaterThanOrEqual(llm.resetCount, 1) // reset() between title and brief
    }

    func testLongTranscriptFallsBackToLongPromptWithStrippedOutline() throws {
        let card = try loadCard("prime8-d4e")
        let llm = MockBriefLlm(template: card.template)
        llm.cannedReplies = ["## 重點\n[01:23] 討論預算。\n", "預算討論會議<turn|>"]
        // Small ctx so transcript title does not fit, but brief/long_prompt fits.
        let writer = BriefWriter(llm: llm, card: card, ctx: 120)
        let longTx = String(repeating: "[0:00] S1: 很長的逐字稿內容。\n", count: 20)
        let res = writer.write(transcript: longTx, withTitle: true)
        XCTAssertEqual(res.title, "預算討論會議")
        XCTAssertTrue(llm.appendedPrompts.last?.contains("[會議摘要彙整]") ?? false)
        XCTAssertFalse(llm.appendedPrompts.last?.contains("##") ?? true)
        XCTAssertFalse(llm.appendedPrompts.last?.contains("[01:23]") ?? true)
    }

    func testPrime8TitlePostProcessingEdgeCases() throws {
        let card = try loadCard("prime8-d4e")
        let tc = card.title
        XCTAssertEqual(tc.clean("會議標題：「[00:12] ## 第三季產品規劃」\n其他說明<turn|>"), "第三季產品規劃")
        XCTAssertEqual(tc.clean("Title: \"Q3 Product Roadmap\"\nExtra"), "Q3 Product Roadmap")
        XCTAssertEqual(tc.clean("《'雙層引號測試'》"), "雙層引號測試")
        // EN 10-word cap (with maxChars large enough to observe word cap)
        var enTc = tc
        enTc.maxChars = 100
        enTc.maxWords = 10
        XCTAssertEqual(
            enTc.clean("One two three four five six seven eight nine ten eleven twelve"),
            "One two three four five six seven eight nine ten"
        )
        // ZH 20-char cap
        XCTAssertEqual(tc.clean("這是一個超過二十個字元的超級無敵長會議標題測試"), "這是一個超過二十個字元的超級無敵長會議標題")
    }

    func testPrime6OutlineTitlingUnchanged() throws {
        let p6 = try loadCard("prime6-3.5gb-v6")
        XCTAssertEqual(p6.title.source, .outline)
        XCTAssertEqual(p6.title.maxChars, 36)
        XCTAssertNil(p6.title.longPrompt)
        XCTAssertNil(p6.title.maxWords)
    }
}

private final class MockBriefLlm: OnePassLlm {
    let template: ModelCard.ChatTemplate
    var cannedReplies: [String] = []
    var appendedPrompts: [String] = []
    var resetCount = 0
    var hardResetCount = 0

    init(template: ModelCard.ChatTemplate) { self.template = template }
    func tokenize(_ text: String, special: Bool) -> [Int] { Array(repeating: 1, count: max(1, text.count / 4)) }
    func append(_ tokens: [Int]) -> Int { 0 }
    func reset() { resetCount += 1 }
    func hardReset() { hardResetCount += 1 }
    func idsContaining(_ chars: String) -> Set<Int> { [] }
    func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String {
        cannedReplies.isEmpty ? "" : cannedReplies.removeFirst()
    }
    func generateGuarded(maxTokens: Int, stop: String, sampler: ModelCard.Sampler, ban: Set<Int>, guard: BriefGuard?, onToken: (String) -> Void) -> String {
        appendedPrompts.append("guarded")
        return cannedReplies.isEmpty ? "" : cannedReplies.removeFirst()
    }
}
