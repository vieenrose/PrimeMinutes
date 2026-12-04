// macOS host test: the one-pass (v6, Prime6) card, lane and post-processing, and the reader choice gate.
import Foundation

enum StatusLog { static func add(_ s: String) {} }
enum Stage { static func set(_ s: String) {} }
enum StopFlag { nonisolated(unsafe) static var on = false }

/// Tokens = unicode scalars; records every append and reset; replies with a canned part summary.
final class FakeOnePass: OnePassLlm {
    var seq: [Int] = [], appends: [[Int]] = [], resets = 0, generated: [(minChars: Int, prompt: String)] = []
    var reply: (Int) -> String = { _ in "# 計畫：A（0:00–0:10）\n\n## A\n\n內容 [0:00]。\n\n## 決定\n\n- 無\n\n## 待辦\n\n- 無" }
    func tokenize(_ text: String, special: Bool) -> [Int] { text.unicodeScalars.map { Int($0.value) } }
    func append(_ tokens: [Int]) -> Int { appends.append(tokens); seq += tokens; return seq.count }
    func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String { "標題：測試會議" + stop }
    var seqLength: Int { seq.count }
    func reset() { seq.removeAll() }
    func hardReset() { seq.removeAll(); resets += 1 }
    func generateProfiled(maxTokens: Int, sampler: ModelCard.Sampler, minChars: Int, onToken: (String) -> Void) -> String {
        generated.append((minChars, String(String.UnicodeScalarView(seq.compactMap(Unicode.Scalar.init(_:))))))
        return reply(generated.count)
    }
}

