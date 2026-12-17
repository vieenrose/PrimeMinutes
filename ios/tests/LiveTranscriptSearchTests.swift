// macOS host test: find in the live transcript (#54), twin of Android LiveTranscriptSearchTest + CaptureSearchStateTest:
// matching, highlight ranges mapped back onto the displayed text, the fold cache, the current match across snapshots,
// and the capture find bar's follow / keep-paused state (isolated from the session screen's search).
import Foundation

enum AppLanguage { case test; static let current = AppLanguage.test; var script: ChineseScript { .traditional } }   // OpenCC.swift's TextConv default

@main struct LiveTranscriptSearchTests {
    static var fails = 0
    static func check(_ c: Bool, _ what: String) { if !c { fails += 1; print("FAIL \(what)") } }

    /// A stand-in for PeopleStore.fold: a few 繁→简 characters, and the real width changes of the T→S table.
    static let table: [String: String] = ["會": "会", "議": "议", "開": "开", "陣": "阵", "歲": "岁",
                                          "嗰": "𠮶",   // TSCharacters: one UTF-16 unit → a supplementary character (two)
                                          "𡻕": "岁",   // and the other way round
                                          "Æ": "AE"]    // a fold that expands one character into two
    static func fold(_ s: String) -> String { table[s] ?? s }

    static func search(_ lines: [String], _ q: String, from: Int = .max) -> (LiveTranscriptSearch, LiveSearchResult) {
        let s = LiveTranscriptSearch(script: fold); s.setQuery(q, fromLine: from); return (s, s.result(lines))
    }
    static func texts(_ r: LiveSearchResult, _ lines: [String]) -> [String] {
        r.hits.map { h in String(lines[h.line][h.range(in: lines[h.line])!]) }
    }
    static func H(_ l: Int, _ s: Int, _ e: Int) -> LiveHit { LiveHit(line: l, start: s, end: e) }

    /// Random lines and queries; every hit must be a whole-scalar UTF-16 range of the displayed line that converts to a String
    /// and an AttributedString range (what `AttributedString.marked` does) and whose fold holds the query; counts match a naive search.
    static func fuzzRanges(_ f: @escaping (String) -> String, label: String) {
        let alphabet = ["a", "B", "İ", "Æ", "會", "議", "嗰", "𡻕", "𠮶", "歲", "😀", "👨‍👩‍👧", "🇹🇼", "é", "e\u{301}", "\u{301}", " ", "１", "𝔸", "ß", "ﬃ", "預算", "预算", "Ω", "ꙮ"]
        var state: UInt64 = 0x5EED
        func rnd(_ n: Int) -> Int { state = state &* 6364136223846793005 &+ 1442695040888963407; return Int((state >> 33) % UInt64(n)) }
        let sf = ScalarFold(f)
        var checked = 0, bad = 0
        for _ in 0..<400 {
            let lines = (0..<(1 + rnd(4))).map { _ in (0..<rnd(14)).map { _ in alphabet[rnd(alphabet.count)] }.joined() }
            let src = lines[rnd(lines.count)].unicodeScalars.map { $0 }
            var q: String
            if !src.isEmpty && rnd(3) > 0 {
                let a = rnd(src.count), b = min(src.count, a + 1 + rnd(4))
                q = String(String.UnicodeScalarView(src[a..<b]))
            } else { q = alphabet[rnd(alphabet.count)] }
            if rnd(5) == 0 { q = " " + q + " " }
            let s = LiveTranscriptSearch(script: f); s.setQuery(q, fromLine: rnd(lines.count + 1))
            let r = s.result(lines)
            let fq = Array(sf.fold(q.trimmingCharacters(in: .whitespacesAndNewlines)).utf16)
            var naive = 0
            if !fq.isEmpty { for l in lines { let h = sf.line(l).folded; var i = 0; while i + fq.count <= h.count { if Array(h[i..<(i + fq.count)]) == fq { naive += 1; i += fq.count } else { i += 1 } } } }
            if r.count != naive { bad += 1; check(false, "\(label): \(r.count) hits, naive \(naive) for \(q.debugDescription) in \(lines)") }
            check(r.count == 0 ? r.current == -1 : r.hits.indices.contains(r.current), "\(label): current index in range")
            for h in r.hits {
                checked += 1
                let t = lines[h.line], u = Array(t.utf16)
                let aligned = h.start >= 0 && h.end <= u.count && h.start < h.end
                    && !UTF16.isTrailSurrogate(u[h.start]) && (h.end == u.count || !UTF16.isTrailSurrogate(u[h.end]))
                guard aligned, let rg = h.range(in: t) else { bad += 1; check(false, "\(label): hit \(h) splits \(t.debugDescription)"); continue }
                let slice = String(t[rg])
                let a = AttributedString(t)
                let lo = AttributedString.Index(rg.lowerBound, within: a), hi = AttributedString.Index(rg.upperBound, within: a)
                var marked = a
                if let lo, let hi, lo < hi { marked[lo..<hi].inlinePresentationIntent = .stronglyEmphasized }
                let foldedSlice = Array(sf.fold(slice).utf16)
                let holds = (0...max(0, foldedSlice.count - fq.count)).contains { i in i + fq.count <= foldedSlice.count && Array(foldedSlice[i..<(i + fq.count)]) == fq }
                if slice.utf16.count != h.end - h.start || !holds || String(marked.characters) != t { bad += 1; check(false, "\(label): hit \(h) of \(q.debugDescription) in \(t.debugDescription) reads \(slice.debugDescription)") }
            }
            for _ in 0..<3 { if rnd(2) == 0 { s.next() } else { s.prev() } }
            let again = s.result(lines.map { $0 + (rnd(2) == 0 ? "" : "😀") })   // the tail grows by a pair: offsets of earlier hits hold
            check(again.count == 0 ? again.current == -1 : again.hits.indices.contains(again.current), "\(label): current index after a snapshot")
        }
        check(bad == 0 && checked > 200, "\(label): \(checked) highlight ranges, all whole characters of the displayed line")
    }

