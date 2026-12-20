import Foundation

/// Item 243: the title was hard-cut at the card's 36 characters (`…皆在規劃中並規劃搬`); `TitleCard.fit` cuts at a clean
/// place. Vectors shared with Android (`app/src/test/resources/title_fit_vectors.json`, `TitleFitTest`).
@main struct TitleFitTests {
    static func main() {
        var fails = 0, n = 0
        func check(_ c: Bool, _ what: String) { n += 1; if !c { fails += 1; print("FAIL \(what)") } }
        let dir = CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "golden"
        let data = try! Data(contentsOf: URL(fileURLWithPath: dir + "/title_fit_vectors.json"))
        let cases = (try! JSONSerialization.jsonObject(with: data) as! [String: Any])["cases"] as! [[String: Any]]
        check(cases.count >= 15, "vector count")
        for v in cases {
            let got = ModelCard.TitleCard.fit(v["in"] as! String, v["max"] as! Int, v["min"] as! Int)
            check(got == v["out"] as! String, "\(v["name"]!): \(got) != \(v["out"]!)")
        }
        let rc2 = ModelCard.load("prime6-v2-rc2").title
        check(rc2.clean("搬遷決策確立搬家公司與新辦公室佈置；設施準備及流程安排皆在規劃中並規劃搬遷時程") == "搬遷決策確立搬家公司與新辦公室佈置", "rc2 item 242 title")
        let out = rc2.clean("第一季營收檢討，第二季預算調整，第三季人力規劃，第四季新辦公室搬遷時程與預算") ?? ""
        check(out.unicodeScalars.count <= rc2.maxChars && !"，、；與".contains(out.last ?? "，"), "rc2 title ends clean: \(out)")
        // ZhTidy (item 243): shared vectors with Android ZhTidyTest.
        let td = try! Data(contentsOf: URL(fileURLWithPath: dir + "/zh_tidy_vectors.json"))
        let tcases = (try! JSONSerialization.jsonObject(with: td) as! [String: Any])["cases"] as! [[String: Any]]
        check(tcases.count >= 15, "zh tidy vector count")
        for v in tcases {
            let i = v["in"] as! String
            let got = (v["fn"] as! String) == "title" ? ZhTidy.title(i, minutes: v["minutes"] as! String) : ZhTidy.prose(i)
            check(got == v["out"] as! String, "zh tidy \(v["name"]!): \(got) != \(v["out"]!)")
        }
        print(fails == 0 ? "title-fit: \(n) checks PASS" : "title-fit: \(fails) FAIL"); exit(fails == 0 ? 0 : 1)
    }
}
