import Foundation

enum StopFlag { static var on = false }
enum StatusLog { static func add(_ s: String) {} }
enum Stage { static func set(_ s: String) {} }

@main
enum CarbonFixTests {
    static var fails = 0
    static func eq<T: Equatable>(_ name: String, _ want: T, _ got: T) {
        if want != got {
            fails += 1
            print("FAIL \(name):\n  want: \(String(reflecting: want))\n  got : \(String(reflecting: got))")
        }
    }

    static func load(_ dir: String, _ name: String) -> [String: Any] {
        let data = try! Data(contentsOf: URL(fileURLWithPath: dir).appendingPathComponent(name))
        return try! JSONSerialization.jsonObject(with: data) as! [String: Any]
    }

    static func main() {
        let dir = CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "golden"

        // 1. minutes_tidy_vectors.json
        let mt = load(dir, "minutes_tidy_vectors.json")
        for v in mt["dedup"] as! [[String: Any]] {
            eq("dedup/" + (v["name"] as! String), v["out"] as! String, MinutesTidy.dedup(v["in"] as! String))
        }
        for v in mt["quotes"] as! [[String: Any]] {
            eq("quotes/" + (v["name"] as! String), v["out"] as! String, MinutesTidy.quotes(v["in"] as! String))
        }
        for v in mt["twLexicon"] as! [[String: Any]] {
            eq("tw/" + (v["name"] as! String), v["out"] as! String, MinutesTidy.twLexicon(v["in"] as! String))
        }
        for v in mt["tsRollback"] as! [[String: Any]] {
            let c = RestartGuard.cutTsRollback(v["in"] as! String, tStart: v["tStart"] as! Int, tEnd: v["tEnd"] as! Int)
            eq("rb_cut/" + (v["name"] as! String), v["cut"] as! Bool, c.reason != nil)
            eq("rb_out/" + (v["name"] as! String), v["out"] as! String, c.text)
        }

        // 2. title_length_vectors.json
        let tl = load(dir, "title_length_vectors.json")
        for v in tl["units"] as! [[String: Any]] {
            eq("units/" + (v["in"] as! String), v["units"] as! Int, TitleLength.units(v["in"] as! String))
        }
        for v in tl["foreign"] as! [[String: Any]] {
            eq("foreign/" + (v["in"] as! String), v["foreign"] as! Bool, TitleLength.hasForeign(v["in"] as! String))
        }
        let st = tl["step"] as! [String: Any]
        let lc = ModelCard.TitleCard.LengthCtl(
            eosFrom: st["eosFrom"] as! Int,
            hardStop: st["hardStop"] as! Int,
            boost: (st["boost"] as! [NSNumber]).map { $0.floatValue },
            connectors: [],
            connectorPenalty: 6
        )
        for c in st["cases"] as! [[String: Any]] {
            let u = c["units"] as! Int
            let got = TitleLength.step(lc, units: u)
            eq("step_boost/\(u)", (c["boost"] as! NSNumber).floatValue, got.eosBoost)
            eq("step_stop/\(u)", c["stop"] as! Bool, got.stop)
        }
        for v in tl["fitParticles"] as! [[String: Any]] {
            eq("fit/" + (v["in"] as! String), v["out"] as! String, ModelCard.TitleCard.fit(v["in"] as! String, v["max"] as! Int, v["min"] as! Int))
        }
        let rc2 = ModelCard.load("prime6-v2-rc2")
        eq("rc2_script_ban", true, rc2.title.scriptBan)
        eq("rc2_max_chars", 26, rc2.title.maxChars)
        eq("rc2_eos_from", 18, rc2.title.lengthCtl?.eosFrom)
        eq("rc2_hard_stop", 28, rc2.title.lengthCtl?.hardStop)

        // 3. speaker_neutral_vectors.json
        let sn = load(dir, "speaker_neutral_vectors.json")
        for v in sn["cases"] as! [[String: Any]] {
            let nm = v["names"] as! [String: String]
            let known = Set((v["known"] as! [NSNumber]).map { $0.intValue })
            let got = SpeakerRefs.resolveNeutral(v["in"] as! String, named: { nm[String($0)] }, known: known)
            eq("speaker/" + (v["name"] as! String), v["out"] as! String, got)
        }

        if fails > 0 { print("CarbonFixTests: \(fails) FAIL"); exit(1) }
        print("CarbonFixTests PASS")
    }
}
