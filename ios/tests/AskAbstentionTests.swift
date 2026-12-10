import Foundation

/// F6, the part of Ask that is deterministic on a host: what the app hands the model so that it abstains instead of
/// inventing, in zh-Hant / zh-Hans / EN, and the retrieval edge cases that lead to "no excerpts".
/// Whether the model then actually says "the meetings do not mention it" is the model's output: that is only measured
/// on a phone (ReaderGate / the Ask suite on a device; Android: ask_suite zh/en), never in the Simulator or here.
///   host (this file, AskSelectTests, CiteWindowTests): prompts, card contract, selection, language routing, citation windows
///   Simulator / device only: the LLM's answers (abstention wording, recall, citation validity), speed
/// Android counterpart: Prime8ScaffoldTest (abstentions list), AskLanguageTest, AskEngine abstain eval.
@main struct AskAbstentionTests {
    static var fails = 0, n = 0
    static func check(_ c: Bool, _ what: String) { n += 1; if !c { fails += 1; print("FAIL \(what)") } }

    static var dir: String {
        ProcessInfo.processInfo.environment["VOX_MODEL_CARDS"]
            ?? URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("App/Resources/model_cards").path
    }
    /// The 「…」 or "…" phrase a prompt tells the model to say when the excerpts hold no answer.
    static func quoted(_ s: String) -> String? {
        if let a = s.range(of: "「"), let b = s.range(of: "」", range: a.upperBound..<s.endIndex) { return String(s[a.upperBound..<b.lowerBound]) }
        if let a = s.range(of: "\""), let b = s.range(of: "\"", range: a.upperBound..<s.endIndex) { return String(s[a.upperBound..<b.lowerBound]) }
        return nil
    }

    static func main() {
        let names = ((try? FileManager.default.contentsOfDirectory(atPath: dir)) ?? []).filter { $0.hasSuffix(".json") }.map { String($0.dropLast(5)) }.sorted()
        check(names.count >= 4, "model cards found in \(dir): \(names)")
        for name in names {
            let card = try! ModelCard.parse(Data(contentsOf: URL(fileURLWithPath: dir).appendingPathComponent(name + ".json")))
            let a = card.ask
            // Every language the app answers in has a grounding prompt that forbids outside facts, asks for citations and tells the model what to say.
            for k in ["zh-Hant", "zh-Hans", "en"] {
                guard let sys = a.system[k] else { check(false, "\(name): system prompt for \(k)"); continue }
                let zh = k != "en"
                check(zh ? sys.contains("只能根") || sys.contains("不得加入") : sys.contains("Answer only from") && sys.contains("never add facts"), "\(name) \(k): answers only from the excerpts")
                check(sys.contains("[[2]]") || sys.contains(a.tag(2)), "\(name) \(k): asks for the cite tags")
                check(zh ? (sys.contains("沒有提到") || sys.contains("没有提到")) : sys.localizedCaseInsensitiveContains("do not mention"), "\(name) \(k): says what to answer when the excerpts do not hold it")
                if k == "zh-Hant" { check(sys.contains("繁體中文"), "\(name): zh-Hant prompt asks for Traditional") }
                if k == "zh-Hans" { check(sys.contains("简体中文"), "\(name): zh-Hans prompt asks for Simplified") }
                if k == "en" { check(sys.contains("English"), "\(name): en prompt asks for English") }
            }
            // The one-line directive for a question in another language than the conversation's repeats the same abstention words.
            for k in ["zh-Hant", "zh-Hans", "en"] where a.answerIn[k] != nil {
                let d = a.answerIn[k]!, sys = a.system[k] ?? ""
                if k == "en" { check(d.contains("The meetings do not mention it."), "\(name) en directive abstention words") }
                else { check(quoted(d) != nil && quoted(d) == quoted(sys), "\(name) \(k): directive and system prompt name the same abstention phrase (\(quoted(d) ?? "-") / \(quoted(sys) ?? "-"))") }
            }
            check(a.answerIn.isEmpty || Set(a.answerIn.keys) == ["zh-Hant", "zh-Hans", "en"], "\(name): answer_in covers all three languages or none: \(a.answerIn.keys.sorted())")
            // No retrieval → no invented excerpts: the prompt says so in a fixed, non-empty line.
            check(!a.noExcerpts.isEmpty && a.noExcerpts.count < 40, "\(name): noExcerpts line")
            check(a.answerTokens > 0 && a.answerTokens <= ModelCard.askContextCap, "\(name): answer budget inside the Ask context")
            // abstentions (the words an answer uses to decline, for evals): a card either declares them or none; `abstains` follows it.
            if name == "prime8-d4e" {
                check(a.abstentions == ["未提及", "資訊不足", "無法確認", "矛盾"], "\(name): abstentions as Android Prime8ScaffoldTest pins them")
                check(a.abstains("這個問題在會議中未提及。") && a.abstains("資訊不足，無法回答") && !a.abstains("預算維持不變 [[1]]。"), "\(name): abstains() on zh-Hant answers")
            } else {
                check(a.abstentions.isEmpty && !a.abstains("會議記錄中沒有提到") , "\(name): no abstentions declared")
            }
        }

        // ---- selection edge cases that end in "no excerpts" or in a thin answer set -------------------------------------
        let r = AskSelect.Retrieval()
        let tok: (String) -> Int = { max(1, $0.count / 2) }
        check(AskSelect.select([], r, tokens: tok, src: nil).isEmpty, "nothing retrieved: nothing selected")
        let big = AskSelect.Item(meeting: "A", sec: 0, at: 0, text: String(repeating: "預算", count: 1500), score: 1)
        let fits = AskSelect.Item(meeting: "B", sec: 9, at: 9, text: "預算維持不變", score: 0.5)
        var small = r; small.budgetTokens = 100
        check(AskSelect.select([big], small, tokens: tok, src: nil).isEmpty, "an excerpt over the budget is dropped, not squeezed in")
        let kept = AskSelect.select([big, fits], small, tokens: tok, src: nil)
        check(kept.count == 1 && kept[0].meeting == "B" && kept[0].text == fits.text, "over-budget first, small second: only the small one is kept (\(kept.map(\.meeting)))")
        small.budgetTokens = 0
        check(AskSelect.select([fits], small, tokens: tok, src: nil).isEmpty, "a zero budget keeps nothing")
        var one = r; one.maxExcerpts = 1
        let two = [AskSelect.Item(meeting: "A", sec: 5, at: 5, text: "預算維持不變", score: 0.9), AskSelect.Item(meeting: "B", sec: 9, at: 9, text: "Launch is in March", score: 0.8)]
        check(AskSelect.select(two, one, tokens: tok, src: nil).map(\.meeting) == ["A"], "maxExcerpts caps the prompt")
        // the answer language follows the question, so the right abstention words are asked for (zh question on an EN UI and back)
        check(AskLanguage.answerKey("尾牙的頭獎是什麼？", ui: "en") == "zh-Hant" && AskLanguage.answerKey("Who owns the budget?", ui: "zh-Hant") == "en", "abstention language follows the question")
        check(AskLanguage.answerKey("预算由谁负责？", ui: "zh-Hans") == "zh-Hans", "simplified question on a simplified UI")
        print(fails == 0 ? "ask-abstention: \(n) checks PASS (\(names.count) cards)" : "ask-abstention: \(fails)/\(n) FAIL"); exit(fails == 0 ? 0 : 1)
    }
}
