// macOS host test: name and keyword alerts while recording (#53), twin of Android KeywordAlertMatcherTest +
// KeywordWatchTest: scripted live snapshots, no model, no UIKit.
import Foundation

struct TL: TimedLine { let start: Double, text: String }

final class RecordingSink: KeywordAlertSink {
    var wordList: [String], log: [String] = [], hits: [KeywordAlertMatcher.Hit] = [], throwOnAlert = false
    var folder: (String) -> String = { $0 }
    struct Gone: Error {}
    init(_ w: [String]) { wordList = w }
    func words() -> [String] { wordList }
    func fold(_ t: String) -> String { folder(t) }
    func begin(_ run: String) throws { log.append("begin \(run)") }
    func alert(_ run: String, _ hit: KeywordAlertMatcher.Hit) throws {
        if throwOnAlert { throw Gone() }
        log.append("alert \(run) \(hit.index)"); hits.append(hit)
    }
    func end(_ run: String) { log.append("end \(run)") }
    func failed(_ error: Error) { log.append("failed") }
}

@main struct KeywordAlertMatcherTests {
    static var fails = 0
    static func check(_ c: Bool, _ what: String) { if !c { fails += 1; print("FAIL \(what)") } }
    static func u(_ t: String, _ s: Double) -> TL { TL(start: s, text: t) }
    static func matcher(_ words: String..., fold: @escaping (String) -> String = { $0 }) -> KeywordAlertMatcher {
        let m = KeywordAlertMatcher(fold: fold); m.setKeywords(words); return m
    }
    static func words(_ h: [KeywordAlertMatcher.Hit]) -> [[String]] { h.map(\.keywords) }

    static let talk = [u("Good morning everyone", 0), u("Luigi, can you take the budget?", 3), u("Sure, I'll look at the budget numbers", 6), u("Thanks Luigi", 9)]

