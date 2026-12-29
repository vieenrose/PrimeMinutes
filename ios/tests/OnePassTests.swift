// macOS host test: the one-pass (v6, Prime6) card, lane and post-processing, and the reader choice gate.
import Foundation

enum StatusLog { static func add(_ s: String) {} }
enum Stage { static func set(_ s: String) {} }
enum StopFlag { nonisolated(unsafe) static var on = false }

/// Tokens = unicode scalars; records every append and reset; replies with a canned part summary.
class FakeOnePass: OnePassLlm {
    var seq: [Int] = [], appends: [[Int]] = [], resets = 0, generated: [(ban: Set<Int>, prompt: String, maxTokens: Int)] = []
    var stops: (Int) -> Bool = { _ in true }
    var lastStop = true
    var title = ""
    var reply: (Int) -> String = { _ in "# 計畫：A（0:00–0:10）\n\n## A\n\n內容 [0:00]。" }
    func tokenize(_ text: String, special: Bool) -> [Int] { text.unicodeScalars.map { Int($0.value) } }
    func append(_ tokens: [Int]) -> Int { appends.append(tokens); seq += tokens; return seq.count }
    func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String {
        title = String(String.UnicodeScalarView(seq.compactMap(Unicode.Scalar.init(_:))))
        return "測試會議的總標題\n多餘" + stop
    }
    var seqLength: Int { seq.count }
    func reset() { seq.removeAll() }
    func hardReset() { seq.removeAll(); resets += 1 }
    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, onToken: (String) -> Void) -> String {
        generated.append((ban, String(String.UnicodeScalarView(seq.compactMap(Unicode.Scalar.init(_:)))), maxTokens))
        lastStop = stops(generated.count)
        return reply(generated.count)
    }
    /// The reply edits of the v2.1 decoder (OptionCDecoder.sync): (kept prompt tokens, reply text re-tokenized).
    var replaced: [(keep: Int, text: String)] = []
    func replaceReply(keep: Int, text: String) { replaced.append((keep, text)) }
    /// Pieces decoded by the guarded calls (one Unicode scalar per token), and whether their guard stopped them.
    var streamed: [Int] = [], guardStops: [Bool] = []
    /// As MfaSession: the reply streams one token (scalar) at a time through the guard, which can end the call early.
    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, guard g: GenerationGuard, onToken: (String) -> Void) -> String {
        generated.append((ban, String(String.UnicodeScalarView(seq.compactMap(Unicode.Scalar.init(_:)))), maxTokens))
        let full = reply(generated.count)
        var text = String.UnicodeScalarView(), n = 0, stopped = false
        for c in full.unicodeScalars {
            text.append(c); n += 1; onToken(String(c))
            if g.step(String(text)).stop { stopped = true; break }
        }
        streamed.append(n); guardStops.append(stopped)
        lastStop = stopped ? false : stops(generated.count)
        return g.finish(String(text))
    }
}

@main struct OnePassTests {
    static var fails = 0

    /// `hold` comes before each slice, each token and each round: a reader held in the middle of a line does at most the
    /// piece of work under way.
    static func held() {
        let c = ModelCard.load("prime6-v2-rc2"), llm = FakeOnePass(), step = c.onePass!.feedSliceTokens
        var tokens = 0
        let lane = OnePassLane(llm: llm, card: c, events: { if case .turnToken = $0 { tokens += 1 } })
        try! lane.start()
        var seen: [Int] = []; lane.hold = { seen.append(llm.appends.count) }
        let before = llm.appends.count
        try! lane.offer(Line(startS: 0, speaker: "S1", text: String(repeating: "字", count: step * 3)))
        try! lane.offer(Line(startS: 9, speaker: "S2", text: "好"))   // the long turn is over: prefilled
        let slices = llm.appends.count - before
        check(slices >= 3 && seen == Array(before..<(before + slices)), "asked before each slice: \(seen), \(slices) slices")
        check(llm.appends.dropFirst(before).allSatisfy { $0.count <= step }, "no slice is longer than \(step)")
        // The end of a part: its tail, then the reply.
        seen = []; let fed = llm.appends.count
        _ = try! lane.finish()
        check(tokens > 0 && seen.count >= llm.appends.count - fed + tokens, "asked at each token of the reply: \(seen.count), \(tokens) tokens")
        // A cancelled session, let go: the line ends there.
        final class Cancelled: FakeOnePass { var off = false; override func append(_ t: [Int]) -> Int { off ? -1 : super.append(t) } }
        let l2 = Cancelled(), lane2 = OnePassLane(llm: l2, card: c); try! lane2.start()
        lane2.hold = { l2.off = true }; let n = l2.appends.count
        try! lane2.offer(Line(startS: 0, speaker: "S1", text: String(repeating: "字", count: step * 3)))
        check((try? lane2.offer(Line(startS: 9, speaker: "S2", text: "好"))) == nil && l2.appends.count == n, "cancelled while held: nothing more is prefilled")
    }

