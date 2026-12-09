import Foundation

enum StatusLog { static func add(_ s: String) {} }
enum Stage { static func set(_ s: String) {} }
enum StopFlag { static var on: Bool { false } }

private final class MockBriefLlm: OnePassLlm {
    let template: ChatTemplate
    var seq: [Int] = []
    var seqLength: Int { seq.count }
    var lastStop = true
    var cannedReplies: [String] = []
    var appendedPrompts: [String] = []
    var resetCount = 0
    var hardResetCount = 0
    var lastBan: Set<Int> = []
    var guardedCalls: [String] = []

    init(template: ChatTemplate) { self.template = template }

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

    func idsContaining(_ chars: String) -> Set<Int> { Set([106, 42]) }

    func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String {
        cannedReplies.isEmpty ? "" : cannedReplies.removeFirst()
    }

    func generateGuarded(maxTokens: Int, stop: String, sampler: ModelCard.Sampler, ban: Set<Int>, guard: GenerationGuard?, onToken: (String) -> Void) -> String {
        lastBan = ban
        guardedCalls.append("genGuarded")
        return cannedReplies.isEmpty ? "" : cannedReplies.removeFirst()
    }

    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, onToken: (String) -> Void) -> String {
        "## 重點\n[01:23] 討論預算。\n"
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
            check(llm.hardResetCount == 2, "hardReset before title and cleanup on exit")
            check(llm.resetCount == 1, "exactly 1 reset between title and brief")
            check(llm.guardedCalls.count == 2, "generateGuarded called for title and brief")
            check(llm.lastBan.isEmpty || llm.lastBan.contains(42) == false, "brief ban is empty")
        }

        // (b2) ban filtering: 42 banned, stopId 106 unbanned
        do {
            let llm = MockBriefLlm(template: card.template)
            llm.cannedReplies = ["第三季產品路線圖會議<turn|>"]
            let t = BriefWriter.titleCall(llm: llm, card: card, ctx: 4096, transcript: "[0:00] S1: 測試。", outline: "")
            check(t == "第三季產品路線圖會議", "titleCall with ban")
            check(llm.lastBan.contains(42), "banned id 42")
            check(!llm.lastBan.contains(106), "stopId 106 unbanned")
        }

        // (b3) writeFallsBackWhenTitleFitsCtxButBriefDoesNot
        do {
            let llm = MockBriefLlm(template: card.template)
            llm.cannedReplies = ["不該被呼叫的標題<turn|>", "不該被呼叫的簡報<turn|>"]
            // title maxTokens=35, brief maxTokens=700; ctx=200 fits title (~100+35+8) but NOT brief (~100+700+8)
            let writer = BriefWriter(llm: llm, card: card, ctx: 200)
            let res = writer.write(transcript: "[0:00] S1: 短逐字稿。", withTitle: true)
            check(res.brief == nil, "brief nil when brief does not fit")
            check(res.title == nil, "title nil when brief nil")
            check(llm.appendedPrompts.isEmpty, "zero LLM calls when brief does not fit")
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
            llm.cannedReplies = ["預算討論會議<turn|>"]
            let opJson = """
            {
              "schema": 1, "name": "test-op-tx", "mode": "one_pass",
              "system_header": "[系統模式: 會議資訊處理｜非對話模式｜禁止開場白、客套與思考過程]\\n",
              "template": { "bos": "<bos>", "bos_id": 2, "system": "<|turn>system\\n", "user": "<|turn>user\\n", "model": "<|turn>model\\n", "end": "<turn|>", "sep": "\\n", "stop_ids": [1, 106] },
              "sampler": { "top_k": 1, "top_p": 1.0, "temp": 0.0 },
              "one_pass": { "prompt": "{transcript}", "max_tokens": 100, "context": 300 },
              "title": {
                "source": "transcript",
                "prompt": "[逐字稿]\\n{transcript}\\n[任務: 全場會議標題 — 僅輸出一行不超過20字純文字標題，不含時間碼或#號]",
                "long_prompt": "[會議摘要彙整]\\n{outline}\\n[任務: 全場會議標題 — 僅輸出一行不超過20字純文字標題，不含時間碼或#號]",
                "max_tokens": 35, "stop": "\\n", "max_chars": 20, "max_words": 10, "min_chars": 4,
                "label": "^(會議標題|会议标题|會議|会议|標題|标题|主題|主题|Title|Meeting)\\\\s*[:：]\\\\s*",
                "exclude_chars": "\\n#[]「」\\""
              },
              "ask": { "answer_tokens": 64, "no_excerpts": "(none)", "system": { "en": "sys" } }
            }
            """.data(using: .utf8)!
            let opCard = try! ModelCard.parse(opJson)
            let lane = OnePassLane(llm: llm, card: opCard)
            try! lane.start()
            for i in 0..<25 {
                try! lane.offer(Line(startS: i * 10, speaker: "S1", text: "很長的逐字稿內容測試片段"))
            }
            let res = try! lane.finish()
            check(res.title == "預算討論會議", "OnePassLane >32k fallback title")
            check(llm.appendedPrompts.last?.contains("[會議摘要彙整]") == true, "OnePassLane used long_prompt")
        }

        // (c3) briefOutline preserves single # (C#, #1) and strips CRLF \r while stripping headings
        let bo = BriefWriter.briefOutline("## 標題\r\n[00:10] #1 預算審核\r\nC# 與 #1 議題##測試\r\n# 單井號標題\r\n")
        check(bo == "標題\n#1 預算審核\nC# 與 #1 議題測試\n單井號標題", "briefOutline preserves #1 and C# and strips CRLF")

        // (c4) titleCall returns nil when longPrompt == nil on >32k
        do {
            let llm = MockBriefLlm(template: card.template)
            var noLongCard = card
            noLongCard.title.longPrompt = nil
            let longTx = String(repeating: "[0:00] S1: 很長的逐字稿內容。\n", count: 30)
            let t = BriefWriter.titleCall(llm: llm, card: noLongCard, ctx: 200, transcript: longTx, outline: "摘要內容")
            check(t == nil, "titleCall returns nil when longPrompt == nil on >32k")
        }

        // (c5) OnePassLane.finish() calls hardReset() on empty minutes under source == .transcript
        do {
            let llm = MockBriefLlm(template: card.template)
            let opJson = """
            {
              "schema": 1, "name": "test-op-empty", "mode": "one_pass",
              "template": { "bos": "<bos>", "bos_id": 2, "system": "<|turn>system\\n", "user": "<|turn>user\\n", "model": "<|turn>model\\n", "end": "<turn|>", "sep": "\\n", "stop_ids": [1, 106] },
              "sampler": { "top_k": 1, "top_p": 1.0, "temp": 0.0 },
              "one_pass": { "prompt": "{transcript}", "max_tokens": 100, "context": 300 },
              "title": { "source": "transcript", "prompt": "[逐字稿]\\n{transcript}\\n[任務: 標題]", "max_tokens": 35 },
              "ask": { "answer_tokens": 64, "no_excerpts": "(none)", "system": { "en": "sys" } }
            }
            """.data(using: .utf8)!
            let opCard = try! ModelCard.parse(opJson)
            let lane = OnePassLane(llm: llm, card: opCard)
            try! lane.start()
            let res = try! lane.finish()
            check(res.minutes.isEmpty && res.title == nil, "empty minutes -> nil title")
            check(llm.hardResetCount >= 1, "OnePassLane.finish calls hardReset on empty minutes under transcript source")
        }

        // (d) Prime8 title post-processing edge cases
        let tc = card.title
        check(tc.clean("會議標題：「[00:12] ## 第三季產品規劃」\n其他說明<turn|>") == "第三季產品規劃", "strip label+quotes+ts+heading")
        check(tc.clean("Title: \"Q3 Product Roadmap\"\nExtra") == "Q3 Product Roadmap", "strip EN label+quotes")
        check(tc.clean("《'雙層引號測試'》") == "雙層引號測試", "nested quotes")
        check(tc.clean("《專案A》與《專案B》") == "《專案A》與《專案B》", "multi-span 《》 preserved")
        check(tc.clean("'Phase 1' to 'Phase 2'") == "'Phase 1' to 'Phase 2'", "multi-span '' preserved")
        check(tc.clean("Q3 Product Roadmap Review Strategy") == "Q3 Product Roadmap Review Strategy", "EN 5 words 34 chars intact")
        check(tc.clean("One two three four five six seven eight nine ten eleven twelve") == "One two three four five six seven eight nine ten", "EN 10-word cap")
        check(tc.clean("這是一個超過二十個字元的超級無敵長會議標題測試") == "這是一個超過二十個字元的超級無敵長會議標", "ZH 20-char cap")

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