@main struct OnePassTests {
    static var fails = 0
    static func check(_ c: Bool, _ what: String) { if !c { fails += 1; print("FAIL \(what)") } }
    static func main() {
        let prime = ModelCard.load("prime6-3.5gb-v6"), v2 = ModelCard.load("gemma4-meeting-agent-zh-v2")
        // Card parsing: both schemas
        check(prime.mode == .onePass && prime.onePass != nil, "prime6 is one_pass")
        check(v2.mode == .reader && v2.onePass == nil && v2.reader.maxNotes == 12, "v2 stays a reader card")
        check(v2.sampler.repeatPenalty == 1 && v2.sampler.dryMultiplier == 0 && !v2.sampler.extended, "v2 sampler unchanged")
        let s = prime.sampler
        check(s.temp == 0.2 && s.repeatPenalty == 1.05 && s.repeatLastN == 256 && s.dryMultiplier == 0.8 && s.dryBase == 1.75
              && s.dryAllowedLength == 2 && s.dryLastN == 512 && s.extended, "prime6 sampler profile")
        let op = prime.onePass!
        check(op.context == 32768 && prime.budget.ctxBudget == 32768 && prime.askContext == 4096 && v2.askContext == 4096, "32k summarizer, Ask capped at 4k")
        check(op.head.hasSuffix("逐字稿：\n") && op.tail.isEmpty && op.head.contains("# 計畫"), "prompt head/tail around {transcript}")
        check(op.minReplyChars(partChars: 10_000) == 700 && op.minReplyChars(partChars: 100_000) == 1500, "min length rule")
        check(op.lengthRange(seconds: 0) == "700 至 900" && op.lengthRange(seconds: 3600) == "1200 至 1400" && op.lengthRange(seconds: 36000) == "2100 至 2300", "rd_len")
        func parses(_ j: String) -> Bool { (try? ModelCard.parse(Data(j.utf8))) != nil }
        let base = #"{"schema":1,"name":"x","template":{"bos":"<bos>","bos_id":2,"system":"s","user":"u","model":"m","end":"e","sep":"\n","stop_ids":[1]},"sampler":{"top_k":1,"top_p":1,"temp":0,"logit_bias":{"5":"-inf","7":1.5}},"title":{"prompt":"{notes}","max_tokens":8,"label":"^標題[:：]"},"ask":{"answer_tokens":1,"no_excerpts":"","system":{}}"#
        check(parses(base + #","mode":"one_pass","one_pass":{"prompt":"a{transcript}b","max_tokens":100}}"#), "minimal one_pass card")
        check(!parses(base + #","mode":"one_pass","one_pass":{"prompt":"no slot","max_tokens":100}}"#), "one_pass prompt needs {transcript}")
        check(!parses(base + #","mode":"one_pass"}"#), "one_pass needs its section")
        check(!parses(base + "}"), "reader card needs reader/budget/prose")
        check(!parses(base + #","mode":"two_pass","one_pass":{"prompt":"{transcript}","max_tokens":1}}"#), "unknown mode")
        if let c = try? ModelCard.parse(Data((base + #","mode":"one_pass","one_pass":{"prompt":"{transcript}","max_tokens":1}}"#).utf8)) {
            check(c.sampler.logitBias[5] == -.infinity && c.sampler.logitBias[7] == 1.5, "logit bias parsed")
        }

        // Lane: append-only, watermark, cut at the last speaker change
        let small = try! ModelCard.parse(Data((base + #","mode":"one_pass","one_pass":{"prompt":"H{transcript}T","max_tokens":10,"context":200,"slack_tokens":10,"pending_max_tokens":1000}}"#).utf8))
        let llm = FakeOnePass()
        let lane = OnePassLane(llm: llm, card: small)
        try! lane.start()
        check(llm.resets == 1 && llm.seq.count > 0, "head prefilled at start")
        func L(_ t: Int, _ sp: String, _ x: String) -> Line { Line(startS: t, speaker: sp, text: x) }
        try! lane.offer(L(0, "S1", "aaaa")); try! lane.offer(L(2, "S1", "bbbb"))
        check(llm.appends.count == 1, "a turn is held until its speaker changes")
        try! lane.offer(L(5, "S2", "cccc"))
        check(llm.appends.count == 2 && lane.partLines.count == 2, "speaker change prefills the finished turn")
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
        check(r.title == "測試會議", "one title call, label stripped: \(String(describing: r.title))")
        check(!r.minutes.contains("計畫") && r.minutes.contains("## 決定") && r.minutes.contains("## 待辦"), "plan out, decisions/actions kept")
        let firstLines = lane.replies.map { $0.lines }
        for k in 1..<firstLines.count where !firstLines[k].isEmpty && !firstLines[k - 1].isEmpty {
            check(firstLines[k - 1].last!.speaker != firstLines[k].first!.speaker, "part \(k) starts at a speaker change")
        }
        check(firstLines.flatMap { $0 }.count == 15, "every fresh line in exactly one part")

        // Post-processing
        let raw = "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）\n\n## 甲\n\n- 第一句 [0:01]。\n\n## 乙\n\n第二句 [1:59]。\n\n## 決定\n\n- 通過預算 [1:00]。\n\n## 待辦\n\n- 無\n\n（註：以上為摘要）\n多餘"
        let c = OnePassLane.clean(raw, known: ["0:01", "1:00", "2:00"], card: op)
        check(!c.contains("計畫") && !c.contains("註") && !c.contains("多餘"), "plan and self-note cut")
        check(c.contains("[2:00]") && !c.contains("[1:59]"), "timestamps snapped to line times")
        let m = OnePassLane.compose([(raw, [L(1, "S1", "a"), L(60, "S2", "b"), L(120, "S1", "c")])], card: op)
        check(m.contains("## 甲\n\n第一句"), "list marker stripped in topics")
        check(m.contains("## 決定\n\n- 通過預算 [1:00]。") && m.contains("## 待辦\n\n- 無"), "decisions kept, empty actions = 無")
        typealias S = OnePassLane.Section
        let topics = (0..<8).map { S(title: "T\($0)", body: String(repeating: "字", count: [9, 3, 4, 8, 7, 2, 2, 9][$0])) }
        let merged = OnePassLane.merge6(topics, max: 6, join: "、")
        check(merged.count == 6, "merge6 to six topics")
        check(merged.map(\.title) == ["T0", "T1、T2", "T3", "T4", "T5、T6", "T7"], "adjacent shortest pairs merged: \(merged.map(\.title))")
        check(merged.map { $0.body.replacingOccurrences(of: "\n", with: "") }.joined() == topics.map(\.body).joined(), "sentences untouched, in order")
        check(OnePassLane.merge6(Array(topics.prefix(3)), max: 6, join: "、") == Array(topics.prefix(3)), "<= 6 topics unchanged")

        // Gates
        let smallCard = ModelCard.load("prime6-2gb-v6")
        check(smallCard.mode == .onePass && smallCard.sampler == prime.sampler && smallCard.onePass!.prompt == op.prompt && smallCard.onePass!.context == 32768, "Prime6-2GB card: same contract")
        let sevenG: UInt64 = 7 << 30
        check(ReaderGate.offered(physical: 3_900_000_000, minPhysical: 3_200_000_000, maxPhysical: sevenG), "2GB offered on a 4 GB phone")
        check(ReaderGate.offered(physical: 5_910_814_720, minPhysical: 3_200_000_000, maxPhysical: sevenG), "2GB offered on a 6 GB phone")
        check(!ReaderGate.offered(physical: 8_000_000_000, minPhysical: 3_200_000_000, maxPhysical: sevenG), "2GB not offered where 3.5GB is")
        check(!ReaderGate.offered(physical: 2_990_000_000, minPhysical: 3_200_000_000, maxPhysical: sevenG), "2GB not offered on 3 GB phones")
        check(ReaderGate.readsAfterTranscription(physical: 3_900_000_000, liveMinPhysical: 5 << 30), "2GB on 4 GB: after transcription")
        check(ReaderChoiceGate.resolve("prime6-3.5gb", offered: ["E2B", "E4B"]) == "E2B", "unoffered choice falls back to E2B")
        check(ReaderChoiceGate.resolve("E4B", offered: ["E2B", "E4B"]) == "E4B", "offered choice kept")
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
        check(keys("zh-Hant") == en && keys("zh-Hans") == en, "en / zh-Hant / zh-Hans keys in sync")
        print(fails == 0 ? "one-pass: all passed" : "one-pass: \(fails) failed"); exit(fails == 0 ? 0 : 1)
    }
}