    static func main() {
        // provisional lines never alert; settling does
        do {
            let m = matcher("Luigi")
            check(m.scan(Array(talk.prefix(2)), stable: 1).isEmpty, "provisional line never alerts")
            let hits = m.scan(Array(talk.prefix(3)), stable: 2)
            check(words(hits) == [["Luigi"]] && hits[0].index == 1 && hits[0].startSec == 3 && hits[0].text == "Luigi, can you take the budget?", "a settled line alerts")
        }
        // replace-all snapshots alert each line once (scannedCount is the watermark)
        do {
            let m = matcher("budget")
            check(m.scan(Array(talk.prefix(3)), stable: 2).count == 1 && m.scannedCount == 2, "first snapshot alerts, watermark 2")
            for _ in 0..<5 { check(m.scan(Array(talk.prefix(3)), stable: 2).isEmpty, "a repeated stable prefix is not read again") }
            check(m.scan(talk, stable: 2).isEmpty, "a growing provisional tail is not read")
            check(m.scan(talk, stable: 3).isEmpty && m.scannedCount == 3, "line 2 is inside the repeat delay")
        }
        // the final snapshot never alerts
        do {
            let m = matcher("Luigi", "budget")
            check(m.scan(Array(talk.prefix(3)), stable: 2).count == 1, "Luigi + budget")
            m.end()
            let final = [u("Good morning everyone Luigi", 0), u("can you take the budget? Sure", 4), u("I'll look at the budget numbers", 7), u("Thanks Luigi", 60)]
            check(m.scan(final, stable: final.count).isEmpty && !m.active, "the final re-attribution is silent")
        }
        // a re-cut line inside the repeat delay (end not signalled)
        do {
            let m = matcher("Luigi")
            check(m.scan(Array(talk.prefix(3)), stable: 2).count == 1, "first alert")
            let recut = [u("Good morning everyone", 0), u("Luigi", 2.5), u("can you take the budget? Luigi", 3.5)]
            check(m.scan(recut, stable: 3).isEmpty, "a re-cut line within the repeat delay does not alert twice")
        }
        check(matcher("LUIGI").scan([u("thanks luigi", 0)], stable: 1).count == 1 && matcher("luigi").scan([u("THANKS LUIGI", 0)], stable: 1).count == 1, "case ignored")
        // whole words for Latin
        func hits(_ w: String, _ t: String) -> Int { matcher(w).scan([u(t, 0)], stable: 1).count }
        check(hits("art", "let's start") == 0 && hits("art", "the artist") == 0, "art is not in start / artist")
        check(hits("art", "the art of it") == 1 && hits("art", "Art.") == 1, "art as a word")
        check(hits("ai", "the chair") == 0 && hits("ai", "AI is here") == 1, "ai is not in chair")
        check(hits("Luigi", "Luigi's turn") == 1, "apostrophe ends a word")
        check(hits("3", "in 2023") == 0 && hits("Q3", "the Q3 numbers") == 1, "digits are word characters")
        check(hits("action item", "one more action   item here") == 1, "runs of spaces")
        check(hits("C++", "we write C++ code") == 1, "a word ending in a symbol")
        check(hits("art", "starting with art") == 1, "a later occurrence counts")
        // Chinese
        check(hits("Luigi", "我們請Luigi說明") == 1 && hits("API", "這個API要改") == 1, "Latin next to Chinese")
        check(hits("預算", "今年的預算是多少") == 1 && hits("預算", "今年的 預 算 是") == 1 && hits("預 算", "今年的預算") == 1, "Chinese matches anywhere, spaces ignored")
        check(hits("ＬＵＩＧＩ", "thanks luigi") == 1 && hits("Q3", "看一下Ｑ３的數字") == 1, "full-width forms fold")
        // both sides folded
        do {
            let t2s: [Character: Character] = ["預": "预", "會": "会", "議": "议", "網": "网"]
            let fold: (String) -> String = { String($0.map { t2s[$0] ?? $0 }) }
            check(matcher("預算", fold: fold).scan([u("今年的预算", 0)], stable: 1).count == 1, "traditional keyword finds simplified speech")
            check(matcher("会议", fold: fold).scan([u("這次會議", 0)], stable: 1).count == 1, "simplified keyword finds traditional speech")
            check(matcher("網", fold: fold).scan([u("上网", 0)], stable: 1).count == 1 && matcher("网", fold: fold).scan([u("上網", 0)], stable: 1).count == 1, "網 ↔ 网")
            let h = matcher("預算", fold: fold).scan([u("今年的预算", 0)], stable: 1)[0]
            check(h.keywords == ["預算"] && h.text == "今年的预算", "the hit names the word as typed and the line as shown")
        }
        // repeat delay: 30 s of meeting time per word
        do {
            let ls = [u("Luigi", 10), u("Luigi again", 25), u("and Luigi", 39.9), u("Luigi, you there?", 40), u("Luigi!", 50)]
            check(matcher("Luigi").scan(ls, stable: ls.count).map(\.index) == [0, 3], "the same word waits 30 s")
            let m = matcher("Luigi", "budget")
            check(words(m.scan([u("Luigi", 0), u("the budget", 5), u("Luigi and the budget", 10)], stable: 3)) == [["Luigi"], ["budget"]], "each word has its own repeat delay")
        }
        check(words(matcher("Luigi", "budget").scan([u("Luigi, the budget please", 0)], stable: 1)) == [["Luigi", "budget"]], "several words on a line: one alert")
        do {
            let m = KeywordAlertMatcher()
            check(!m.active && m.scan(talk, stable: talk.count).isEmpty, "an empty list is off")
            m.setKeywords(["", "   "]); check(!m.active && m.scan(talk, stable: talk.count).isEmpty, "blank words are off")
        }
        do {
            let m = KeywordAlertMatcher()
            check(m.scan(Array(talk.prefix(3)), stable: 2).isEmpty, "nothing watched: lines pass")
            m.setKeywords(["Luigi"])
            check(m.scan(talk, stable: 4).map(\.index) == [3], "a word added mid-recording watches only the lines to come")
        }
        check(words(matcher("Luigi", "luigi").scan([u("Luigi", 0)], stable: 1)) == [["Luigi"]], "name and keyword spelled alike alert once")
        do {
            let m = matcher("Luigi")
            check(m.scan(talk, stable: 2).count == 1 && m.scan(talk, stable: 1).isEmpty && m.scan(Array(talk.prefix(1)), stable: 9).isEmpty, "a shrinking stable count is ignored")
        }
        check(KeywordAlertMatcher.parse("預算、時程，Luigi, Q3;launch") == ["預算", "時程", "Luigi", "Q3", "launch"], "parse")
        check(KeywordAlertMatcher.parse(" a \n\n b ；a ") == ["a", "b"] && KeywordAlertMatcher.parse(" ,， ").isEmpty && KeywordAlertMatcher.parse("a\r\nb") == ["a", "b"], "parse edges")
        check(KeywordAlertMatcher.lineAt([TL](), 3) == -1 && KeywordAlertMatcher.lineAt(talk, 3) == 1 && KeywordAlertMatcher.lineAt(talk, 4.5) == 1
              && KeywordAlertMatcher.lineAt(talk, 99) == 3 && KeywordAlertMatcher.lineAt(talk, -1) == 0, "lineAt")

        // --- the watch between the recording loop and the app
        let lines = [u("hello everyone", 0), u("Luigi, the budget please", 2), u("the budget is late", 40), u("thanks Luigi", 80)]
        do {
            let sink = RecordingSink(["Luigi"]); let w = KeywordWatch(sink, run: "42")
            w.onSnapshot(Array(lines.prefix(2)), stable: 1, captureOver: false)
            w.onSnapshot(Array(lines.prefix(3)), stable: 2, captureOver: false)
            w.onSnapshot(Array(lines.prefix(3)), stable: 2, captureOver: false)
            w.close(); w.close()
            check(sink.log == ["begin 42", "alert 42 1", "end 42"], "alerts carry the recording, end closes it once: \(sink.log)")
        }
        do {
            let sink = RecordingSink(["Luigi", "budget"]); let w = KeywordWatch(sink, run: "1")
            w.onSnapshot(Array(lines.prefix(3)), stable: 2, captureOver: false)
            w.onSnapshot(lines, stable: 3, captureOver: true); w.onSnapshot(lines, stable: 4, captureOver: true)
            check(sink.hits.map(\.index) == [1], "nothing alerts once the capture is over")
        }
        do {
            let sink = RecordingSink([]); let w = KeywordWatch(sink, run: "1")
            w.onSnapshot(Array(lines.prefix(3)), stable: 2, captureOver: false)
            sink.wordList = ["budget"]; w.onSnapshot(lines, stable: 3, captureOver: false)
            sink.wordList = []; w.onSnapshot(lines, stable: 4, captureOver: false)
            check(sink.hits.map(\.index) == [2], "a settings edit applies from the next settled line")
        }
        do {
            let sink = RecordingSink(["Luigi"]); sink.throwOnAlert = true; let w = KeywordWatch(sink, run: "1")
            w.onSnapshot(Array(lines.prefix(3)), stable: 2, captureOver: false)
            sink.throwOnAlert = false
            w.onSnapshot(lines, stable: 4, captureOver: false); w.close()
            check(sink.hits.isEmpty && sink.log == ["begin 1", "failed", "end 1"], "an error stops the watch, not the recording: \(sink.log)")
        }
        // a final re-attribution snapshot after real settling never re-fires prior alerts (high-water across replace-all snapshots)
        do {
            let sink = RecordingSink(["budget"]); let w = KeywordWatch(sink, run: "9")
            w.onSnapshot(Array(lines.prefix(3)), stable: 2, captureOver: false)
            w.onSnapshot(lines, stable: 3, captureOver: false)
            let before = sink.hits.count
            w.onSnapshot([u("rewritten hello", 0), u("budget redone", 3)], stable: 2, captureOver: true)
            check(w.scannedCount == 3 && sink.hits.count == before, "the final snapshot re-fires nothing")
        }
        // a closed watch (JobRunner closes it before the engine's final pass) ignores any later snapshot, even one not marked over
        do {
            let sink = RecordingSink(["Luigi"]); let w = KeywordWatch(sink, run: "5")
            w.onSnapshot(Array(lines.prefix(2)), stable: 1, captureOver: false)
            w.close()
            w.onSnapshot(lines, stable: 4, captureOver: false)
            check(sink.hits.isEmpty && w.scannedCount == 1 && sink.log == ["begin 5", "end 5"], "after close nothing is read: \(sink.log)")
        }
        // a new recording starts clean: no high-water mark, no repeat delay, no ended state carried over from the last one
        do {
            let sink = RecordingSink(["Luigi"])
            let w1 = KeywordWatch(sink, run: "a")
            w1.onSnapshot(lines, stable: 4, captureOver: false)
            w1.onSnapshot(lines, stable: 4, captureOver: true); w1.close()
            let first = sink.hits.map(\.index)
            let w2 = KeywordWatch(sink, run: "b")
            check(w2.scannedCount == 0, "new recording: watermark 0")
            w2.onSnapshot(Array(lines.prefix(2)), stable: 2, captureOver: false)
            check(first == [1, 3] && sink.hits.map(\.index) == [1, 3, 1] && sink.log.last == "alert b 1", "new recording: line 1 alerts again at once (no cooldown leak): \(sink.log)")
            w2.close()
            check(sink.log == ["begin a", "alert a 1", "alert a 3", "end a", "begin b", "alert b 1", "end b"], "each recording begins and ends once: \(sink.log)")
        }
        print(fails == 0 ? "keyword-alerts: all passed" : "keyword-alerts: \(fails) failed"); exit(fails == 0 ? 0 : 1)
    }
}
