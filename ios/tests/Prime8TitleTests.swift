import Foundation

private final class MockBriefLlm: OnePassLlm {
    let template: ModelCard.ChatTemplate
    var seq: [Int] = []
    var seqLength: Int { seq.count }
    var lastStop = true
    var cannedReplies: [String] = []
    var appendedPrompts: [String] = []
    var resetCount = 0
    var hardResetCount = 0

    init(template: ModelCard.ChatTemplate) { self.template = template }

    func tokenize(_ text: String, special: Bool) -> [Int] {
        text.unicodeScalars.map { Int($0.value) }
    }

    func append(_ tokens: [Int]) -> Int {
        seq += tokens
        let decoded = String(String.UnicodeScalarView(tokens.compactMap(Unicode.Scalar.init(_:))))
        appendedPrompts.append(decoded)
        return seq.count
    }

    func reset() {
        seq.removeAll()
        resetCount += 1
    }

    func hardReset() {
        seq.removeAll()
        hardResetCount += 1
    }

    func idsContaining(_ chars: String) -> Set<Int> { [] }

    func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String {
        cannedReplies.isEmpty ? "" : cannedReplies.removeFirst()
    }

    func generateGuarded(maxTokens: Int, stop: String, sampler: ModelCard.Sampler, ban: Set<Int>, guard: BriefGuard?, onToken: (String) -> Void) -> String {
        cannedReplies.isEmpty ? "" : cannedReplies.removeFirst()
    }

    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, onToken: (String) -> Void) -> String {
        cannedReplies.isEmpty ? "" : cannedReplies.removeFirst()
    }
}

@main struct Prime8TitleTests {
    static var fails = 0
    static func check(_ c: Bool, _ what: String) { if !c { fails += 1; print("FAIL \(what)") } }

    static func loadCard(_ name: String) -> ModelCard {
        let dir = ProcessInfo.processInfo.environment["VOX_MODEL_CARDS"]
            ?? URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("App/Resources/model_cards").path
        let url = URL(fileURLWithPath: dir).appendingPathComponent("\(name).json")
        return try! ModelCard.parse(Data(contentsOf: url))
    }

