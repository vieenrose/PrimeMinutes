// macOS host test: the opt-in restart guard v1 (RestartGuard.swift, twin of restart_guard.py) and the Option C decoding
// parity of a one-pass card: temperature 0 and the `restart_guard` key. Called from OnePassTests (same compile unit).
//
// `golden` was produced by running the Python reference (/home/luigi/.orca/bots/sloth/scratch/prime6_optC/opus_q12_audit/
// scripts/restart_guard.py, `guard(prose, plan, mode="v1")`) on each prose/plan pair: kept / line / reason are its outputs.
import Foundation

enum RestartGuardTests {
    struct Case: Decodable { let name: String, prose: String, plan: String, kept: String, line: Int?, reason: String? }

    static func run(_ check: (Bool, String) -> Void, base: String, prime: ModelCard) {
        // 1. Python parity
        let cases = try! JSONDecoder().decode([Case].self, from: Data(golden.utf8))
        for c in cases {
            let r = RestartGuard.guardV1(c.prose, plan: c.plan)
            check(r?.reason == c.reason && r?.line == c.line && (r?.kept ?? c.prose) == c.kept, "restart guard v1 = python: \(c.name): got \(String(describing: r?.reason)) @\(String(describing: r?.line))")
        }
        check(cases.count >= 15 && cases.contains { $0.reason == "divider" } && cases.contains { $0.reason == "dup_title" }
              && cases.contains { $0.reason == "bold_restart" } && cases.contains { $0.reason == "replan" } && cases.contains { $0.reason == "replay_8gram" }, "every v1 reason is covered")
        // apply(): the plan line stays in front, the cut body follows
        let plan = "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）"
        let body = "## 甲\n\n第一句 [0:10]。\n\n## 乙\n\n第二句 [1:10]。"
        let cut = RestartGuard.v1.apply(plan + "\n\n" + body + "\n\n---\n\n## 甲\n\n重來")
        check(cut?.reason == "divider" && cut?.text == plan + "\n\n" + body, "apply keeps the plan line and cuts the body: \(String(describing: cut))")
        check(RestartGuard.v1.apply(plan + "\n\n" + body) == nil, "no restart: nothing cut")
        check(RestartGuard.none.apply(plan + "\n\n" + body + "\n\n---\n\n## 甲") == nil, "guard off: never cuts")
        let noPlan = RestartGuard.v1.apply("## 甲\n\nx\n\n---")
        check(noPlan == nil, "no plan line = six topics expected: a divider after one topic is not a restart")

        // 2. Card parsing
        func card(_ extra: String, sampler: String = #""sampler":{"top_k":40,"top_p":0.95,"temp":0.7,"chain":true}"#) -> ModelCard? {
            let j = #"{"schema":1,"name":"x","template":{"bos":"<bos>","bos_id":2,"system":"s","user":"u","model":"m","end":"e","sep":"\n","stop_ids":[1]},"# + sampler
                + #","title":{"prompt":"{outline}","max_tokens":8},"ask":{"answer_tokens":8,"no_excerpts":"-","system":{"en":"s"}},"mode":"one_pass""# + extra + "}"
            return try? ModelCard.parse(Data(j.utf8))
        }
        let op = #""one_pass":{"prompt":"{transcript}","max_tokens":100"#
        check(prime.onePass?.restartGuard == RestartGuard.none && ModelCard.load("prime6-2gb-v6").onePass?.restartGuard == RestartGuard.none, "shipped Prime6-3.5GB / 2GB cards: guard off")
        check(prime.sampler.temp == 0.7, "shipped card keeps T 0.7")
        check(card("," + op + "}")?.onePass?.restartGuard == RestartGuard.none, "absent key: off")
        check(card("," + op + #","restart_guard":"none"}"#)?.onePass?.restartGuard == RestartGuard.none, "\"none\": off")
        check(card("," + op + #","restart_guard":"v1"}"#)?.onePass?.restartGuard == .v1, "one_pass.restart_guard v1")
        check(card("," + op + #","min_length":{"restart_guard":"v1"}}"#)?.onePass?.restartGuard == .v1, "one_pass.min_length.restart_guard v1")
        check(card(#","restart_guard":"v1","# + op + "}")?.onePass?.restartGuard == .v1, "top-level restart_guard v1")
        check(card(#","min_length":{"restart_guard":"v1","min_chars":1500},"# + op + "}")?.onePass?.restartGuard == .v1, "top-level min_length.restart_guard v1")
        check(card("," + op + "}", sampler: #""sampler":{"top_k":40,"top_p":0.95,"temp":0,"restart_guard":"v1"}"#)?.onePass?.restartGuard == .v1, "sampler.restart_guard v1")
        check(card("," + op + "}", sampler: #""sampler":{"top_k":40,"top_p":0.95,"temp":0,"min_length":{"restart_guard":"v1"}}"#)?.onePass?.restartGuard == .v1, "sampler.min_length.restart_guard v1")
        check(card(#","restart_guard":"none","# + op + #","restart_guard":"v1"}"#)?.onePass?.restartGuard == .v1, "the most specific place wins")
        check(card("," + op + #","restart_guard":"v2"}"#) == nil, "a guard this build does not have is refused, not ignored")
        // 3. Temperature: `temperature` is read like `temp`, 0 stays 0
        check(card("," + op + "}", sampler: #""sampler":{"top_k":40,"top_p":0.95,"temperature":0.0,"chain":true}"#)?.sampler.temp == 0, "temperature 0.0")
        check(card("," + op + "}", sampler: #""sampler":{"top_k":40,"top_p":0.95,"temp":0.0}"#)?.sampler.temp == 0, "temp 0.0")
        check(card("," + op + "}", sampler: #""sampler":{"top_k":40,"top_p":0.95,"temperature":0.3}"#)?.sampler.temp == 0.3, "temperature 0.3")
        check(card("," + op + "}", sampler: #""sampler":{"top_k":40,"top_p":0.95}"#) == nil, "no temperature at all: refused, not 0.7")

        // 4. The lane: off = the Prime6 rounds as before; v1 ends the part at the first restart
        let restart = "# 計畫：A（0:00–0:10）\n\n## A\n\n短 [0:00]。\n\n---\n\n## A\n\n重來 [0:00]。"
        func run(_ guardJson: String, _ reply: @escaping (Int) -> String) -> (FakeOnePass, String) {
            let c = card(#","one_pass":{"prompt":"H{transcript}T","max_tokens":10,"context":4000,"slack_tokens":10,"min_chars":60,"min_fraction":1.0,"min_rounds":2"# + guardJson + "}")!
            let llm = FakeOnePass(); llm.reply = reply
            let lane = OnePassLane(llm: llm, card: c)
            try! lane.start(); try! lane.offer(Line(startS: 0, speaker: "S1", text: String(repeating: "說", count: 100)))
            return (llm, try! lane.finish().minutes)
        }
        let (offLlm, offMin) = run("") { k in k == 1 ? restart : (k == 2 ? "續" : "完。") }
        check(offLlm.generated.count > 1 && offMin.contains("重來"), "guard off: the restart reply is extended as before (\(offLlm.generated.count) calls)")
        let (v1Llm, v1Min) = run(#","restart_guard":"v1""#) { k in k == 1 ? restart : (k == 2 ? "續" : "完。") }
        check(v1Llm.generated.count == 1 && !v1Min.contains("重來") && !v1Min.contains("---") && v1Min.contains("短 [0:00]。"), "v1: a restart in the first reply is cut and the part is final: \(v1Min.debugDescription) (\(v1Llm.generated.count) calls)")
        let first = "# 計畫：A（0:00–0:10）\n\n## A\n\n短 [0:00]。"
        let (extLlm, extMin) = run(#","restart_guard":"v1""#) { k in k == 1 ? first : (k == 2 ? "長句 [0:05]。\n\n---\n\n## A\n\n再來" : "不該被呼叫") }
        check(extLlm.generated.count == 2 && extMin.contains("長句") && !extMin.contains("再來") && !extMin.contains("---"), "v1: a restart in a continuation is cut and ends the part: \(extMin.debugDescription) (\(extLlm.generated.count) calls)")
        let (okLlm, okMin) = run(#","restart_guard":"v1""#) { k in k == 1 ? first : (k == 2 ? "長" + String(repeating: "字", count: 30) : "完。") }
        let (okOffLlm, okOffMin) = run("") { k in k == 1 ? first : (k == 2 ? "長" + String(repeating: "字", count: 30) : "完。") }
        check(okLlm.generated.count == okOffLlm.generated.count && okMin == okOffMin, "v1 with no restart: identical to guard off")
    }

    static let golden = #"""
[
 {
  "name": "clean (no restart)",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": null,
  "reason": null
 },
 {
  "name": "divider after all topics",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n---\n\n## 甲\n\n再來一次",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": 8,
  "reason": "divider"
 },
 {
  "name": "bold restart",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n**總結**\n\n更多",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": 8,
  "reason": "bold_restart"
 },
 {
  "name": "replan",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n# 計畫：丙（0:00–1:00）\n\n## 丙",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": 8,
  "reason": "replan"
 },
 {
  "name": "replan star",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n**計畫：丙",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": 8,
  "reason": "replan"
 },
 {
  "name": "dup title",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮。\n\n## 甲\n\n五亟亪亵什介他仡们价伂伍优伣伮伹佄住佚佥佰佻來侑侜侧侲侽俈俓。",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮。",
  "line": 8,
  "reason": "dup_title"
 },
 {
  "name": "dup title ignoring commas and space",
  "prose": "## 甲 乙\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。\n\n## 甲，乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮。",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲 乙\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。",
  "line": 4,
  "reason": "dup_title"
 },
 {
  "name": "replay 8gram",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": 8,
  "reason": "replay_8gram"
 },
 {
  "name": "replay needs 10 grams (short line passes)",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n短句重複短句",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n短句重複短句",
  "line": null,
  "reason": null
 },
 {
  "name": "divider before topics are done is kept",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。\n\n---\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮。",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。\n\n---\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮。",
  "line": null,
  "reason": null
 },
 {
  "name": "no plan means six topics",
  "prose": "## T0\n\n佲佽侈侓侞侩侴便俊俕俠俫俶倁倌倗倢倭倸偃偎偙偤偯偺傅傐傛傦傱。\n\n## T1\n\n侗侢侭侸促俎俙俤俯俺倅倐倛倦倱值假偒偝偨偳偾傉傔傟傪債僀僋僖。\n\n## T2\n\n侼俇俒保俨俳俾倉倔借倪倵偀偋偖偡偬偷傂傍傘傣傮傹僄像僚僥僰僻。\n\n## T3\n\n信俬俷倂倍倘倣倮倹偄偏做健偰偻傆傑傜傧傲傽僈僓僞僩僴僿儊儕儠。\n\n## T4\n\n倆們倜倧倲倽偈偓偞偩側偿傊傕傠傫傶僁僌僗僢僭僸儃儎儙儤儯儺充。\n\n## T5\n\n倫倶偁偌偗偢偭偸傃傎備傤傯傺僅僐僛僦僱僼儇儒儝儨儳儾光兔兟兪。\n\n---\n\nx",
  "plan": "",
  "kept": "## T0\n\n佲佽侈侓侞侩侴便俊俕俠俫俶倁倌倗倢倭倸偃偎偙偤偯偺傅傐傛傦傱。\n\n## T1\n\n侗侢侭侸促俎俙俤俯俺倅倐倛倦倱值假偒偝偨偳偾傉傔傟傪債僀僋僖。\n\n## T2\n\n侼俇俒保俨俳俾倉倔借倪倵偀偋偖偡偬偷傂傍傘傣傮傹僄像僚僥僰僻。\n\n## T3\n\n信俬俷倂倍倘倣倮倹偄偏做健偰偻傆傑傜傧傲傽僈僓僞僩僴僿儊儕儠。\n\n## T4\n\n倆們倜倧倲倽偈偓偞偩側偿傊傕傠傫傶僁僌僗僢僭僸儃儎儙儤儯儺充。\n\n## T5\n\n倫倶偁偌偗偢偭偸傃傎備傤傯傺僅僐僛僦僱僼儇儒儝儨儳儾光兔兟兪。",
  "line": 24,
  "reason": "divider"
 },
 {
  "name": "no plan, five topics + divider kept",
  "prose": "## T0\n\n佲佽侈侓侞侩侴便俊俕俠俫俶倁倌倗倢倭倸偃偎偙偤偯偺傅傐傛傦傱。\n\n## T1\n\n侗侢侭侸促俎俙俤俯俺倅倐倛倦倱值假偒偝偨偳偾傉傔傟傪債僀僋僖。\n\n## T2\n\n侼俇俒保俨俳俾倉倔借倪倵偀偋偖偡偬偷傂傍傘傣傮傹僄像僚僥僰僻。\n\n## T3\n\n信俬俷倂倍倘倣倮倹偄偏做健偰偻傆傑傜傧傲傽僈僓僞僩僴僿儊儕儠。\n\n## T4\n\n倆們倜倧倲倽偈偓偞偩側偿傊傕傠傫傶僁僌僗僢僭僸儃儎儙儤儯儺充。\n\n---\n\nx",
  "plan": "",
  "kept": "## T0\n\n佲佽侈侓侞侩侴便俊俕俠俫俶倁倌倗倢倭倸偃偎偙偤偯偺傅傐傛傦傱。\n\n## T1\n\n侗侢侭侸促俎俙俤俯俺倅倐倛倦倱值假偒偝偨偳偾傉傔傟傪債僀僋僖。\n\n## T2\n\n侼俇俒保俨俳俾倉倔借倪倵偀偋偖偡偬偷傂傍傘傣傮傹僄像僚僥僰僻。\n\n## T3\n\n信俬俷倂倍倘倣倮倹偄偏做健偰偻傆傑傜傧傲傽僈僓僞僩僴僿儊儕儠。\n\n## T4\n\n倆們倜倧倲倽偈偓偞偩側偿傊傕傠傫傶僁僌僗僢僭僸儃儎儙儤儯儺充。\n\n---\n\nx",
  "line": null,
  "reason": null
 },
 {
  "name": "star divider",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n***\n",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": 8,
  "reason": "divider"
 },
 {
  "name": "underscore divider",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n___",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": 8,
  "reason": "divider"
 },
 {
  "name": "trailing blank lines cut",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n\n\n---",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": 10,
  "reason": "divider"
 },
 {
  "name": "cut at first line",
  "prose": "---\n## 甲",
  "plan": "",
  "kept": "---\n## 甲",
  "line": null,
  "reason": null
 },
 {
  "name": "emoji and astral chars in grams",
  "prose": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤𠮷𠮷𠮷。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤𠮷𠮷𠮷。",
  "plan": "# 計畫：甲（0:00–1:00）；乙（1:00–2:00）",
  "kept": "## 甲\n\n严丰主乆乑乜乧乲乽予亓亞亩亴亿今仕仠仫件企伌众伢伭伸佃低余佤𠮷𠮷𠮷。乊乕习乫乶亁二亗亢亭亸仃从仙令仯仺伅伐伛伦伱似佇佒佝佨佳佾侉 [0:10]。\n\n## 乙\n\n乯乺亅亐些亦亱亼仇仒仝仨仳仾伉伔伟伪伵佀佋佖佡佬佷侂侍侘侣侮 [1:10]。",
  "line": 8,
  "reason": "replay_8gram"
 }
]
"""#
}
