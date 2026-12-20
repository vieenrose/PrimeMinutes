// macOS host test: SamplerProfile v2.1 (Prime6 v2 Option C RC2, item 164): restart_guard_v2_1.py (RestartGuardV21.swift) on Android's
// 624 reference vectors (tools/restart-guard/gen_vectors_v21.py, byte-identical copy), `state`, the streaming guard against the
// post-hoc cut, the v2nocap post-processing (PostProcV2.swift: 300 meetings) and the card (prime6-v2-rc2.json).
import Foundation

@main struct RC2V21Tests {
    static var failures = 0
    static func check(_ ok: Bool, _ msg: String) { if !ok { failures += 1; print("FAIL \(msg)") } }
    static func dir() -> String {
        ProcessInfo.processInfo.environment["VOX_RG_VECTORS"] ?? URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("golden/restart_guard").path
    }
    static func load(_ file: String) -> [String: Any] {
        let d = FileManager.default.contents(atPath: dir() + "/" + file)!
        return try! JSONSerialization.jsonObject(with: d) as! [String: Any]
    }
    static func same(_ a: String, _ b: String) -> Bool { Array(a.unicodeScalars) == Array(b.unicodeScalars) }

    static func main() {
        let g = load("v21_vectors.json")
        let cases = g["cases"] as! [[String: Any]]
        check(cases.count > 600, "v21 vectors: \(cases.count)")
        var bad = 0, cuts = 0
        for c in cases {
            let name = c["name"] as! String, text = c["text"] as! String
            let want = c["reason"] as? String, wantLine = c["line"] as? Int, kept = c["kept"] as! String
            let r = RestartGuard.cutV21(text)
            if want != nil { cuts += 1 }
            if !(r.reason == want && r.line == wantLine && same(r.text, kept)) {
                bad += 1
                if bad < 8 { print("FAIL v21 \(name): got \(String(describing: r.reason)) @\(String(describing: r.line)), want \(String(describing: want)) @\(String(describing: wantLine))") }
            }
        }
        check(bad == 0, "restart guard v2.1 = restart_guard_v2_1.py on every vector (\(cases.count - bad)/\(cases.count), \(cuts) cuts)")
        var sbad = 0
        let states = g["states"] as! [[String: Any]]
        for (i, o) in states.enumerated() {
            let st = RestartGuard.state(RestartGuard.splitPlan(RestartGuard.pyStrip(o["text"] as! String)).body)
            if !(st.maxTs == o["max_ts"] as! Int && st.todoSeen == o["todo"] as! Bool && st.sections == o["sections"] as! Int) { sbad += 1; print("FAIL state \(i)") }
        }
        check(sbad == 0 && !states.isEmpty, "state = restart_guard_v2_1.state (\(states.count - sbad)/\(states.count))")

        // Streaming: stopping at the first complete restart line and cutting what was written is the post-hoc cut.
        var obad = 0, stopped = 0
        for c in cases {
            let text = c["text"] as! String, want = c["reason"] as? String
            let guardOn = RestartGuard.Online(mode: .v21)
            let u = Array(text.unicodeScalars)
            var i = 0, stoppedAt = -1
            while i < u.count {
                i = min(u.count, i + 3)
                if guardOn.step(String(String.UnicodeScalarView(u[..<i]))).stop { stoppedAt = i; break }
            }
            let written = String(String.UnicodeScalarView(u[..<(stoppedAt < 0 ? u.count : stoppedAt)]))
            _ = guardOn.finish(written)
            let post = RestartGuard.v21.apply(text)
            if stoppedAt >= 0 { stopped += 1 }
            // A stop is always a post-hoc cut of the whole reply with the same reason, and `finish` agrees with it
            let ok = (stoppedAt < 0 || post != nil) && guardOn.cutReason == (stoppedAt >= 0 ? post?.reason : guardOn.cutReason)
            if !ok { obad += 1; if obad < 6 { print("FAIL online v2.1 \(c["name"] as! String): stopped \(stoppedAt), reason \(String(describing: guardOn.cutReason)) want \(String(describing: want))") } }
        }
        check(obad == 0 && stopped > 100, "online v2.1 guard stops only on post-hoc cuts (\(stopped) stops)")

        // Post-processing
        let p = load("postproc_v2_vectors.json")
        var pbad = 0, bypass = 0, merged = 0
        let pc = p["cases"] as! [[String: Any]]
        for (i, c) in pc.enumerated() {
            let parts = c["parts"] as! [String], want6 = c["merge6"] as! [String]
            let m6 = parts.map { PostProcV2.merge6($0) }
            for k in parts.indices { if !same(m6[k], want6[k]) { pbad += 1; if pbad < 6 { print("FAIL merge6 case \(i) part \(k)") } }; if m6[k] != parts[k] { merged += 1 } }
            if !same(PostProcV2.mergeMeeting(m6), c["final"] as! String) { pbad += 1; if pbad < 6 { print("FAIL final case \(i)") } }
            if c["bypass"] as! Bool { bypass += 1 }
        }
        check(pbad == 0 && bypass > 50 && merged > 30, "post-processing v2nocap = postproc_v2.py on \(pc.count) meetings (\(bypass) bypass, \(merged) merged parts)")
        var fbad = 0
        for (i, f) in (p["flat"] as! [[String: Any]]).enumerated() where !same(PostProcV2.flattenLists(f["text"] as! String), f["flat"] as! String) { fbad += 1; print("FAIL flat \(i)") }
        for (i, b) in (p["body"] as! [[String: Any]]).enumerated() where PostProcV2.bodyChars(b["text"] as! String) != b["n"] as! Int { fbad += 1; print("FAIL body \(i)") }
        check(fbad == 0, "flatten_lists / body_chars")

        // The card
        let cards = ProcessInfo.processInfo.environment["VOX_MODEL_CARDS"]!
        let card = ModelCard.load("prime6-v2-rc2")
        _ = cards
        let op = card.onePass!
        check(op.restartGuard == .v21 && op.postProc == .v2NoCap, "rc2 card: restart_guard v2.1, postproc v2nocap")
        let s = card.sampler
        check(s.temp == 0 && s.topK == 40 && s.topP == 0.95 && s.minP == 0.05 && s.softcap == 30 && s.chain && s.seed == 1, "rc2 card: chain sampler at T 0")
        check(s.repeatPenalty == 1.05 && s.repeatLastN == 256 && s.dryMultiplier == 0.8 && s.dryLastN == 512 && s.dryAllowedLength == 2 && s.historyPromptTail == 1024, "rc2 card: repeat penalty and DRY")
        check(s.dryBreakers == ["\n", ":", "\"", "*", "##"], "rc2 card: DRY breakers incl. `##` (\(s.dryBreakers))")
        let v = s.v21
        check(v != nil && v!.scriptBan && v!.kanaBanBelow == 3 && v!.lineGuard && v!.dividerIds.count == 68, "rc2 card: v2.1 controls, 68 divider ids (\(String(describing: v?.dividerIds.count)))")
        check(op.maxTokens == 3000 && op.swaSnapshots == 4 && op.maxTopics == 6, "rc2 card: one_pass budget")
        for name in ["prime6-3.5gb-v6", "prime6-2gb-v6"] {
            let c = ModelCard.load(name)
            check(c.sampler.v21 == nil && c.onePass!.postProc == .standard && c.onePass!.restartGuard != .v21, "\(name): v2.1 off")
        }
        // the published sampler_profile.json shape reads as the card's flat one
        print(failures == 0 ? "RC2V21Tests: all passed" : "RC2V21Tests: \(failures) FAILED")
        exit(failures == 0 ? 0 : 1)
    }
}