    static func main() {
        let card = loadCard("prime8-d4e")
        check(card.brief?.swaSnapshots == 4, "prime8-d4e brief.swaSnapshots == 4")

        // (a) Byte-for-byte shared prefix alignment between TITLE and SUMMARY_BRIEF_500
        let tx = "[0:00] S1: 討論第三季產品路線圖與時程。\n[0:15] S2: 預計十月上線。"
        let briefPrompt = card.withHeader(card.brief!.prompt.replacingOccurrences(of: OnePassCard.transcript, with: tx))
        let titlePrompt = card.withHeader(card.title.prompt.replacingOccurrences(of: OnePassCard.transcript, with: tx))
        let expectedShared = (card.systemHeader ?? "") + "[逐字稿]\n" + tx + "\n[任務: "
        check(briefPrompt.hasPrefix(expectedShared), "briefPrompt has shared prefix")
        check(titlePrompt.hasPrefix(expectedShared), "titlePrompt has shared prefix")
        check(Data(briefPrompt.prefix(expectedShared.count).utf8) == Data(titlePrompt.prefix(expectedShared.count).utf8), "shared prefix byte-for-byte equal")

        // (b) Hot-KV reuse: TITLE runs first, reset() (not hardReset()) between title and brief
        do {
            let llm = MockBriefLlm(template: card.template)
            llm.cannedReplies = ["第三季產品路線圖會議<turn|>", "## 會議重點\n- 預計十月上線。<turn|>"]
            let writer = BriefWriter(llm: llm, card: card, ctx: 4096)
            let res = writer.write(transcript: "[0:00] S1: 討論第三季產品路線圖。", withTitle: true)
            check(res.title == "第三季產品路線圖會議", "hot-KV title")
            check(res.brief == "## 會議重點\n- 預計十月上線。", "hot-KV brief")
            check(llm.appendedPrompts.count == 2, "two appends")
            check(llm.appendedPrompts[0].contains("全場會議標題"), "title ran first")
            check(llm.appendedPrompts[1].contains("精簡執行簡報500字"), "brief ran second")
            check(llm.hardResetCount == 1, "hardReset only before title")
            check(llm.resetCount >= 1, "reset between title and brief")
        }

        // (c1) > 32k fallback via BriefWriter.titleCall
        do {
            let llm = MockBriefLlm(template: card.template)
            llm.cannedReplies = ["預算討論會議<turn|>"]
            let longTx = String(repeating: "[0:00] S1: 很長的逐字稿內容。\n", count: 30)
            let outline = BriefWriter.briefOutline("## 重點\n[01:23] 討論預算。\n")
            let t = BriefWriter.titleCall(llm: llm, card: card, ctx: 200, transcript: longTx, outline: outline)
            check(t == "預算討論會議", "long_prompt fallback title")
            check(llm.appendedPrompts.last?.contains("[會議摘要彙整]") == true, "used long_prompt")
            check(llm.appendedPrompts.last?.contains("##") == false, "stripped headings")
            check(llm.appendedPrompts.last?.contains("[01:23]") == false, "stripped timestamps")
        }

        // (c2) > 32k fallback via OnePassLane with transcript-source card
        do {
            let llm = MockBriefLlm(template: card.template)
            llm.cannedReplies = ["## 重點\n[01:23] 討論預算。\n", "預算討論會議<turn|>"]
            let opCard = ModelCard(
                name: "test-op-tx",
                mode: .onePass,
                onePass: ModelCard.OnePassCard(prompt: "{transcript}", maxTokens: 100, context: 200),
                systemHeader: card.systemHeader,
                template: card.template,
                sampler: card.sampler,
                title: card.title,
                ask: card.ask
            )
            let lane = OnePassLane(llm: llm, card: opCard)
            try! lane.start()
            for i in 0..<25 {
                try! lane.feed(Transcript.Line(id: "l\(i)", start: i * 10, end: i * 10 + 5, speaker: "S1", text: "很長的逐字稿內容測試片段"))
            }
            let res = try! lane.finish()
            check(res.title == "預算討論會議", "OnePassLane >32k fallback title")
            check(llm.appendedPrompts.last?.contains("[會議摘要彙整]") == true, "OnePassLane used long_prompt")
        }

        // (d) Prime8 title post-processing edge cases
        let tc = card.title
        check(tc.clean("會議標題：「[00:12] ## 第三季產品規劃」\n其他說明<turn|>") == "第三季產品規劃", "strip label+quotes+ts+heading")
        check(tc.clean("Title: \"Q3 Product Roadmap\"\nExtra") == "Q3 Product Roadmap", "strip EN label+quotes")
        check(tc.clean("《'雙層引號測試'》") == "雙層引號測試", "nested quotes")
        check(tc.clean("Q3 Product Roadmap Review Strategy") == "Q3 Product Roadmap Review Strategy", "EN 5 words 34 chars intact")
        check(tc.clean("One two three four five six seven eight nine ten eleven twelve") == "One two three four five six seven eight nine ten", "EN 10-word cap")
        check(tc.clean("這是一個超過二十個字元的超級無敵長會議標題測試") == "這是一個超過二十個字元的超級無敵長會議標題", "ZH 20-char cap")

        // (e) Prime6 unchanged
        let p6 = loadCard("prime6-3.5gb-v6")
        check(p6.title.source == .outline, "Prime6 source outline")
        check(p6.title.maxChars == 36, "Prime6 maxChars 36")
        check(p6.title.longPrompt == nil, "Prime6 longPrompt nil")
        check(p6.title.maxWords == nil, "Prime6 maxWords nil")

        if fails > 0 { exit(1) }
        print("Prime8TitleTests: all checks passed")
    }
}
