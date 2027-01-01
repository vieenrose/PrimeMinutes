// macOS host test: download plan + size formatter, and the no-speech check
// (same cases as Android DownloadPlanTest, SizeFormatTest, SpeechCheckTest).
import Foundation

@main struct GuardAndPlanTests {
    static func main() {
        var failures = 0
        func check<T: Equatable>(_ a: T, _ b: T, _ what: String) { if a != b { failures += 1; print("FAIL \(what)\n  want: \(b)\n  got:  \(a)") } }

        // SizeFormat
        check(SizeFormat.bytes(2_195_000_000), "2.2 GB", "GB one decimal")
        check(SizeFormat.bytes(3_300_000_000), "3.3 GB", "E4B")
        check(SizeFormat.bytes(270_400_000), "270 MB", "MB rounded")
        check(SizeFormat.bytes(4_200), "4 KB", "KB")
        check(SizeFormat.bytes(0), "0 MB", "zero")

        // DownloadPlan
        let none = DownloadPlan.pending(speechReady: true, speechBytes: 500, readerReady: true, readerBytes: 2000)
        let both = DownloadPlan.pending(speechReady: false, speechBytes: 500, readerReady: false, readerBytes: 2000)
        check(none.any, false, "nothing pending"); check(both.total, 2500, "total")
        check(DownloadPlan.pending(speechReady: true, speechBytes: 500, readerReady: false, readerBytes: 2000).total, 2000, "reader only")
        check(DownloadPlan.decide(.unset, unmetered: true, none), .proceed, "nothing to fetch proceeds")
        // PromptGate: "Later" holds every automatic prompt for the run; a user action still asks.
        // Prime6 v2 over Prime6-3.5GB: embedders are linked, not downloaded; the bar counts only what is fetched.
        // rc2Artifacts order: the last two files are small; here the trailing one is already there.
        let rc2: [Int64] = [4_689_013, 348_137_600, 1_421_880_640, 1_896_874_508, 126_944, 2_792_660]
        let lent = [true, true, true, false, false, true]
        func rc(_ file: Int, _ got: Int64) -> [Int64] { let p = DownloadPlan.progress(sizes: rc2, here: lent, file: file, got: got); return [p.done, p.total] }
        check(rc(0, rc2[0]), [0, 1_897_001_452], "linked files do not count")
        check(rc(3, 300), [300, 1_897_001_452], "main graph starts moving at once")
        check(rc(5, rc2[5]), [1_897_001_452, 1_897_001_452], "trailing reused bytes add nothing")
        // A large reused file after the downloaded ones: the bar still moves from the first byte to 100 %.
        func tail(_ file: Int, _ got: Int64) -> [Int64] { let p = DownloadPlan.progress(sizes: [100, 50, 9_000], here: [false, false, true], file: file, got: got); return [p.done, p.total] }
        check(tail(0, 10), [10, 150], "no pin at 0 % before a large reused file")
        check(tail(1, 50), [150, 150], "complete before the reused file")
        check(tail(2, 9_000), [150, 150], "no jump on the reused file")
        // A prefetch paused after whole files and resumed: the run then reports only what is missing.
        let files: [Int64] = [100, 300, 600]
        var here = [false, false, false], shown: [Int64] = []
        func run(_ file: Int, _ got: Int64) { let p = DownloadPlan.progress(sizes: files, here: here, file: file, got: got); shown.append(DownloadPlan.withinRun(p.done, of: p.total, planned: 1_000)) }
        run(0, 100); run(1, 300); run(2, 50)
        here = [true, true, false]   // paused and resumed: two files are there
        run(2, 50); run(2, 600)
        check(shown, [100, 400, 450, 450, 1_000], "never back, ends at 100 %")
        check(DownloadPlan.withinRun(600, of: 1_200, planned: 1_000), 500, "a lender that failed: scaled")
        // The same, then a pause once the 200 bytes that were to be lent are fetched: the bar goes on, never freezes.
        var lost = DownloadPlan.RunProgress(planned: 1_000)
        check([lost.at(100, of: 1_200), lost.at(600, of: 1_200)], [83, 500], "a lender that failed: scaled to the planned bytes")
        check([lost.at(0, of: 600), lost.at(60, of: 600), lost.at(600, of: 600)], [500, 550, 1_000], "resumed after it: goes on from the same place")
        var pg = DownloadPlan.PromptGate()
        check(pg.mayAutoPrompt(.unset, both), true, "first launch asks")
        check(pg.mayAutoPrompt(.unset, both), false, "no second prompt while one shows")
        pg.dismissed()
        check(pg.mayAutoPrompt(.unset, both), false, "Later: a network change does not ask again")
        check(pg.mayAutoPrompt(.unset, both), false, "Later: still quiet on the next re-render")
        pg.explicitPrompt()
        check(pg.mayAutoPrompt(.unset, both), false, "a run's own prompt showing: no second one")
        pg.dismissed()
        check(pg.later, true, "Later on a run's prompt keeps the hold")
        pg.explicitPrompt(); pg.answered()
        check(pg.later, false, "an answer lifts the hold")
        check(pg.mayAutoPrompt(.unset, none), false, "nothing missing: no prompt")
        check(pg.mayAutoPrompt(.anyNetwork, both), false, "consent given: no prompt")
        var pg2 = DownloadPlan.PromptGate(); pg2.dismissed()
        check(pg2.mayAutoPrompt(.unset, both), false, "dismissed before it showed: quiet")
        check(DownloadPlan.decide(.unset, unmetered: true, both), .ask, "unset asks, even on Wi-Fi")
        check(DownloadPlan.decide(.anyNetwork, unmetered: false, both), .proceed, "any network")
        check(DownloadPlan.decide(.wifiOnly, unmetered: true, both), .proceed, "Wi-Fi only on Wi-Fi")
        check(DownloadPlan.decide(.wifiOnly, unmetered: false, both), .ask, "Wi-Fi only on mobile data asks")
        check(DownloadPlan.mayPrefetch(.wifiOnly, unmetered: false, both), false, "no prefetch on mobile data")
        // At launch, before the system has said which network this is.
        var net = DownloadPlan.Network(), prompts = 0
        check(DownloadPlan.mayPrefetch(.wifiOnly, unmetered: net.unmetered, both), false, "Wi-Fi only: no prefetch before the network is known")
        check(DownloadPlan.decide(.wifiOnly, unmetered: net.unmetered, both), .ask, "Wi-Fi only: no run downloads before the network is known")
        check(DownloadPlan.allows(.wifiOnly, unmetered: net.unmetered), false, "Wi-Fi only: nor the optional models")
        check(DownloadPlan.mayPrefetch(.anyNetwork, unmetered: net.unmetered, both), true, "any network: does not wait")
        net.hold { prompts += 1 }
        net.update(true).forEach { $0() }
        check(prompts, 1, "the prompt that waited is shown once the network is known")
        check(DownloadPlan.mayPrefetch(.wifiOnly, unmetered: net.unmetered, both), true, "the prefetch starts on the first answer")
        net.update(false).forEach { $0() }
        check(prompts, 1, "shown once")
        check(DownloadPlan.mayPrefetch(.wifiOnly, unmetered: true, both), true, "prefetch on Wi-Fi")
        check(DownloadPlan.mayPrefetch(.unset, unmetered: true, both), false, "no prefetch without consent")
        check(DownloadPlan.mayPrefetch(.anyNetwork, unmetered: false, none), false, "nothing to prefetch")
        // A model migration (E4B mobile-v1 installed, mobile-v2 missing): nothing waits, Wi-Fi only
        let up = DownloadPlan.pending(speechReady: true, speechBytes: 500, readerReady: false, readerBytes: 2000, replacedReady: true)
        check(up.readerUpgrade, true, "upgrade"); check(up.blocking, 0, "an upgrade blocks nothing")
        check(DownloadPlan.decide(.unset, unmetered: false, up), .proceed, "a run never waits for an upgrade")
        check(DownloadPlan.mayPrefetch(.anyNetwork, unmetered: false, up), false, "upgrade waits for Wi-Fi")
        check(DownloadPlan.mayPrefetch(.wifiOnly, unmetered: true, up), true, "upgrade on Wi-Fi")
        check(DownloadPlan.pending(speechReady: true, speechBytes: 0, readerReady: false, readerBytes: 2000).readerUpgrade, false, "no old model: not an upgrade")

        // ReaderChoice (Android ModelReuseTest): E4B v1 -> E4B-v2
        let rep = ["E4B": "E4B-v2"]
        check(ReaderChoice.current("E4B", replacedBy: rep), "E4B-v2", "choice migrates")
        check(ReaderChoice.current("E2B", replacedBy: rep), "E2B", "E2B stays")
        check(ReaderChoice.runnable("E4B", replacedBy: rep, ready: { $0 == "E4B" }), "E4B", "v1 reads until v2 is installed")
        check(ReaderChoice.runnable("E4B", replacedBy: rep, ready: { _ in true }), "E4B-v2", "both: v2")
        check(ReaderChoice.runnable("E4B", replacedBy: rep, ready: { _ in false }), "E4B-v2", "none: download v2")
        check(ReaderChoice.runnable("E2B", replacedBy: rep, ready: { $0 == "E4B" }), "E2B", "E2B unaffected")
        check(ReaderChoice.reclaimable(replacedBy: rep, installed: { $0 == "E4B" }), [], "v1 kept while v2 missing")
        check(ReaderChoice.reclaimable(replacedBy: rep, installed: { $0 == "E4B-v2" }), ["E4B"], "v1 goes once v2 is installed")

        // (a) Ask runs directly on Prime6 v2 at 4k context (no min-length <eos> ban, no # 計畫： continuation, keeps [ DRY breaker)
        let rc2Card = ModelCard.load("prime6-v2-rc2")
        check(rc2Card.name, "prime6-v2-rc2", "RC2 card name")
        check(rc2Card.onePass?.context, 32768, "RC2 summary context is 32k")
        check(rc2Card.askContext, 4096, "RC2 Ask context is 4k")
        check(rc2Card.template.stopIds, Set([1, 106]), "RC2 Ask stop_ids")
        check(rc2Card.ask.answerTokens, 320, "RC2 Ask answer budget")
        check(rc2Card.askSampler.dryMultiplier > 0 && rc2Card.askSampler.dryBreakers.contains("["), true, "RC2 Ask keeps [ DRY breaker for [[k]] citations")
        check(rc2Card.ask.system["zh-Hant"] != nil && rc2Card.ask.system["zh-Hans"] != nil && rc2Card.ask.system["en"] != nil, true, "RC2 Ask prompts present")
        final class AskCaptureLlm: ReaderLlm {
            var template: ChatTemplate { ModelCard.load("prime6-v2-rc2").template }
            var capturedBan: Set<Int>?
            var capturedHasGuard: Bool?
            var capturedSampler: ModelCard.Sampler?
            func tokenize(_ text: String, special: Bool) -> [Int] { Array(repeating: 1, count: max(1, text.count)) }
            func append(_ tokens: [Int]) -> Int { tokens.count }
            func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String { "" }
            func generateGuarded(maxTokens: Int, stop: String, sampler: ModelCard.Sampler, ban: Set<Int>, guard g: GenerationGuard?, onToken: (String) -> Void) -> String {
                capturedBan = ban; capturedHasGuard = g != nil; capturedSampler = sampler
                return "結論 [[1]]。"
            }
            var seqLength: Int { 0 }
            func reset() {}
        }
        let askLlm = AskCaptureLlm()
        let askOut = askLlm.generateGuarded(maxTokens: rc2Card.ask.answerTokens, stop: "", sampler: rc2Card.askSampler, ban: [], guard: nil) { _ in }
        check(askOut, "結論 [[1]]。", "Ask returns answer with citation")
        check(askLlm.capturedBan, Set<Int>(), "Ask sets no summary min-length <eos> ban")
        check(askLlm.capturedHasGuard, false, "Ask sets no summary # 計畫： / restart guard")
        check(askLlm.capturedSampler?.dryBreakers.contains("["), true, "Ask passes [ DRY breaker to sampler")

        // (b) Retired E2B / E4B / E4B-v2 folders (and their XNNPACK weight caches) are cleaned up unconditionally
        //     (even without Prime6 v2 installed, freeing 2.2-5.5 GB on 4 GB phones and before Prime6 v2 downloads on tight-storage 6 GB phones)
        let fm = FileManager.default
        let tmpRoot = fm.temporaryDirectory.appendingPathComponent("vox-retire-\(UUID().uuidString)")
        defer { try? fm.removeItem(at: tmpRoot) }
        for d in ["E2B", "E4B", "E4B-v2", "prime6-2gb", "nemo", "embed-gemma2-270m"] {
            let u = tmpRoot.appendingPathComponent(d)
            try! fm.createDirectory(at: u, withIntermediateDirectories: true)
            try! Data("w".utf8).write(to: u.appendingPathComponent("weights.xnnpack_cache"))
        }
        try! Data("g".utf8).write(to: tmpRoot.appendingPathComponent("E2B/prefill_decode_fused.gpu.tflite"))
        try! Data("c".utf8).write(to: tmpRoot.appendingPathComponent("E2B.xnnpack_cache"))
        let deleted = ReaderChoice.reclaimRetired(in: tmpRoot)
        check(Set(deleted), Set(["E2B", "E2B.xnnpack_cache", "E4B", "E4B-v2"]), "retired Gemma folders and caches deleted unconditionally")
        for d in ["E2B", "E4B", "E4B-v2", "E2B.xnnpack_cache"] {
            check(fm.fileExists(atPath: tmpRoot.appendingPathComponent(d).path), false, "\(d) removed")
        }
        for d in ["prime6-2gb", "nemo", "embed-gemma2-270m"] {
            check(fm.fileExists(atPath: tmpRoot.appendingPathComponent(d).path), true, "non-Gemma \(d) kept")
        }

        // (c) Search / Ask pack size counts only EmbedHost (0 extra LLM bytes), and transcription-only phones offer Search-only label
        let embedTotal: Int64 = 70_257_800 + 89_540_120 + 4_689_013
        check(DownloadPlan.searchPackBytes(embedReady: false, embedBytes: embedTotal), embedTotal, "Search/Ask pack = EmbedHost only")
        check(SizeFormat.bytes(DownloadPlan.searchPackBytes(embedReady: false, embedBytes: embedTotal)), "164 MB", "Search/Ask pack formatted size")
        check(DownloadPlan.searchPackBytes(embedReady: true, embedBytes: embedTotal), 0, "Search/Ask pack 0 when EmbedHost installed")
        check(DownloadPlan.searchPackLabelKey(summarizerSupported: true), "dl_consent_search_pack", "supported phone shows Search & Ask")
        check(DownloadPlan.searchPackLabelKey(summarizerSupported: false), "dl_consent_search_only", "4 GB phone shows Search only")
        check(DownloadPlan.pending(speechReady: true, speechBytes: 0, readerReady: true, readerBytes: 0).total, 0, "no second Ask LLM pending after RC2")

        // SpeechCheck
        check(SpeechCheck.noSpeech([], summary: ""), false, "#143 not transcribed yet is not silence")
        check(SpeechCheck.noSpeech([], summary: "No speech detected"), true, "a finished silent run")
        check(SpeechCheck.noSpeech(["[noise]"], summary: ""), true, "only noise tags")
        check(SpeechCheck.noSpeech(["尾牙定在十二月"], summary: ""), false, "transcript without a summary")
        check(SpeechCheck.hasSpeech([]), false, "no lines")
        check(SpeechCheck.hasSpeech(["[noise]", "  ", "…"]), false, "noise tags and punctuation")
        check(SpeechCheck.hasSpeech(["[noise]", "尾牙定在十二月"]), true, "one real line")
        check(SpeechCheck.hasSpeech(["OK"]), true, "short English")

        // Timestamp repair (Android TimestampRepairTest)
        let known = ["3:41", "6:34", "8:03", "11:04", "1:02:15"]
        func fix(_ s: String) -> String { ReaderProtocol.repairTimestamps(s, known: known) }
        check(fix("a [3:41] b [1:02:15]"), "a [3:41] b [1:02:15]", "known tags stay")
        check(fix("[6:40]"), "[6:34]", "near miss snaps"); check(fix("[10:50]"), "[11:04]", "near miss snaps 2")
        check(fix("x [20:00] y"), "x  y", "far tag dropped")
        check(fix("[6:3]"), "[6:34]", "cut-off seconds"); check(fix("[5:6]"), "", "5:6 dropped"); check(fix("[7:8]"), "", "7:8 dropped")
        check(fix("[8:03, 11:04, 7]"), "[8:03] [11:04]", "list split"); check(fix("[21]"), "", "bare number")
        check(fix("[3:41-6:34]"), "[3:41] [6:34]", "range"); check(fix("[8:03，8:05]"), "[8:03]", "same note once")
        check(fix("[8：03]"), "[8:03]", "full-width colon"); check(fix("[1:02:20]"), "[1:02:15]", "hours snap"); check(fix("[1:62:15]"), "", "bad minutes")
        check(fix("[S1] [note] [[2]] [a1]"), "[S1] [note] [[2]] [a1]", "other brackets")
        check(ReaderProtocol.repairTimestamps("[5:03]", known: ["05:03"]), "[05:03]", "the notes' own spelling")

        print(failures == 0 ? "guard+plan PASS" : "guard+plan: \(failures) failure(s)"); exit(failures == 0 ? 0 : 1)
    }
}
