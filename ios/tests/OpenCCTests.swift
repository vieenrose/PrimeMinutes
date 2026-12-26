import Foundation

/// The app's OpenCC converters over ios/App/Resources/opencc (VOX_OPENCC_DIR): STPhrases' 了解→瞭解 must not
/// swallow the particle 了 plus the next word (討論了解決方案 → 討論瞭解決方案). Same cases as Android OpenCcLiaojieTest,
/// plus the shared bench (golden/opencc_bench.json = Android app/src/test/resources/opencc_bench.json, OpenCcBenchTest).
enum AppLanguage { case test; static let current = AppLanguage.test; var script: ChineseScript { .traditional } }   // OpenCC.swift's TextConv default

@main struct OpenCCTests {
    static func main() {
        var fails = 0
        func eq(_ got: String, _ want: String, _ what: String) { if got != want { fails += 1; print("FAIL \(what): \(got) != \(want)") } }
        let cases = [
            ("会议讨论了解决方案", "會議討論了解決方案"), ("说明了解约流程", "說明了解約流程"),
            ("會議討論了解決方案", "會議討論了解決方案"), ("說明了解約流程", "說明了解約流程"),
            ("明瞭", "明瞭"), ("一目瞭然", "一目瞭然"), ("这很明了", "這很明瞭"), ("这一目了然", "這一目瞭然"),
            ("明了", "明了"), ("一目了然", "一目瞭然"),   // span gating: no character the S→T table changes, left alone
            ("我们需要了解客户", "我們需要了解客戶"), ("据了解", "據了解"), ("讨论了如何推进", "討論了如何推進"),
            ("做完了然后再说", "做完了然後再說"), ("了如指掌", "瞭如指掌"), ("他对这了如指掌", "他對這瞭如指掌"), ("这证明了解法可行", "這證明了解法可行"),
        ]
        for (i, o) in cases {
            eq(OpenCC.generated(.traditional).convert(i), o, "s2twp \(i)")
            eq(OpenCC.transcript(.traditional).convert(i), o, "s2tw \(i)")
        }
        let s = OpenCC.generated(.simplified)
        eq(s.convert("會議討論了解決方案"), "会议讨论了解决方案", "tw2sp")
        eq(s.convert("說明了解約流程"), "说明了解约流程", "tw2sp")
        eq(s.convert("我們需要瞭解客戶"), "我们需要了解客户", "tw2sp")
        eq(s.convert("這一目瞭然"), "这一目了然", "tw2sp")
        eq(s.convert("一目瞭然"), "一目了然", "tw2sp TSForce")
        var n = cases.count * 2 + 5
        // Shared bench: converter, input, expected.
        let dir = CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "golden"
        let data = try! Data(contentsOf: URL(fileURLWithPath: dir + "/opencc_bench.json"))
        let rows = (try! JSONSerialization.jsonObject(with: data) as! [String: Any])["cases"] as! [[String]]
        let conv: [String: OpenCC] = ["generated-traditional": .generated(.traditional), "transcript-traditional": .transcript(.traditional),
                                      "generated-simplified": .generated(.simplified), "transcript-simplified": .transcript(.simplified)]
        for r in rows { eq(conv[r[0]]!.convert(r[1]), r[2], "bench \(r[0]) \(r[1])") }
        n += rows.count
        // Item 243: 網絡 / 髮卡 slips (same cases as Android OpenCcMainlandSlipTest).
        let slipsGen = [
            ("電信公司網絡施工預計二月二十五號開始", "電信公司網路施工預計二月二十五號開始"),
            ("三月七號當天下午網絡將中斷，需提前存檔", "三月七號當天下午網路將中斷，需提前存檔"),
            ("網路與設施準備", "網路與設施準備"), ("會議播放視頻並更新軟件", "會議播放影片並更新軟體"), ("移動網絡覆蓋", "行動網路覆蓋"),
            ("說明了網絡架構", "說明了網路架構"), ("討論了解決方案", "討論了解決方案"),
            ("门禁卡三月四号发卡", "門禁卡三月四號發卡"), ("她买了一个发卡", "她買了一個髮卡"),
        ]
        for (i, o) in slipsGen { eq(OpenCC.generated(.traditional).convert(i), o, "slip s2twp \(i)") }
        let slipsTr = [
            ("大楼管理处说三月四号可以发卡", "大樓管理處說三月四號可以發卡"), ("银行发卡", "銀行發卡"),
            ("统一发卡，再到柜台领取", "統一發卡，再到櫃檯領取"), ("她买了一个发卡", "她買了一個髮卡"),
            ("下来是网络新办公室的网络什么时候会好", "下來是網絡新辦公室的網絡什麼時候會好"), ("網絡施工", "網絡施工"),
        ]
        for (i, o) in slipsTr { eq(OpenCC.transcript(.traditional).convert(i), o, "slip s2tw \(i)") }
        n += slipsGen.count + slipsTr.count
        // A stray Hangul letter made OpenCC skip a zh title (奖 left); ZhTidy runs first (item 243).
        let w = "尾牙活動規劃聚焦於流程優優與預算控制；場地佈置與抽奖系統優화是主要方向"
        eq(OpenCC.generated(.traditional).convert(w), w, "hangul guard")
        eq(OpenCC.generated(.traditional).convert(ZhTidy.title(w, minutes: "## 抽獎流程優化與攝影師需求")), "尾牙活動規劃聚焦於流程優與預算控制；場地佈置與抽獎系統優是主要方向", "tidied title converted")
        n += 2
        // Target-script text passes through untouched.
        let trad = "我們討論了解決方案，他說明了原因。我們不應該干涉他們；皇后出席了典禮！距離只有五公里 文件 權限 數據 項目"
        eq(OpenCC.generated(.traditional).convert(trad), trad, "trad passthrough"); eq(OpenCC.transcript(.traditional).convert(trad), trad, "trad passthrough tr")
        let simp = "我们讨论了解决方案，乾坤未定。这个文件的权限"
        eq(s.convert(simp), simp, "simp passthrough"); eq(OpenCC.transcript(.simplified).convert(simp), simp, "simp passthrough tr")
        n += 4
        // Ask zh-Hans t2s polish: eliminates Traditional bleed while leaving [[k]] and [[id@sec]] citation tags untouched.
        let uuidTag = "[[0C9E7A1B-2D3F-4A5B-8C6D-7E8F9A0B1C2D@95]]"
        let rawBleed = "會議決定在週五前提交預算報告 [[1]]，由資訊部確認進度 [[2]]。"
        eq(OpenCC.polishAskAnswer(rawBleed, answerKey: "zh-Hans"), "会议决定在周五前提交预算报告 [[1]]，由信息部确认进度 [[2]]。", "ask zh-Hans polish preserves [[k]]")
        let expandedBleed = "預算維持不變 \(uuidTag)，詳細說明請見紀錄。"
        eq(OpenCC.polishAskAnswer(expandedBleed, answerKey: "zh-Hans"), "预算维持不变 \(uuidTag)，详细说明请见纪录。", "ask zh-Hans polish preserves [[id@sec]]")
        eq(OpenCC.polishAskAnswer(rawBleed, answerKey: "zh-Hant"), rawBleed, "ask zh-Hant untouched")
        eq(OpenCC.polishAskAnswer("Budget stays unchanged [[1]].", answerKey: "en"), "Budget stays unchanged [[1]].", "ask en untouched")
        n += 4
        print(fails == 0 ? "opencc: \(n) checks PASS" : "opencc: \(fails) FAIL"); exit(fails == 0 ? 0 : 1)
    }
}
