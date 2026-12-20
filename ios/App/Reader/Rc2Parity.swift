import Foundation
import os
import UIKit

#if VOX_REAL_READER && VOX_DEV

@_silgen_name("proc_regionfilename") private func rc2_proc_regionfilename(_ pid: Int32, _ address: UInt64, _ buffer: UnsafeMutableRawPointer?, _ size: UInt32) -> Int32
@_silgen_name("proc_pid_rusage") private func rc2_proc_pid_rusage(_ pid: Int32, _ flavor: Int32, _ buffer: UnsafeMutablePointer<rusage_info_t?>?) -> Int32

/// The on-device parity run of Prime6 v2 RC2 (Option C, SamplerProfile v2.1, item 164): the Swift twin of Android's
/// `Rc2ParityTest` (the same jobs file, the same outputs). Started by `VOX_RC2PARITY=parts|probes|speed` at launch; reads
/// `Documents/rc2/jobs_dev.json` (the reference's HF-rendered prompt ids and transcripts, tools/rc2-parity/mkjobs.py) and the
/// model files next to it (`Documents/rc2/`: auxiliary, embedders, tokenizer.spiece, the RC2 main graph and its `.ids`), writes
/// `Documents/rc2/out/<sid>.json` / `probes.json` / `speed.json`. `VOX_RC2_ONLY=sid,sid`, `VOX_RC2_ONLINE=1` (the lane's
/// streaming guard instead of the reference's post-hoc order), `VOX_RC2_THREADS`, `VOX_RC2_FORCED=0`, `VOX_RC2_REPLAY=<dir>` (Gate A: recorded reference logits instead of the model), `VOX_RC2_JOBS=<path>` (another jobs file).
enum Rc2Parity {
    private static let log = Logger(subsystem: "studio.primeminutes", category: "rc2parity")
    private static func peakMB() -> Double {
        var i = task_vm_info_data_t(); var c = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size)
        _ = withUnsafeMutablePointer(to: &i) { $0.withMemoryRebound(to: integer_t.self, capacity: Int(c)) { task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &c) } }
        return Double(i.ledger_phys_footprint_peak) / 1_048_576
    }
    private static func footprintMB() -> Double {
        var i = task_vm_info_data_t(); var c = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size)
        _ = withUnsafeMutablePointer(to: &i) { $0.withMemoryRebound(to: integer_t.self, capacity: Int(c)) { task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &c) } }
        return Double(i.phys_footprint) / 1_048_576
    }
    private static func residentMB() -> Double {
        var i = task_vm_info_data_t(); var c = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size)
        _ = withUnsafeMutablePointer(to: &i) { $0.withMemoryRebound(to: integer_t.self, capacity: Int(c)) { task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &c) } }
        return Double(i.resident_size) / 1_048_576
    }
    private static func majorFaults() -> Int { var u = rusage(); getrusage(RUSAGE_SELF, &u); return Int(u.ru_majflt) }
    private static func diskReadMB() -> Double {
        var ri = rusage_info_v4()
        let r = withUnsafeMutablePointer(to: &ri) { $0.withMemoryRebound(to: rusage_info_t?.self, capacity: 1) { rc2_proc_pid_rusage(getpid(), 4, $0) } }
        return r == 0 ? Double(ri.ri_diskio_bytesread) / 1_048_576 : -1
    }
    /// vmmap-like summary of the process: file-backed regions grouped by file (resident / dirty / swapped MB) and the largest anonymous ones.
    private static func regionReport(_ tag: String) {
        var addr: vm_address_t = 0
        var files: [String: (res: Int, dirty: Int, swap: Int, size: Int)] = [:]
        var anon: [(size: Int, res: Int, dirty: Int, swap: Int, addr: UInt)] = []
        let pg = Int(vm_page_size)
        while true {
            var size: vm_size_t = 0
            var info = vm_region_extended_info_data_t()
            var count = mach_msg_type_number_t(MemoryLayout<vm_region_extended_info_data_t>.size / MemoryLayout<Int32>.size)
            var obj: mach_port_t = 0
            let kr = withUnsafeMutablePointer(to: &info) { $0.withMemoryRebound(to: Int32.self, capacity: Int(count)) { vm_region_64(mach_task_self_, &addr, &size, VM_REGION_EXTENDED_INFO, $0, &count, &obj) } }
            if kr != KERN_SUCCESS { break }
            var buf = [CChar](repeating: 0, count: 1024)
            let n = rc2_proc_regionfilename(getpid(), UInt64(addr), &buf, 1024)
            let res = Int(info.pages_resident) * pg, dirty = Int(info.pages_dirtied) * pg, swap = Int(info.pages_swapped_out) * pg
            if n > 0 {
                let name = (String(cString: buf) as NSString).lastPathComponent
                let o = files[name] ?? (0, 0, 0, 0)
                files[name] = (o.res + res, o.dirty + dirty, o.swap + swap, o.size + Int(size))
                if name.hasPrefix("per_layer") || name.hasPrefix("embedder"), res + swap > 4_194_304 || size > 268_435_456 {
                    var bi = vm_region_basic_info_data_64_t(); var bc = mach_msg_type_number_t(MemoryLayout<vm_region_basic_info_data_64_t>.size / MemoryLayout<Int32>.size); var a2 = addr; var s2: vm_size_t = 0; var o2: mach_port_t = 0
                    _ = withUnsafeMutablePointer(to: &bi) { $0.withMemoryRebound(to: Int32.self, capacity: Int(bc)) { vm_region_64(mach_task_self_, &a2, &s2, VM_REGION_BASIC_INFO_64, $0, &bc, &o2) } }
                    say("REGIONS \(tag) \(name) @\(String(addr, radix: 16)) size \(Int(size) / 1_048_576) MB prot \(bi.protection) max \(bi.max_protection) res \(res / 1_048_576) dirty \(dirty / 1_048_576) swap \(swap / 1_048_576) share \(info.share_mode) shadow \(info.shadow_depth) ref \(info.ref_count)")
                }
            } else if res + swap > 0 { anon.append((Int(size), res, dirty, swap, UInt(addr))) }
            addr += size
        }
        let mb = { (x: Int) in x / 1_048_576 }
        for (name, v) in files.sorted(by: { $0.value.res > $1.value.res }).prefix(8) where v.res > 8_388_608 {
            say("REGIONS \(tag) file \(name): mapped \(mb(v.size)) MB, resident \(mb(v.res)) MB, dirty \(mb(v.dirty)) MB, swapped \(mb(v.swap)) MB")
        }
        let aRes = anon.reduce(0) { $0 + $1.res }, aDirty = anon.reduce(0) { $0 + $1.dirty }, aSwap = anon.reduce(0) { $0 + $1.swap }
        say("REGIONS \(tag) anonymous total: resident \(mb(aRes)) MB, dirty \(mb(aDirty)) MB, swapped \(mb(aSwap)) MB in \(anon.count) regions")
        for a in anon.sorted(by: { $0.res + $0.swap > $1.res + $1.swap }).prefix(10) where a.res + a.swap > 16_777_216 {
            say("REGIONS \(tag) anon @\(String(a.addr, radix: 16)): size \(mb(a.size)) MB, resident \(mb(a.res)) MB, dirty \(mb(a.dirty)) MB, swapped \(mb(a.swap)) MB")
        }
    }
    /// An env path: absolute, or relative to Documents/rc2 (a device run cannot know its container's path).
    private static func envPath(_ key: String) -> String? {
        Dev.env[key].map { $0.hasPrefix("/") ? $0 : NSHomeDirectory() + "/Documents/rc2/" + $0 }
    }
    private static func fileMB(_ path: String) -> Int { Int(((try? FileManager.default.attributesOfItem(atPath: path)[.size] as? Int64) ?? 0) / 1_048_576) }
    private static func say(_ s: String) {
        NSLog("RC2PARITY %@", s)
        let f = URL(fileURLWithPath: NSHomeDirectory() + "/Documents/rc2/log.txt")
        let line = s + "\n"
        if let h = try? FileHandle(forWritingTo: f) { h.seekToEndOfFile(); h.write(line.data(using: .utf8)!); try? h.close() } else { try? line.write(to: f, atomically: true, encoding: .utf8) }
    }

    struct Rig { let engine: MfaEngine; let tok: SpTokenizer; let session: MfaSession; let card: ModelCard }

    private static func rig(dir: String) throws -> Rig {
        let cardName = Dev.env["VOX_RC2_CARD"] ?? "prime6-v2-rc2"
        let mainFile = Dev.env["VOX_RC2_MAIN"] ?? "optC_phaseB_opd80_main.tflite"
        let card = ModelCard.load(cardName)
        let threads = Int(Dev.env["VOX_RC2_THREADS"] ?? "") ?? 4
        let tok = try SpTokenizer(path: dir + "/tokenizer.spiece")
        let t0 = Date()
        let e = try MfaEngine(dir: dir, ctx: Int(Dev.env["VOX_RC2_CTX"] ?? "") ?? 32768, threads: threads, weightCache: dir + "/" + mainFile + ".xnnpack_cache", stopIds: card.template.stopIds,
                              main: mainFile)
        say("engine loaded in \(Int(Date().timeIntervalSince(t0) * 1000)) ms, threads \(threads), card \(cardName), main \(mainFile) \(fileMB(dir + "/" + mainFile)) MB, weight cache \(fileMB(dir + "/" + mainFile + ".xnnpack_cache")) MB, per-layer \(fileMB(dir + "/per_layer_embedder_quantized.tflite")) MB, embedder \(fileMB(dir + "/embedder_quantized.tflite")) MB, footprint \(Int(footprintMB())) MB, resident \(Int(residentMB())) MB")
        regionReport("after load")
        e.setSwaGuard(512)
        if let n = card.onePass?.swaSnapshots, n > 0 { e.setSwaSnapshots(n) }
        return Rig(engine: e, tok: tok, session: MfaSession(engine: e, tok: tok, topK: card.sampler.topK, topP: card.sampler.topP, template: card.template), card: card)
    }

    private static func ints(_ a: Any?) -> [Int] { (a as? [NSNumber])?.map { $0.intValue } ?? [] }

    static func run(_ mode: String) async {
        // A parity run lasts hours: keep the screen on, or iOS suspends the app when the phone locks.
        await MainActor.run { UIApplication.shared.isIdleTimerDisabled = true }
        let dir = NSHomeDirectory() + "/Documents/rc2"
        do {
            let jobsData = try Data(contentsOf: URL(fileURLWithPath: envPath("VOX_RC2_JOBS") ?? dir + "/jobs_dev.json"))
            let root = try JSONSerialization.jsonObject(with: jobsData) as! [String: Any]
            let out = dir + "/out"; try FileManager.default.createDirectory(atPath: out, withIntermediateDirectories: true)
            let r = try rig(dir: dir)
            switch mode {
            case "probes": try probes(r, root["probes"] as! [[String: Any]], out)
            case "speed": try speed(r, root["jobs"] as! [[String: Any]], out)
            case "gateb": try gateb(r, root["jobs"] as! [[String: Any]], dir + "/gateb")
            default: try parts(r, root["jobs"] as! [[String: Any]], out)
            }
            say("DONE \(mode)")
        } catch { say("FAILED \(mode): \(error)") }
    }

    /// Gate B: the engine's raw logits for `VOX_RC2_STEPS` (128) teacher-forced steps after each part's prompt (the reference's
    /// tokens: `VOX_RC2_REPLAY`/<sid>/req_000.json "out") to `<out>/<sid>/req_000.rph` (logit_rec.h), byte-compared with the
    /// reference engine's (tools/rc2-parity/gateb_cli.cc) on the same ISA.
    private static func gateb(_ r: Rig, _ jobs: [[String: Any]], _ out: String) throws {
        let only = Dev.env["VOX_RC2_ONLY"].map { Set($0.split(separator: ",").map(String.init)) }
        let steps = Int(Dev.env["VOX_RC2_STEPS"] ?? "") ?? 128
        guard let replay = envPath("VOX_RC2_REPLAY") else { throw ReaderError(description: "VOX_RC2_REPLAY") }
        for j in jobs {
            let sid = j["sid"] as! String
            if let only, !only.contains(sid) { continue }
            let ids = ints(j["ids"])
            let meta = try JSONSerialization.jsonObject(with: Data(contentsOf: URL(fileURLWithPath: "\(replay)/\(sid)/req_000.json"))) as! [String: Any]
            let refOut: [Int] = (meta["out"] as? [NSNumber])?.map { $0.intValue }
                ?? ((try? JSONSerialization.jsonObject(with: Data((meta["out"] as! String).utf8))) as! [NSNumber]).map { $0.intValue }
            let forced = Array(refOut.prefix(steps))
            let d = "\(out)/\(sid)"
            try? FileManager.default.removeItem(atPath: d)
            try FileManager.default.createDirectory(atPath: d, withIntermediateDirectories: true)
            try r.engine.reset()
            r.engine.setForced(forced)
            r.engine.setRecord(d)
            let t0 = Date()
            _ = try r.engine.generate(ids, maxNew: forced.count, temp: 0, topK: 1, topP: 1, seed: 0)
            r.engine.setRecord("")
            say("\(sid) gateb: \(ids.count) prompt tokens, \(forced.count) steps in \(Int(Date().timeIntervalSince(t0))) s")
        }
    }

    private static func write(_ o: [String: Any], _ path: String) {
        if let d = try? JSONSerialization.data(withJSONObject: o, options: [.sortedKeys]) { try? d.write(to: URL(fileURLWithPath: path)) }
    }

    private static func tables(_ r: Rig) -> [String: Any] {
        let brk1 = Set(r.tok.idsContaining("\n:\"*")), h2 = r.tok.idsContainingText("##")
        return ["stats": r.engine.tableStats().map { NSNumber(value: $0) }, "brk_single": brk1.count, "brk2_total": h2.count, "brk2_added": h2.filter { !brk1.contains($0) }.count,
                "vocab": r.tok.tokenTexts().offsets.count - 1]
    }

    private static func parts(_ r: Rig, _ jobs: [[String: Any]], _ out: String) throws {
        let only = Dev.env["VOX_RC2_ONLY"].map { Set($0.split(separator: ",").map(String.init)) }
        let online = Dev.env["VOX_RC2_ONLINE"] == "1"
        let replay = envPath("VOX_RC2_REPLAY")   // Gate A: <dir>/<sid>/req_NNN.bin recorded by the reference (replay.h)
        let op = r.card.onePass!
        for j in jobs {
            let sid = j["sid"] as! String
            if let only, !only.contains(sid) { continue }
            let dest = out + "/\(sid)\(replay != nil ? ".replay" : "")\(online ? ".online" : "").json"
            if FileManager.default.fileExists(atPath: dest) { continue }
            let ids = ints(j["ids"]), tx = j["transcript"] as! String
            let known = Set(tx.components(separatedBy: "\n").compactMap(ReaderProtocol.parseLine).map { ReaderProtocol.formatTs($0.startS) }).sorted()
            r.session.reset()
            // Replay: the recorded logits from the prompt on (the prefill then only moves the engine's bookkeeping, no model run).
            if let replay { try? FileManager.default.removeItem(atPath: "\(replay)/\(sid)/replay_report.txt"); r.engine.setReplay("\(replay)/\(sid)") }
            let t0 = Date()
            let n = r.session.append(ids)
            let prefillS = Date().timeIntervalSince(t0)
            say("\(sid) prompt \(ids.count) tok appended=\(n) prefill \(Int(prefillS)) s (\(Int(Double(ids.count) / prefillS)) tok/s) footprint \(Int(footprintMB())) MB")
            guard n == ids.count else { throw ReaderError(description: "append refused: \(n)") }
            let d = OptionCDecoder(llm: r.session, card: r.card, op: op, postHoc: !online, carbon: Dev.env["VOX_RC2_CARBON"] != "0")
            let t1 = Date()
            var nTok = 0; let tDec = Date()
            let raw = d.decode(partText: tx, known: known, onToken: { _ in
                nTok += 1
                if nTok % 100 == 0 { say("  \(sid) decode piece \(nTok), \(Int(Date().timeIntervalSince(tDec))) s, footprint \(Int(footprintMB())) MB, available \(Int(Double(os_proc_available_memory()) / 1_048_576)) MB") }
            })
            let decS = Date().timeIntervalSince(t1)
            var replayReport: String?
            if let replay { r.engine.setReplay(""); replayReport = (try? String(contentsOfFile: "\(replay)/\(sid)/replay_report.txt", encoding: .utf8)) ?? "" }
            let info = d.info!
            let (plan, prose) = PostProcV2.partProse(raw.components(separatedBy: r.card.template.end)[0], maxTopics: op.maxTopics, join: op.mergeJoin)
            var res: [String: Any] = [
                "sid": sid, "online": online, "prompt_tokens": ids.count, "prefill_s": prefillS, "decode_wall_s": decS, "raw": raw, "plan": plan as Any? ?? NSNull(), "prose": prose,
                "min_prose": info.minProse, "t_end": info.tEnd, "pass1_tokens": info.pass1Tokens, "pass1_raw": info.pass1Raw, "pass1_fin": info.pass1Fin,
                "pass1_cut": info.pass1Cut as Any? ?? NSNull(), "fin": info.fin, "cut": info.cut as Any? ?? NSNull(), "meta_cut": info.metaCut,
                "natural_finish": info.naturalFinish, "final_body_chars": info.finalBodyChars,
                "rounds": info.rounds.map { ["round": $0.round, "rem": $0.rem, "ban_section": $0.banSection, "max_ts": $0.maxTs, "new_chars": $0.newChars, "stop": $0.stop, "tokens": $0.tokens] as [String: Any] },
                "vm_hwm_mb": peakMB(), "rss_mb": footprintMB()]
            if let c = info.pass1Ctl {
                res["ctl"] = ["eos_masked_steps": c.eosMaskedSteps, "line_guard_hits": c.lineGuardHits, "body_chars": c.bodyChars, "released": c.releasedName as Any? ?? NSNull(),
                              "rep_stall_checks": c.repStallChecks, "rep_stall_max": c.repStallMax, "anchor_stall_max": c.anchorStallMax] as [String: Any]
            }
            if let replayReport { res["replay_report"] = replayReport }
            if Dev.env["VOX_RC2_FORCED"] != "0", let ref = j["ref_ids"] as? [NSNumber] {
                res["forced"] = forced(r, op, promptLen: ids.count, ref: ref.map { $0.intValue }, minProse: info.minProse)
            }
            if !FileManager.default.fileExists(atPath: out + "/tables.json") { write(tables(r), out + "/tables.json") }
            write(res, dest)
            say("\(sid) done: pass1 \(info.pass1Tokens.count) tok, \(info.rounds.count) rounds, cut=\(info.cut ?? "nil"), fin=\(info.fin), wall \(Int(decS)) s, peak \(Int(peakMB())) MB")
        }
    }

    /// The pass 1 again, teacher-forced with the reference's tokens (see Android `forcedReplay`).
    private static func forced(_ r: Rig, _ op: OnePassCard, promptLen: Int, ref: [Int], minProse: Int) -> [String: Any] {
        r.session.replaceReply(keep: promptLen, text: "")
        r.engine.setForced(ref)
        let t0 = Date()
        _ = r.session.generateControlled(maxTokens: min(op.maxTokens, ref.count), sampler: r.card.sampler, controls: DecodeControls(minProseChars: minProse), ban: [],
                                         seed: r.card.sampler.seed, guard: nil, onToken: { _ in })
        let misses = r.engine.forcedMisses().map { ["step": $0.step, "sampled": $0.sampled, "forced": $0.forced, "gap": Double($0.gap)] as [String: Any] }
        r.session.replaceReply(keep: promptLen, text: "")
        return ["steps": min(op.maxTokens, ref.count), "ref_tokens": ref.count, "misses": misses, "wall_s": Date().timeIntervalSince(t0)]
    }

    /// The three probes of probe.py: HF-rendered ids, T 0, no penalties, v2.1 tables on, no minimum-length mask.
    private static func probes(_ r: Rig, _ probes: [[String: Any]], _ out: String) throws {
        var s = r.card.sampler
        s.repeatPenalty = 1; s.repeatLastN = 0; s.dryMultiplier = 0; s.seed = 1
        var res: [String: Any] = [:]
        for p in probes {
            let ids = ints(p["ids"]), name = p["name"] as! String
            r.session.reset()
            guard r.session.append(ids) == ids.count else { throw ReaderError(description: "probe append") }
            let t0 = Date()
            let text = r.session.generateControlled(maxTokens: p["max_tokens"] as! Int, sampler: s, controls: DecodeControls(), ban: [], seed: 1, guard: nil, onToken: { _ in })
                .components(separatedBy: r.card.template.end)[0]
            say("probe \(name) (\(ids.count) tok, \(Int(Date().timeIntervalSince(t0) * 1000)) ms): \(text)")
            res[name] = text; res[name + "_tokens"] = r.session.lastTokens
        }
        write(res, out + "/probes.json")
    }

    /// Peak memory and speed at ~4k and ~29k tokens.
    private static func speed(_ r: Rig, _ jobs: [[String: Any]], _ out: String) throws {
        var rows: [[String: Any]] = []
        for target in (Dev.env["VOX_RC2_TARGETS"]?.split(separator: ",").compactMap { Int($0) } ?? [4000, 29000]) {
            let j = jobs.min { abs(ints($0["ids"]).count - target) < abs(ints($1["ids"]).count - target) }!
            let ids = ints(j["ids"])
            r.session.reset()
            let t0 = Date()
            guard r.session.append(ids) == ids.count else { throw ReaderError(description: "speed append") }
            let pf = Date().timeIntervalSince(t0)
            regionReport("after prefill"); let f0 = majorFaults(); let res0 = residentMB(); let dk0 = diskReadMB()
            _ = r.session.generateControlled(maxTokens: 64, sampler: r.card.sampler, controls: DecodeControls(), ban: [], seed: 1, guard: nil, onToken: { _ in })
            let faults = majorFaults() - f0; let res1 = residentMB(); let dkMB = diskReadMB() - dk0; regionReport("after decode")
            let st = r.engine.lastStats   // prefilled, reused, generated, prefill_s, decode_s
            let row: [String: Any] = ["sid": j["sid"] as! String, "prompt_tokens": ids.count, "prefill_s": pf, "prefill_tok_s": Double(ids.count) / pf,
                                      "decode_tok_s": st[2] / max(st[4], 0.001), "vm_hwm_mb": peakMB(), "rss_mb": footprintMB(), "resident_mb": res1, "major_faults_decode": faults, "disk_read_mb_decode": dkMB, "available_mb": Double(os_proc_available_memory()) / 1_048_576]
            say("speed \(ids.count) tok: prefill \(Int(Double(ids.count) / pf)) tok/s, decode \(String(format: "%.2f", st[2] / max(st[4], 0.001))) tok/s, peak \(Int(peakMB())) MB, footprint \(Int(footprintMB())) MB, resident \(Int(res0)) -> \(Int(res1)) MB, available \(Int(Double(os_proc_available_memory()) / 1_048_576)) MB, major faults in decode \(faults), disk read \(Int(dkMB)) MB in 64 tokens")
            rows.append(row)
        }
        if let d = try? JSONSerialization.data(withJSONObject: rows, options: [.sortedKeys]) { try? d.write(to: URL(fileURLWithPath: out + "/speed.json")) }
    }
}
#endif