    /// The model's private notes stay out of the summary (vectors shared with Android).
    static func selfNotes() {
        struct V: Decodable { struct Case: Decodable { let name: String, `in`: String, out: String }; let cases: [Case] }   // shared with Android
        let golden = (ProcessInfo.processInfo.environment["VOX_RG_VECTORS"] ?? "") + "/.."
        guard let d = FileManager.default.contents(atPath: golden + "/self_note_vectors.json"), let vs = (try? JSONDecoder().decode(V.self, from: d))?.cases, !vs.isEmpty
        else { return check(false, "self_note_vectors.json") }
        for v in vs { let o = SelfNotes.strip(v.in); check(o == v.out, "self notes, \(v.name): \(o.suffix(200).debugDescription)") }
        check(SelfNotes.strip("甲\n(註:\u{0301}不推測)") == "甲", "a combining mark after the colon")
        check(SelfNotes.strip("\u{1C}\n# 計畫：甲\n乙\n# 計畫：甲") == "\u{1C}\n# 計畫：甲\n乙", "the first line is found past a control character")
        // Gate A calls partProse directly: it stays the reference's, notes included.
        check(PostProcV2.partProse("# 計畫：甲\n\n## 甲\n內容。\n\n（註：不推測。）", maxTopics: 6, join: "；").prose == "## 甲\n內容。\n\n（註：不推測。）", "partProse itself keeps the notes")
        // Where they came from: the restart guard keeps notes of the first pass; a meta cut keeps a second plan line.
        let sample = vs[0].in, first = String(sample[..<sample.range(of: "\n\n# 計畫", options: .backwards)!.lowerBound])
        check(RestartGuard.cutV21(sample + "\n\n## 重複\n內容").text.hasSuffix("（註：不推測，僅基於逐字稿明確內容撰寫。）") && RestartGuard.cutV21(first).reason == nil, "the first pass keeps its notes")
        let card = ModelCard.load("prime6-v2-rc2"), op = card.onePass!
        check(OnePassLane.metaGuard("\n\n# 計畫：甲\n\n（註：依據要求）", try! NSRegularExpression(pattern: op.metaGuard!.pattern, options: [.anchorsMatchLines])) == ("\n\n# 計畫：甲", true), "the meta cut keeps a plan line")
        // The stored minutes, and the part the screen shows once it is finished
        let line = Line(startS: 0, speaker: "S1", text: "a")
        for raw in [sample, sample + card.template.end] {
            let m = OnePassLane.compose([(raw, [line]), (raw, [line])], card: op, turnEnd: card.template.end)
            check(!m.contains("註：") && !m.contains("# 計畫") && m.contains("一週內書面答覆 [3:31:06]。"), "minutes without notes: \(m.suffix(120).debugDescription)")
        }
        for name in ["prime6-v2-rc2", "prime6-3.5gb-v6"] {
            let c = ModelCard.load(name), llm = FakeOnePass()
            // The first pass ends with a note, the continuation writes the plan again and is cut at its own note
            llm.reply = { $0 == 1 ? "# 計畫：甲（0:00–0:10）\n\n## 甲\n內容 [0:00]。\n\n（註：不推測。）" : "\n\n# 計畫：甲（0:00–0:10）\n\n（註：字數）" }
            var shown: [String] = []
            let lane = OnePassLane(llm: llm, card: c, events: { if case let .partReady(_, _, md) = $0 { shown.append(md) } })
            try! lane.start(); try! lane.offer(line)
            let r = try! lane.finish()
            if name == "prime6-v2-rc2" { check(lane.replies[0].raw.hasSuffix("（註：不推測。）\n\n# 計畫：甲（0:00–0:10）"), "the raw reply has both: \(lane.replies[0].raw.debugDescription)") }
            check(shown.count == 1 && !shown[0].contains("註：") && !shown[0].contains("計畫") && shown[0].contains("內容 [0:00]。"), "\(name): shown part \(shown)")
            check(!r.minutes.contains("註：") && !r.minutes.contains("計畫") && r.minutes.contains("內容 [0:00]。"), "\(name): minutes \(r.minutes.debugDescription)")
        }
        // A card with another end-of-turn mark: the stored minutes are cut at it too, so its note goes.
        for name in ["prime6-v2-rc2", "prime6-3.5gb-v6"] {
            let path = ProcessInfo.processInfo.environment["VOX_MODEL_CARDS"]! + "/\(name).json"
            let json = try! String(contentsOfFile: path, encoding: .utf8).replacingOccurrences(of: "<turn|>", with: "<end_of_turn>")
            let c = try! ModelCard.parse(Data(json.utf8)), llm = FakeOnePass()
            llm.reply = { _ in "# 計畫：甲（0:00–0:10）\n\n## 甲\n內容 [0:00]。\n\n（註：不推測。）<end_of_turn>" }
            let lane = OnePassLane(llm: llm, card: c)
            try! lane.start(); try! lane.offer(line)
            let m = try! lane.finish().minutes
            check(c.template.end == "<end_of_turn>" && m.hasSuffix("內容 [0:00]。"), "\(name): minutes with another end mark \(m.debugDescription)")
        }
    }
    static func check(_ c: Bool, _ what: String) { if !c { fails += 1; print("FAIL \(what)") } }
    static func main() {
        held()
        let prime = ModelCard.load("prime6-3.5gb-v6"), rc2 = ModelCard.load("prime6-v2-rc2")
        // Card parsing: Prime6-3.5GB / 2GB & Prime6 v2 one_pass cards (retired Gemma-4 cards removed)
        check(prime.mode == .onePass && prime.onePass != nil, "prime6 is one_pass")
        check(rc2.mode == .onePass && rc2.onePass != nil, "rc2 is one_pass")
        let cardsDir = ProcessInfo.processInfo.environment["VOX_MODEL_CARDS"] ?? ""
        if !cardsDir.isEmpty {
            check(!FileManager.default.fileExists(atPath: cardsDir + "/gemma4-meeting-agent-zh.json"), "gemma4-meeting-agent-zh removed")
            check(!FileManager.default.fileExists(atPath: cardsDir + "/gemma4-meeting-agent-zh-v2.json"), "gemma4-meeting-agent-zh-v2 removed")
        }
        let s = prime.sampler
        check(s.temp == 0.7 && s.minP == 0.05 && s.softcap == 30 && s.chain && s.seed == 1 && s.historyPromptTail == 1024
              && s.dryBreakers == ["\n", ":", "\"", "*"] && s.repeatPenalty == 1.05 && s.repeatLastN == 256 && s.dryMultiplier == 0.8 && s.dryBase == 1.75
              && s.dryAllowedLength == 2 && s.dryLastN == 512 && s.extended, "prime6 sampler profile")
        let op = prime.onePass!
        check(op.context == 32768 && prime.askContext == 4096 && rc2.onePass!.context == 32768 && rc2.askContext == 4096, "32k summarizer, Ask capped at 4k")
        check(rc2.template.stopIds == [1, 106] && rc2.askSampler.dryBreakers.contains("[") && rc2.askSampler.dryMultiplier > 0, "rc2 Ask stopIds and DRY [ breaker")
        check(rc2.ask.system["zh-Hant"] != nil && rc2.ask.system["zh-Hans"] != nil && rc2.ask.system["en"] != nil, "rc2 Ask system prompts")
        check(op.head.hasSuffix("逐字稿：\n") && op.tail.isEmpty && op.head.contains("# 計畫"), "prompt head/tail around {transcript}")
        check(op.minReplyChars(partChars: 10_000) == 700 && op.minReplyChars(partChars: 100_000) == 1500, "min length rule")
        check(op.maxTokens == 3000 && op.headroom == 256 && op.minRounds == 3 && op.banUntilMin == [1, 106] && op.banSectionAfterPlan == [1408, 11722]
              && op.mergeJoin == "；" && op.maxTopics == 6 && op.metaGuard != nil && op.swaSnapshots == 4 && op.feedSliceTokens == 512, "published one-pass contract")
        check(!op.prompt.contains("{len}") && op.prompt.contains("全文約 1500 至 1900 字") && !op.prompt.contains("## 決定"), "published prompt: fixed length, no decisions/actions")
        check(prime.template.stopIds == [1, 106] && prime.title.prompt.contains("{outline}") && prime.title.maxTokens == 64, "stops and title contract")
        func parses(_ j: String) -> Bool { (try? ModelCard.parse(Data(j.utf8))) != nil }
        let base = #"{"schema":1,"name":"x","template":{"bos":"<bos>","bos_id":2,"system":"s","user":"u","model":"m","end":"e","sep":"\n","stop_ids":[1]},"sampler":{"top_k":1,"top_p":1,"temp":0,"logit_bias":{"5":"-inf","7":1.5}},"title":{"prompt":"{notes}","max_tokens":8,"label":"^標題[:：]"},"ask":{"answer_tokens":1,"no_excerpts":"","system":{}}"#
        check(parses(base + #","mode":"one_pass","one_pass":{"prompt":"a{transcript}b","max_tokens":100}}"#), "minimal one_pass card")
        check(!parses(base + #","mode":"one_pass","one_pass":{"prompt":"no slot","max_tokens":100}}"#), "one_pass prompt needs {transcript}")
        check(!parses(base + #","mode":"one_pass"}"#), "one_pass needs its section")
        check(parses(base + "}"), "reader card parses without mode for Ask")
        check(!parses(base + #","mode":"two_pass","one_pass":{"prompt":"{transcript}","max_tokens":1}}"#), "unknown mode")
        if let c = try? ModelCard.parse(Data((base + #","mode":"one_pass","one_pass":{"prompt":"{transcript}","max_tokens":1}}"#).utf8)) {
            check(c.sampler.logitBias[5] == -.infinity && c.sampler.logitBias[7] == 1.5, "logit bias parsed")
        }

        // Lane: append-only, watermark, cut at the last speaker change (feed_slice_tokens=1 to test per-turn appends)
        let small = try! ModelCard.parse(Data((base + #","mode":"one_pass","one_pass":{"prompt":"H{transcript}T","max_tokens":10,"context":200,"slack_tokens":10,"pending_max_tokens":1000,"feed_slice_tokens":1,"min_chars":0}}"#).utf8))
        let llm = FakeOnePass()
        let lane = OnePassLane(llm: llm, card: small)
        try! lane.start()
        let n0 = llm.seq.count
        check(llm.resets == 1 && n0 > 0, "head prefilled at start")
        func L(_ t: Int, _ sp: String, _ x: String) -> Line { Line(startS: t, speaker: sp, text: x) }
        try! lane.offer(L(0, "S1", "aaaa")); try! lane.offer(L(2, "S1", "bbbb"))
        check(llm.seq.count == n0, "a turn is held until its speaker changes")
        try! lane.offer(L(5, "S2", "cccc"))
        check(llm.seq.count > n0 && lane.partLines.count == 2, "speaker change prefills the finished turn")
        try! lane.offer(L(-20, "S2", "stale"))
        check(lane.dropped == 1, "a line behind the stable edge is dropped")
        // fill until a part closes: every prefill must only extend (seq grows) until a reset
        var t = 10
        for i in 0..<12 { try! lane.offer(L(t, i % 2 == 0 ? "S1" : "S2", String(repeating: "x", count: 20))); t += 3 }
        check(llm.generated.count >= 1, "a full part is summarized")
        check(lane.partLimit <= 200 - 10 - 10, "part limit inside the context")
        let firstPrompt = llm.generated.first?.prompt ?? ""
        check(firstPrompt.hasSuffix("Te\nm"), "part ends with the tail and the model turn: \(firstPrompt.suffix(12).debugDescription)")
        check(!firstPrompt.contains("stale"), "stale line never fed")
        // the cut part ends at a whole turn: its last line's speaker differs from the next part's first
        let r = try! lane.finish()
        check(r.parts == llm.generated.count && r.parts >= 2, "every part generated, finish closes the last one")
        check(r.title == "測試會議的總標題", "one title call, title grammar: \(String(describing: r.title))")
        check(llm.title.contains("- A：內容"), "title prompt reads the outline: \(llm.title.suffix(30).debugDescription)")
        check(!r.minutes.contains("計畫") && !r.minutes.contains("## 決定"), "plan out, no decisions/actions added")
        let firstLines = lane.replies.map { $0.lines }
        for k in 1..<firstLines.count where !firstLines[k].isEmpty && !firstLines[k - 1].isEmpty {
            check(firstLines[k - 1].last!.speaker != firstLines[k].first!.speaker, "part \(k) starts at a speaker change")
        }
        check(firstLines.flatMap { $0 }.count == 15, "every fresh line in exactly one part")

        // Post-processing (Android OnePass)
        let raw = "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）\n\n## 甲\n\n- 第一句 [0:01]。\n\n## 乙\n\n第二句 [1:59]。"
        let cp = OnePassLane.cleanPart(raw, known: ["0:01", "1:00", "2:00"], card: op, turnEnd: "<turn|>")
        check(cp.plan == "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）" && !cp.minutes.contains("計畫"), "plan split out")
        check(cp.minutes.contains("[2:00]") && !cp.minutes.contains("[1:59]"), "timestamps snapped to line times")
        check(cp.minutes.contains("## 甲\n\n第一句"), "list marker stripped")
        check(OnePassLane.bodyChars(raw) == OnePassLane.splitPlan(raw).body.count - " [0:01]".count - " [1:59]".count, "nch: no plan, no anchors")
        check(OnePassLane.planItems(raw) == 2 && OnePassLane.sectionCount(raw) == 2 && OnePassLane.planItems("x") == 6, "plan items / sections")
        let g = OnePassLane.metaGuard("續寫一句 [1:00]。\n（備註：字數已符合要求）", op.metaGuard)
        check(g.1 && g.0 == "續寫一句 [1:00]。", "meta guard keeps up to the line before: \(g.0.debugDescription)")
        check(OnePassLane.metaGuard("（備註）", op.metaGuard) == ("", true) && OnePassLane.metaGuard("正常 [1:00]。", op.metaGuard) == ("正常 [1:00]。", false), "meta guard edges")
        check(OnePassLane.dropDividers("a\n---\n") == "a", "dividers dropped")
        let m = OnePassLane.compose([(raw, [L(1, "S1", "a"), L(60, "S2", "b"), L(120, "S1", "c")]), ("## 丙\n\n第三句 [3:00]。", [L(180, "S1", "d")])], card: op, turnEnd: "<turn|>")
        check(m.hasPrefix("## 甲") && m.hasSuffix("## 丙\n\n第三句 [3:00]。") && m.contains("[2:00]。\n\n## 丙"), "parts joined with a blank line: \(m.debugDescription)")
        typealias S = OnePassLane.Section
        let topics = (0..<8).map { S(title: "T\($0)", body: String(repeating: "字", count: [9, 3, 4, 8, 7, 2, 2, 9][$0]) + " [0:0\($0)]") }
        let merged = OnePassLane.merge6(topics, max: 6, join: "；")
        check(merged.count == 6, "merge6 to six topics")
        check(merged.map(\.title) == ["T0", "T1；T2", "T3", "T4", "T5；T6", "T7"], "adjacent smallest pairs merged: \(merged.map(\.title))")
        check(merged[1].body == topics[1].body + "\n\n" + topics[2].body, "paragraphs kept in order")
        check(OnePassLane.merge6(Array(topics.prefix(3)), max: 6, join: "；") == Array(topics.prefix(3)), "<= 6 topics unchanged")
        check(OnePassLane.len(S(title: "", body: "a b\nc [1:00]")) == 3, "merge length: no whitespace, no anchors")
        check(OnePassLane.titleOutline("## 甲\n\n第一句 [0:01]。第二句。\n\n## 決定\n\n- x") == "- 甲：第一句", "title outline")
        check(OnePassLane.titleOf("「標題」") == nil && OnePassLane.titleOf("一二三四五#x") == "一二三四五" && OnePassLane.titleOf(String(repeating: "長", count: 50))?.count == 36, "title grammar")

        // Min-length rounds (ML07G): a short stopped reply gets a banned continuation, then a free one
        let ml = FakeOnePass()
        ml.reply = { k in k == 1 ? "# 計畫：A（0:00–0:10）\n\n## A\n\n短 [0:00]。" : (k == 2 ? "長" + String(repeating: "字", count: 30) : "完。") }
        let mcard = try! ModelCard.parse(Data((base + #","mode":"one_pass","one_pass":{"prompt":"H{transcript}T","max_tokens":10,"context":4000,"slack_tokens":10,"min_chars":20,"min_fraction":1.0,"min_rounds":2}}"#).utf8))
        let mlane = OnePassLane(llm: ml, card: mcard)
        try! mlane.start()
        try! mlane.offer(L(0, "S1", String(repeating: "說", count: 40)))
        let mr = try! mlane.finish()
        check(ml.generated.count == 3 && ml.generated[1].ban == [1, 106, 1408, 11722] && ml.generated[2].ban == [1408, 11722] && ml.generated[2].maxTokens == 300,
              "ban round then free round: \(ml.generated.map { ($0.ban, $0.maxTokens) })")
        check(ml.generated[1].maxTokens == max(48, Int(1.1 * Double(20 - OnePassLane.bodyChars("# 計畫：A（0:00–0:10）\n\n## A\n\n短 [0:00]。")))), "ban round length")
        check(mr.minutes.contains("短 [0:00]。長") && mr.minutes.hasSuffix("完。"), "continuations appended: \(mr.minutes.debugDescription)")

        // Gates
        let smallCard = ModelCard.load("prime6-2gb-v6")
        check(smallCard.mode == .onePass && smallCard.sampler == prime.sampler && smallCard.onePass!.prompt == op.prompt && smallCard.onePass!.context == 32768, "Prime6-2GB card: same contract")
        let sevenG: UInt64 = 7 << 30
        check(ReaderGate.offered(physical: 3_900_000_000, minPhysical: 3_200_000_000, maxPhysical: sevenG), "2GB offered on a 4 GB phone")
        check(ReaderGate.offered(physical: 5_910_814_720, minPhysical: 3_200_000_000, maxPhysical: sevenG), "2GB offered on a 6 GB phone")
        check(!ReaderGate.offered(physical: 8_000_000_000, minPhysical: 3_200_000_000, maxPhysical: sevenG), "2GB not offered where 3.5GB is")
        check(!ReaderGate.offered(physical: 2_990_000_000, minPhysical: 3_200_000_000, maxPhysical: sevenG), "2GB not offered on 3 GB phones")
        check(ReaderGate.readsAfterTranscription(physical: 3_900_000_000, liveMinPhysical: 5 << 30), "2GB on 4 GB: after transcription")
        check(ReaderChoiceGate.resolve("E4B", offered: ["prime6-3.5gb"]) == "prime6-3.5gb", "E4B migrates to prime6-3.5gb")
        check(ReaderChoiceGate.resolve("prime6-2gb", offered: ["prime6-3.5gb"]) == "prime6-3.5gb", "prime6-2gb migrates to prime6-3.5gb")
        check(ReaderChoiceGate.resolve("E2B", offered: ["prime6-2gb"]) == "prime6-2gb", "E2B migrates to prime6-2gb")
        check(ReaderChoiceGate.resolve("prime6-3.5gb", offered: ["prime6-2gb"]) == "prime6-2gb", "prime6-3.5gb falls back to prime6-2gb")
        check(ReaderChoiceGate.resolve("prime6-3.5gb", offered: ["prime6-3.5gb"]) == "prime6-3.5gb", "offered choice kept")
        check(ReaderChoiceGate.resolve("E4B", offered: []) == "prime6-v2-rc2", "empty offered falls back to base (RC2)")
        check(ReaderChoiceGate.resolve("prime6-2gb", offered: ["prime6-v2-rc2"]) == "prime6-v2-rc2", "prime6-2gb migrates to RC2")
        check(ReaderChoiceGate.resolve("prime6-3.5gb", offered: ["prime6-v2-rc2"]) == "prime6-v2-rc2", "prime6-3.5gb migrates to RC2")
        check(ReaderGate.offered(physical: 5_910_814_720, minPhysical: 5 << 30), "RC2 on a 6 GB iPhone")
        check(!ReaderGate.offered(physical: 3_900_000_000, minPhysical: 5 << 30), "no summarizer on a 4 GB iPhone")
        check(ReaderGate.readsAfterTranscription(physical: 6_000_000_000, liveMinPhysical: 7 << 30), "6 GB phone: Prime6 after transcription")
        check(!ReaderGate.readsAfterTranscription(physical: 8_000_000_000, liveMinPhysical: 7 << 30), "8 GB phone: Prime6 live")
        check(!ReaderGate.readsAfterTranscription(physical: 3_900_000_000, liveMinPhysical: 0), "general gate unchanged")

        // Localization: the three string files have the same keys
        let res = URL(fileURLWithPath: CommandLine.arguments[1])
        func keys(_ l: String) -> Set<String> {
            let t = (try? String(contentsOf: res.appendingPathComponent("\(l).lproj/Localizable.strings"), encoding: .utf8)) ?? ""
            return Set(t.split(separator: "\n").compactMap { l in l.hasPrefix("\"") ? String(l.split(separator: "\"")[0]) : nil })
        }
        let en = keys("en")
        check(!en.isEmpty && en.contains("reader_model_prime6") && en.contains("reader_model_prime6_hint"), "prime6 strings")
        check(!en.contains("download_ask_p") && !en.contains("reader_model_e4b_ram") && !en.contains("reader_model_hint"), "retired Ask/Gemma strings removed")
        check(en.contains("reader_model_e2b") && en.contains("reader_model_e4b") && en.contains("reader_model_e4b_v1"), "retired Gemma provenance labels kept")
        check(keys("zh-Hant") == en && keys("zh-Hans") == en, "en / zh-Hant / zh-Hans keys in sync")

        // 66c048dc: turns are prefilled in slices of feed_slice_tokens
        let slicedCard = try! ModelCard.parse(Data((base + #","mode":"one_pass","one_pass":{"prompt":"H{transcript}T","max_tokens":10,"context":32768,"slack_tokens":10,"feed_slice_tokens":30,"min_chars":0}}"#).utf8))
        let sllm = FakeOnePass()
        let slane = OnePassLane(llm: sllm, card: slicedCard)
        try! slane.start()
        for i in 0..<6 { try! slane.offer(L(i * 10, i % 2 == 0 ? "S1" : "S2", "第\(i)句")) }
        let sres = try! slane.finish()
        check(sres.parts == 1 && sllm.appends.count > 1 && sllm.appends.count < 7, "turns prefilled in slices: \(sllm.appends.count)")

        // 9160f3f7: TitleCard grammar (maxChars 36, minChars 4, excludeChars)
        check(prime.title.maxChars == 36 && prime.title.minChars == 4 && prime.title.excludeChars == "\n#[]「」\"", "prime6 title grammar")
        check(prime.title.clean("標題：測試會議討論\n第二行") == "測試會議討論", "title clean strips label and second line")
        check(prime.title.clean("「短」") == nil, "title clean drops under minChars")
        check(prime.title.clean(String(repeating: "長", count: 50))?.count == 36, "title clean cuts at maxChars")

        // a67909b1: Prime8 scaffold (prime8-d4e card, BriefGuard, BriefWriter)
        let p8 = ModelCard.load("prime8-d4e")
        check(p8.mode == .brief && p8.brief != nil && p8.systemHeader != nil && !p8.enableThinking, "prime8 brief card")
        check(p8.title.source == .transcript && p8.title.stop == "\n" && p8.title.maxChars == 20, "prime8 title from transcript")
        check(p8.ask.order == .invertedU && p8.ask.maxExcerpts == 8 && p8.ask.abstentions.count == 4, "prime8 ask options")
        check(p8.ask.ordered([1, 2, 3, 4, 5, 6]) == [1, 3, 5, 6, 4, 2], "inverted-U order")
        let bg = BriefGuard(p8.brief!.guard!)
        let shortText = String(repeating: "字", count: 400) + "。"
        check(bg.step(shortText).eosBoost == 0 && !bg.step(shortText).stop, "brief guard 0 before rampStart")
        let rampText = String(repeating: "字", count: 445) + "。"
        check(abs(bg.step(rampText).eosBoost - 1.5) < 0.01, "brief guard rampStart boost")
        let capText = String(repeating: "字", count: 500)
        check(bg.step(capText).stop, "brief guard stops at hardCapChars")
        let tooManyTs = "一 [0:01] 二 [0:02] 三 [0:03] 四 [0:04] 五 [0:05] 六 [0:06] 七 [0:07]。"
        check(bg.step(tooManyTs).stop, "brief guard stops past maxTimestamps")
        let finished = bg.finish(tooManyTs)
        check(finished.hasSuffix("[0:06]") && !finished.contains("[0:07]"), "brief guard finish cuts past maxTimestamps")

        // PR #13: OnePassLane.finish() with title.source == .transcript passes non-empty transcript to titleCall
        let txTitleCard = try! ModelCard.parse(Data((base + #","mode":"one_pass","one_pass":{"prompt":"H{transcript}T","max_tokens":10,"context":4096,"slack_tokens":10,"pending_max_tokens":1000,"feed_slice_tokens":512,"min_chars":0},"title":{"prompt":"Title:{transcript}","max_tokens":16,"source":"transcript","exclude_chars":"","max_chars":60}}"#).utf8))
        let txLlm = FakeOnePass()
        let txLane = OnePassLane(llm: txLlm, card: txTitleCard)
        try! txLane.start()
        try! txLane.offer(L(0, "S1", "hello world"))
        let txResult = try! txLane.finish()
        check(txResult.title != nil && !txResult.title!.isEmpty, "OnePassLane.finish() transcript title non-nil")

        // PR #13: BriefWriter.titleCall preserves KV cache (calls reset(), not hardReset(), before append for .transcript)
        final class KvCheckLlm: OnePassLlm {
            var template: ChatTemplate { ModelCard.default.template }
            var seqLength = 0
            var resetCount = 0, hardResetCount = 0
            var resetBeforeAppend: Int?, hardResetBeforeAppend: Int?
            func tokenize(_ text: String, special: Bool) -> [Int] { Array(repeating: 1, count: max(1, text.count / 4)) }
            func append(_ tokens: [Int]) -> Int {
                if resetBeforeAppend == nil { resetBeforeAppend = resetCount }
                if hardResetBeforeAppend == nil { hardResetBeforeAppend = hardResetCount }
                seqLength += tokens.count; return seqLength
            }
            func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String { "Test Title" }
            func generateGuarded(maxTokens: Int, stop: String, sampler: ModelCard.Sampler, ban: Set<Int>, guard: GenerationGuard?, onToken: (String) -> Void) -> String { "Test Title" }
            func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, ban: Set<Int>, seed: Int, onToken: (String) -> Void) -> String { "Test Title" }
            var lastStop: Bool { true }
            func idsContaining(_ chars: String) -> Set<Int> { [] }
            func reset() { resetCount += 1; seqLength = 0 }
            func hardReset() { hardResetCount += 1; seqLength = 0 }
            func cancel() {}
        }
        let kvLlm = KvCheckLlm()
        let kvTitle = BriefWriter.titleCall(llm: kvLlm, card: p8, ctx: 4096, transcript: "Hello world", outline: "")
        check(kvTitle != nil && !kvTitle!.isEmpty, "BriefWriter.titleCall non-nil")
        check(kvLlm.resetBeforeAppend == 1, "BriefWriter.titleCall resetBeforeAppend == 1")
        check(kvLlm.hardResetBeforeAppend == 0, "BriefWriter.titleCall hardResetBeforeAppend == 0")
        check(kvLlm.hardResetCount == 1, "BriefWriter.titleCall hardResetCount == 1")

        // PR #13: feed_slice_tokens == 0 does not infinite-loop
        let zeroSliceCard = try! ModelCard.parse(Data((base + #","mode":"one_pass","one_pass":{"prompt":"H{transcript}T","max_tokens":10,"context":4096,"slack_tokens":10,"pending_max_tokens":1000,"feed_slice_tokens":0,"min_chars":0}}"#).utf8))
        let zeroLane = OnePassLane(llm: FakeOnePass(), card: zeroSliceCard)
        try! zeroLane.start()
        try! zeroLane.offer(L(0, "S1", "hello"))
        let zeroResult = try! zeroLane.finish()
        check(!zeroResult.minutes.isEmpty, "OnePassLane with feed_slice_tokens: 0 completes")

        RestartGuardTests.run(check, base: base, prime: prime)
        // Gate A (ivod_17061): every v2.1 continuation round starts from the reply's TEXT re-tokenized, even when no cut changed it
        // (the reference's server tokenizes the rendered prompt; generated tokens can tokenize differently).
        do {
            let rc2 = ModelCard.load("prime6-v2-rc2")
            let part = (0..<12).map { "[0:\(String(format: "%02d", $0 * 5))] S1: 這是一句相當長的發言內容第\($0)句" }.joined(separator: "\n")
            let known = (0..<12).map { "0:\(String(format: "%02d", $0 * 5))" }
            let pool = Array("預算編列審查通過修正草案委員會議決定執行單位辦理期限報告說明意見協商處理結果公布實施項目內容調整計畫財政部門經費補助地方政府規定條文適用範圍申請核准登記管理監督檢討改善成效評估資料提供答覆質詢發言順序")
            func filler(_ n: Int, _ tag: String) -> String {
                var x = Int64(7 + tag.unicodeScalars.reduce(0) { $0 + Int($1.value) } * 31)
                return (0..<n).map { i in
                    var sb = ""
                    for _ in 0..<18 { x = (x &* 1103515245 &+ 12345) & 0x7fffffff; sb.append(pool[Int(x >> 8) % pool.count]) }
                    return "\(sb) [0:\(String(format: "%02d", (i % 5) * 5))]。"
                }.joined(separator: "\n")
            }
            let short = "# 計畫：甲（0:00–0:30）；乙（0:30–1:00）\n\n## 甲\n\n" + filler(3, "甲")
            let ext1 = "\n" + filler(4, "補一"), ext2 = "\n" + filler(45, "補二")
            let f = FakeOnePass()
            f.reply = { [short, ext1, ext2][min($0, 3) - 1] }
            let raw = OptionCDecoder(llm: f, card: rc2, op: rc2.onePass!, postHoc: true).decode(partText: part, known: known, onToken: { _ in })
            check(f.replaced.map { $0.keep } == [0, 0] && f.replaced.map { $0.text } == [short, short + ext1], "v2.1 rounds start from the re-tokenized text (\(f.replaced.count) edits)")
            check(raw == short + ext1 + ext2, "v2.1 rounds: the reply is the three calls' text")
            // Gate A online golden vector (moneyshow_20260616__p0, byte-identical copy of the Android test resource): the reference's
            // round 0 replays facts and then writes meta lines; the meta guard runs first and keeps the text up to them. Online
            // (production) and post-hoc must both give the reference's reply: rounds are never guarded online.
            let vp = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("golden/restart_guard/moneyshow_20260616_p0_online.json")
            if let d = try? Data(contentsOf: vp), let v = try? JSONSerialization.jsonObject(with: d) as? [String: Any],
               let tx = v["transcript"] as? String, let p1 = v["pass1"] as? String, let r0 = v["round0"] as? String, let want = v["raw"] as? String {
                let kn = Set(tx.components(separatedBy: "\n").compactMap(ReaderProtocol.parseLine).map { ReaderProtocol.formatTs($0.startS) }).sorted()
                // postHoc=true reproduces the reference server 0-diff (meta guard runs before restart guard on rounds).
                do {
                    let g = FakeOnePass()
                    g.reply = { [p1, r0][min($0, 2) - 1] }
                    let dec = OptionCDecoder(llm: g, card: rc2, op: rc2.onePass!, postHoc: true)
                    let got = dec.decode(partText: tx, known: kn, onToken: { _ in })
                    check(got == want, "moneyshow golden (postHoc true): \(got.utf16.count) vs \(want.utf16.count) chars")
                    check(g.generated.count == 2 && g.streamed.isEmpty, "moneyshow golden (postHoc true): no online guard")
                    check(dec.info?.metaCut == true, "moneyshow golden: meta cut")
                }
                // postHoc=false (production, item 245): tsRollback stops the [21:40] -> [1:20] restart in pass 1 and skips the looping round.
                do {
                    let g = FakeOnePass()
                    g.reply = { [p1, r0][min($0, 2) - 1] }
                    let dec = OptionCDecoder(llm: g, card: rc2, op: rc2.onePass!, postHoc: false)
                    let got = dec.decode(partText: tx, known: kn, onToken: { _ in })
                    check(g.generated.count == 1 && g.streamed.count == 1, "moneyshow golden (postHoc false): pass 1 stopped")
                    check(dec.info?.cut == "pass1:ts_rollback", "moneyshow golden (postHoc false): cut=\(dec.info?.cut ?? "nil")")
                    check(got.hasSuffix("[21:40]。"), "moneyshow golden (postHoc false): ends at [21:40]。")
                }
            } else { check(false, "moneyshow golden vector at \(vp.path)") }
        }
        selfNotes()
        print(fails == 0 ? "one-pass: all passed" : "one-pass: \(fails) failed"); exit(fails == 0 ? 0 : 1)
    }
}