    @MainActor static func main() {
        // --- matching
        var lines = ["今天的会议很长", "The Budget is 80k", "BUDGET again, budget"]
        check(search(lines, "會議").1.hits == [H(0, 3, 5)], "traditional query finds simplified words")
        var r = search(lines, "budget").1
        check(r.hits == [H(1, 4, 10), H(2, 0, 6), H(2, 14, 20)] && texts(r, lines) == ["Budget", "BUDGET", "budget"], "case ignored")
        lines = ["我們開會"]
        check(texts(search(lines, "开会").1, lines) == ["開會"], "simplified query finds traditional words")
        check(search(["aaaaa"], "aa").1.hits == [H(0, 0, 2), H(0, 2, 4)], "matches do not overlap")
        check(search(["a b"], "   ").1.count == 0, "blank query matches nothing")
        check(search(["the budget."], " budget ").1.hits == [H(0, 4, 10)], "spaces around the query ignored")
        do {
            let ls = ["budget", "budget", "budget"]
            let (s, _) = search(ls, "budget")
            s.prev(); check(s.result(ls).current == 1, "prev from the last")
            check(!s.setQuery("budget ", fromLine: .max) && s.result(ls).current == 1, "same query after trim keeps the current match")
            check(s.setQuery("budge", fromLine: .max), "a different query is new")
        }

        // --- highlight ranges map back to the displayed text
        lines = ["𡻕末嗰陣開會"]   // 𡻕 (2 units) folds to 岁 (1), 嗰 (1) to 𠮶 (2): folded and displayed offsets disagree after them
        check(search(lines, "開會").1.hits == [H(0, 5, 7)], "hit after width changes: \(search(lines, "開會").1.hits)")
        check(texts(search(lines, "开会").1, lines) == ["開會"], "simplified query after width changes")
        check(texts(search(lines, "歲末").1, lines) == ["𡻕末"], "match over a 2-unit source")
        check(texts(search(lines, "嗰阵").1, lines) == ["嗰陣"], "match over a 1-unit source folded to 2")
        check(texts(search(lines, "𠮶").1, lines) == ["嗰"], "supplementary query")
        lines = ["Æsir"]
        check(texts(search(lines, "e").1, lines) == ["Æ"], "a match inside an expansion covers the whole character")
        check(texts(search(lines, "esir").1, lines) == ["Æsir"] && texts(search(lines, "aes").1, lines) == ["Æs"], "expansion edges")
        lines = ["İstanbul, İSTANBUL"]
        check(texts(search(lines, "istanbul").1, lines) == ["İstanbul", "İSTANBUL"], "capitals never change width: \(texts(search(lines, "istanbul").1, lines))")
        do {
            let f = ScalarFold(fold).line("a嗰b")
            check(String(decoding: f.folded, as: UTF16.self) == "a𠮶b" && (0...3).map(f.sourceStart) == [0, 1, 1, 2] && (1...4).map(f.sourceEnd) == [1, 2, 2, 3], "folded line maps every unit back")
            let g = ScalarFold(fold).line("會議 OK")
            check(String(decoding: g.folded, as: UTF16.self) == "会议 ok" && g.sourceStart(3) == 3 && g.sourceEnd(5) == 5, "one to one: no map")
            let h = ScalarFold(fold).line("𡻕a嗰")   // the map starts at the very first scalar
            check((0...3).map(h.sourceStart) == [0, 2, 3, 3] && (1...4).map(h.sourceEnd) == [2, 3, 4, 4], "map from the first character: \((0...3).map(h.sourceStart)) \((1...4).map(h.sourceEnd))")
            let c = ScalarFold(fold); _ = c.fold("會會會議"); _ = c.line("議會 會議")
            check(c.computed == 3, "each scalar goes through the script fold once (\(c.computed))")
        }
        // highlight ranges convert to Swift string ranges, never splitting a pair
        do {
            let t = "𡻕末嗰陣開會", hit = H(0, 5, 7)
            check(hit.range(in: t).map { String(t[$0]) } == "開會" && H(0, 90, 99).range(in: t) == nil && H(0, 0, 2).range(in: t).map { String(t[$0]) } == "𡻕", "hit → string range")
        }

        // --- the fold cache: a snapshot refolds only what changed
        do {
            let s = LiveTranscriptSearch(script: fold)
            s.setQuery("budget", fromLine: .max)
            _ = s.result(["one budget", "two", "three bud"])
            check(s.folds == 3, "first snapshot folds each line")
            let again = s.result([String("one budget".reversed().reversed()), "two", "three budget", "four budget"])
            check(s.folds == 5 && again.hits.map(\.line) == [0, 2, 3], "settled lines are not folded again (\(s.folds))")
            s.setQuery("two", fromLine: .max)
            check(s.result(["one budget", "two", "three budget", "four budget"]).hits == [H(1, 0, 3)] && s.folds == 5, "a new query folds nothing")
            check(s.result(["one budget", "two"]).count == 1 && s.folds == 5, "a shorter snapshot drops the lines past its end")
            let e = LiveTranscriptSearch(script: fold)
            check(e.result(["one", "two"]).count == 0 && e.folds == 0, "nothing folded while the query is empty")
        }

        // --- the current match
        let meeting = ["intro", "the budget", "costs", "budget cut", "lunch", "budget, budget"]
        check(search(meeting, "budget").1.currentHit == H(5, 8, 14), "a new query starts from the latest line")
        check(search(meeting, "budget", from: 4).1.currentHit == H(3, 0, 6), "from the last line in view")
        check(search(meeting, "budget", from: 0).1.currentHit == H(1, 4, 10), "none above: the first below")
        do {
            let (s, r0) = search(meeting, "budget")
            check(r0.current == 3, "current index")
            s.next(); check(s.result(meeting).current == 0, "next wraps")
            s.prev(); check(s.result(meeting).current == 3, "prev wraps")
            s.prev(); check(s.result(meeting).current == 2, "prev")
            s.next(); s.next(); s.next(); check(s.result(meeting).current == 1, "next x3")
            let (n, nr) = search(meeting, "dessert")
            n.next(); n.prev(); check(nr.current == -1 && n.result(meeting).currentHit == nil, "steps do nothing without matches")
        }
        do {
            let (s, _) = search(meeting, "budget", from: 2)
            check(s.result(meeting).currentHit == H(1, 4, 10), "start")
            let r = s.result(meeting + ["budget again", "the budget is final"])
            check(r.count == 6 && r.current == 0 && r.currentHit == H(1, 4, 10), "new matches change the count, not the current match")
        }
        do {
            let (s, r0) = search(meeting, "budget", from: 4)
            check(r0.currentHit == H(3, 0, 6) && r0.current == 1, "start above")
            var revised = meeting; revised[2] = "budget costs"
            let r = s.result(revised)
            check(r.currentHit == H(3, 0, 6) && r.current == 2, "a match appearing above moves the counter, not the match")
        }
        do {
            let (s, r0) = search(["hello", "we discussed the budget and the plan"], "budget")
            check(r0.currentHit == H(1, 17, 23), "split: start")
            let r = s.result(["hello", "we discussed", "the budget and the plan", "budget later"])
            check(r.currentHit == H(2, 4, 10) && r.count == 2, "a split line keeps the match: \(String(describing: r.currentHit))")
        }
        do {
            let before = ["budget first", "we discussed", "the budget", "and the budget"]
            let (s, _) = search(before, "budget", from: 2)
            check(s.result(before).currentHit == H(2, 4, 10), "merge: start")
            check(s.result(["budget first", "we discussed the budget", "and the budget"]).currentHit == H(1, 17, 23), "merged lines keep the match")
        }
        do {
            let ls = ["budget one", "two", "the budget three", "four", "budget five"]
            let (s, _) = search(ls, "budget", from: 2)
            check(s.result(ls).currentHit == H(2, 4, 10), "vanish: start")
            var revised = ls; revised[2] = "the bud three"
            check(s.result(revised).currentHit == H(4, 0, 6), "the nearest match takes over")
            check(s.result(ls).currentHit == H(4, 0, 6), "and stays when the word comes back above")
        }
        do {
            let ls = ["x budget", "y budget"]
            let (s, _) = search(ls, "budget"); s.prev()
            check(s.result(ls).currentHit == H(0, 2, 8), "all vanish: start")
            check(s.result(["x", "y"]).current == -1 && s.result(ls).currentHit == H(0, 2, 8), "all vanish: back to the same one")
        }
        do {
            let (s, r0) = search(["intro", "costs"], "budget", from: 1)
            check(r0.current == -1 && s.result(["intro", "costs", "budget now", "budget again"]).currentHit == H(2, 0, 6), "no match yet: the first one that arrives")
        }
        do {
            let r = search(meeting, "budget").1
            check(r.hits(in: 5) == [H(5, 0, 6), H(5, 8, 14)] && r.hits(in: 1) == [H(1, 4, 10)] && r.hits(in: 0).isEmpty && r.hits(in: 42).isEmpty, "hits(in:)")
        }

        // --- the real script fold (OpenCC t2s, as PeopleStore.fold), when its dictionaries are at hand
        if let dir = ProcessInfo.processInfo.environment["VOX_OPENCC_DIR"], !dir.isEmpty {
            let cc = OpenCC.transcript(.simplified)
            let ls = ["我们开会讨论预算", "預算很緊"]
            let s = LiveTranscriptSearch(script: { cc.convert($0) }); s.setQuery("預算", fromLine: .max)
            let res = s.result(ls)
            check(res.hits == [H(0, 6, 8), H(1, 0, 2)], "real fold: 預算 finds 预算 and 預算: \(res.hits)")
            s.setQuery("预算", fromLine: .max)
            check(s.result(ls).hits == [H(0, 6, 8), H(1, 0, 2)], "real fold: 预算 finds both")
            s.setQuery("緊", fromLine: .max)
            check(s.result(ls).hits == [H(1, 3, 4)], "real fold: 緊 / 紧")
        }

        // --- the capture find bar's state (isolated, follow restored; Android CaptureSearchStateTest)
        do {
            let st = CaptureSearchState()
            check(!st.isOpen, "closed at first")
            st.open(follow: true); check(st.isOpen && st.query == "", "open")
            check(st.close() == true && !st.isOpen, "close returns the follow state from before: following")
            st.open(follow: false); check(st.close() == false, "close returns not-following when it was paused")
            st.open(follow: true); st.keepPaused(); check(st.close() == false, "an alert jump while open keeps following paused on close")
            st.open(follow: true); _ = st.close(); st.open(follow: false); check(st.close() == false, "each open takes a fresh follow state")
            // typing and stepping bump the jump counter, a snapshot never does
            st.open(follow: true)
            let j0 = st.jumps
            st.type("budget", fromLine: .max)
            check(st.jumps == j0 + 1, "a new query jumps")
            let ls = ["the budget", "budget again"]
            check(st.results(ls).count == 2 && st.jumps == j0 + 1, "a snapshot does not jump")
            st.type("budget ", fromLine: .max); check(st.jumps == j0 + 1, "a trailing space is the same query: no jump")
            st.next(); check(st.jumps == j0 + 2, "a step jumps")
            // the script fold arrives after the first words were typed
            st.useScript { $0.replacingOccurrences(of: "預", with: "预") }
            st.type("預算", fromLine: .max)
            check(st.results(["预算", "預算"]).count == 2, "the fold loaded: both spellings match")
            _ = st.close()
            check(st.results(ls).count == 0 && st.query == "", "closed: no matches, no query")
        }
        // --- highlight ranges never split a character's UTF-16 pair, whatever the fold does to lengths (seeded fuzz over
        // emoji, ZWJ sequences, flags, combining marks, supplementary Han, expansions); and with the real OpenCC fold
        fuzzRanges(fold, label: "stand-in fold")
        if let dir = ProcessInfo.processInfo.environment["VOX_OPENCC_DIR"], !dir.isEmpty {
            let cc = OpenCC.transcript(.simplified)
            fuzzRanges({ cc.convert($0) }, label: "OpenCC t2s")
        }
        print(fails == 0 ? "live-transcript-search: all passed" : "live-transcript-search: \(fails) failed"); exit(fails == 0 ? 0 : 1)
    }
}
