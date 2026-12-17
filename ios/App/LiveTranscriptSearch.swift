import Foundation
import Combine

/// Find in the live transcript (capture screen, #54): the pure part, tested on the Mac host. Text only, no model, so it
/// runs on every supported phone. Twin of Android `LiveTranscriptSearch` / `CaptureSearchState`.
///
/// Matching ignores case and the Han script: the lines and the query both go through the script fold (`PeopleStore.fold`,
/// 繁 → 简) and lower case, one Unicode scalar at a time, so a 繁體 query finds 简体 words and the other way round. Per
/// scalar, not per phrase: the folded query is then found in a folded line whatever surrounds it, and every folded UTF-16
/// unit knows the displayed scalar it came from. The fold can change lengths (the T→S table writes 嗰 as the supplementary
/// 𠮶 and 𡻕 as 岁), and highlights are drawn on the displayed text: a hit is a range of the displayed line's UTF-16 units.
///
/// Lines arrive in replace-all snapshots. A line's fold is kept until its text changes, so a snapshot costs the provisional
/// tail and the new lines, never the whole transcript. The current match keeps its identity across snapshots: new matches
/// change the count, not the match on screen.
final class LiveTranscriptSearch {
    private let fold: ScalarFold
    private var lines: [Line] = []
    private final class Line {
        let text: String, units: [UInt16], folded: FoldedLine
        var query: [UInt16]?
        var hits: [LiveHit] = []
        init(_ t: String, _ f: FoldedLine) { text = t; units = f.units; folded = f }
    }

    /// The query as matched: trimmed (a keyboard suggestion adds a trailing space), then folded.
    private(set) var query: [UInt16] = []
    /// Lines folded so far: a line is folded again only when its text changed.
    private(set) var folds = 0

    private var anchor: Anchor?
    /// A new query: the next `result` picks the last match at or above this line.
    private var pickFrom: Int?
    private var last = LiveSearchResult.none

    init(script: @escaping (String) -> String) { fold = ScalarFold(script) }

    /// A new query. The current match becomes the last one at or above line `fromLine` (the bottom of the view: what was just
    /// said), else the first one below it. False when the query matches as before (only spaces around it changed): the
    /// current match stays.
    @discardableResult func setQuery(_ raw: String, fromLine: Int) -> Bool {
        let q = Array(fold.fold(raw.trimmingCharacters(in: .whitespacesAndNewlines)).utf16)
        if q == query { return false }
        query = q; anchor = nil; pickFrom = fromLine
        return true
    }

    /// The matches in `texts` (the displayed lines, in order), and which one is current: the same match as before the
    /// snapshot when it is still there, else the one nearest to where it was.
    func result(_ texts: [String]) -> LiveSearchResult {
        if query.isEmpty { last = .none; return last }
        let changed = sync(texts)
        let hits = (!changed && last.query == query) ? last.hits : lines.flatMap(\.hits)
        last = LiveSearchResult(hits: hits, current: resolve(hits), query: query)
        return last
    }

    /// The next match (wraps around); `result` reports it.
    func next() { step(1) }
    /// The previous match (wraps around); `result` reports it.
    func prev() { step(-1) }

    private func step(_ delta: Int) {
        let r = last
        if r.hits.isEmpty { return }
        pickFrom = nil
        let i = (((max(r.current, 0) + delta) % r.hits.count) + r.hits.count) % r.hits.count
        anchor = anchorOf(r.hits[i])
        last = LiveSearchResult(hits: r.hits, current: i, query: r.query)   // two taps before the screen catches up step twice
    }

    /// Fold the lines whose text changed and match the query in them. True when any line's matches changed.
    private func sync(_ texts: [String]) -> Bool {
        var changed = false
        for (i, t) in texts.enumerated() {
            if i < lines.count, lines[i].text == t {
                if lines[i].query != query { lines[i].hits = lines[i].folded.hits(line: i, query); lines[i].query = query; changed = true }
                continue
            }
            let nl = Line(t, fold.line(t)); folds += 1
            nl.hits = nl.folded.hits(line: i, query); nl.query = query
            if i < lines.count { lines[i] = nl } else { lines.append(nl) }
            changed = true
        }
        if lines.count > texts.count { lines.removeSubrange(texts.count...); changed = true }
        return changed
    }

    private func resolve(_ hits: [LiveHit]) -> Int {
        if hits.isEmpty { return -1 }   // keep the anchor (or the pending pick) for when matches come back
        let from = pickFrom ?? (anchor == nil ? Int.max : nil)
        if let from {
            pickFrom = nil
            let i = max(hits.lastIndex { $0.line <= from } ?? 0, 0)
            anchor = anchorOf(hits[i])
            return i
        }
        let a = anchor!
        // The same match: its line still reads the same up to the match's end.
        if a.hit.line < lines.count, lines[a.hit.line].units.starts(with: a.prefix),
           let i = Self.find(hits, a.hit) { return i }
        // The line was rewritten (a provisional line split or merged, the final re-attribution): the match nearest to where
        // the current one was, read as one text. It becomes the current one.
        let starts = lineStarts()
        var best = 0, bestD = Int.max
        for (i, h) in hits.enumerated() {
            let d = abs(starts[h.line] + h.start - a.offset)
            if d < bestD { best = i; bestD = d }
        }
        anchor = anchorOf(hits[best])
        return best
    }

    /// The index of the match starting where `h` does (hits are in (line, start) order).
    private static func find(_ hits: [LiveHit], _ h: LiveHit) -> Int? {
        var lo = 0, hi = hits.count
        while lo < hi {
            let mid = (lo + hi) / 2, m = hits[mid]
            if m.line < h.line || (m.line == h.line && m.start < h.start) { lo = mid + 1 } else { hi = mid }
        }
        return lo < hits.count && hits[lo].line == h.line && hits[lo].start == h.start ? lo : nil
    }

    /// Where each line starts in the transcript read as one text (one separator between lines).
    private func lineStarts() -> [Int] {
        var out = [Int](repeating: 0, count: lines.count + 1)
        for i in lines.indices { out[i + 1] = out[i] + lines[i].units.count + 1 }
        return out
    }

    private func anchorOf(_ h: LiveHit) -> Anchor {
        var offset = h.start
        for i in 0..<h.line { offset += lines[i].units.count + 1 }
        return Anchor(hit: h, prefix: Array(lines[h.line].units.prefix(h.end)), offset: offset)
    }

    /// The current match's identity: the match, its line up to the match's end, its offset in the transcript.
    private struct Anchor { let hit: LiveHit, prefix: [UInt16], offset: Int }
}

/// A match: UTF-16 units `[start, end)` of line `line`'s displayed text.
struct LiveHit: Equatable, Hashable {
    let line: Int, start: Int, end: Int

    /// The matched range in `text` (the line as displayed), clamped to it; nil when empty. Bounds come from whole scalars of
    /// the displayed line, so they never split a surrogate pair.
    func range(in text: String) -> Range<String.Index>? {
        let n = text.utf16.count
        let s = min(max(start, 0), n), e = min(max(end, s), n)
        guard e > s else { return nil }
        let lo = String.Index(utf16Offset: s, in: text), hi = String.Index(utf16Offset: e, in: text)
        return lo < hi ? lo..<hi : nil
    }
}

/// The matches of one query, in transcript order, and the current one (-1 = none).
struct LiveSearchResult: Equatable {
    let hits: [LiveHit], current: Int
    fileprivate var query: [UInt16] = []
    init(hits: [LiveHit], current: Int, query: [UInt16] = []) { self.hits = hits; self.current = current; self.query = query }
    var count: Int { hits.count }
    var currentHit: LiveHit? { hits.indices.contains(current) ? hits[current] : nil }

    /// The matches in line `line`.
    func hits(in line: Int) -> [LiveHit] {
        var lo = 0, hi = hits.count
        while lo < hi { let mid = (lo + hi) / 2; if hits[mid].line < line { lo = mid + 1 } else { hi = mid } }
        var end = lo
        while end < hits.count, hits[end].line == line { end += 1 }
        return end == lo ? [] : Array(hits[lo..<end])
    }

    static let none = LiveSearchResult(hits: [], current: -1)
}

/// A line folded for matching: queries are found in `folded` (UTF-16 units), and each folded unit maps back to the
/// displayed scalar it came from. Nil maps = one to one, the usual case; only a scalar whose fold has another width needs them.
final class FoldedLine {
    let text: String, units: [UInt16], folded: [UInt16]
    private let starts: [Int]?, ends: [Int]?
    init(text: String, units: [UInt16], folded: [UInt16], starts: [Int]?, ends: [Int]?) {
        self.text = text; self.units = units; self.folded = folded; self.starts = starts; self.ends = ends
    }
    /// Where the displayed scalar behind folded unit `k` starts.
    func sourceStart(_ k: Int) -> Int { starts?[k] ?? k }
    /// Where the displayed scalar behind folded unit `k - 1` ends (the end of a folded range `[.., k)`).
    func sourceEnd(_ k: Int) -> Int { ends?[k - 1] ?? k }

    /// Every match of the folded query `q` (non-overlapping, in order) as displayed ranges of line `line`.
    func hits(line: Int, _ q: [UInt16]) -> [LiveHit] {
        if q.isEmpty || q.count > folded.count { return [] }
        var out: [LiveHit] = [], from = 0
        while let k = Self.index(of: q, in: folded, from: from) {
            out.append(LiveHit(line: line, start: sourceStart(k), end: sourceEnd(k + q.count)))
            from = k + q.count
        }
        return out
    }

    static func index(of q: [UInt16], in h: [UInt16], from: Int) -> Int? {
        let n = h.count - q.count
        if n < from { return nil }
        let first = q[0]
        var i = from
        while i <= n {
            if h[i] == first {
                var j = 1
                while j < q.count, h[i + j] == q[j] { j += 1 }
                if j == q.count { return i }
            }
            i += 1
        }
        return nil
    }
}

/// Folds text one Unicode scalar at a time: the script fold, then lower case (per scalar). Memoized: a transcript uses a few
/// thousand distinct characters, so a line costs a table lookup per character, not a dictionary pass.
final class ScalarFold {
    private let script: (String) -> String
    private var memo: [UInt32: [UInt16]] = [:]
    /// Distinct scalars sent through the script fold.
    private(set) var computed = 0
    init(_ script: @escaping (String) -> String) { self.script = script }

    func fold(_ text: String) -> String {
        var out = [UInt16](); out.reserveCapacity(text.utf16.count)
        for s in text.unicodeScalars { out += folded(s) }
        return String(decoding: out, as: UTF16.self)
    }

    func line(_ text: String) -> FoldedLine {
        let units = Array(text.utf16)
        var out = [UInt16](); out.reserveCapacity(units.count)
        var starts: [Int]?, ends: [Int]?
        var at = 0   // displayed offset (UTF-16 units) of the scalar being folded
        for s in text.unicodeScalars {
            let w = s.value > 0xFFFF ? 2 : 1
            let f = folded(s), from = out.count
            out += f
            if starts == nil && f.count != w {
                // The first change of width: map explicitly from here (everything before was one to one).
                starts = Array(0..<from); ends = Array((0..<from).map { $0 + 1 })
            }
            if starts != nil { for _ in f { starts!.append(at); ends!.append(at + w) } }
            at += w
        }
        return FoldedLine(text: text, units: units, folded: out, starts: starts, ends: ends)
    }

    private func folded(_ s: Unicode.Scalar) -> [UInt16] {
        if let f = memo[s.value] { return f }
        let src = String(s)
        let scripted = script(src)
        let f = Array(lower(scripted.isEmpty ? src : scripted).utf16)
        computed += 1
        memo[s.value] = f
        return f
    }

    /// Lower case per scalar, one scalar each (Java `Character.toLowerCase`, as Android): the full mapping writes İ as i + a
    /// combining dot, which would break "istanbul" finding İstanbul; the first scalar of a longer mapping is the letter.
    private func lower(_ s: String) -> String {
        var o = String.UnicodeScalarView()
        for c in s.unicodeScalars { if let f = c.properties.lowercaseMapping.unicodeScalars.first { o.append(f) } else { o.append(c) } }
        return String(o)
    }
}

/// The capture screen's find bar (#54): glue between `LiveTranscriptSearch` and the live list. Its own state, apart from the
/// session screen's search: opening it never touches a saved meeting's find bar and the other way round.
@MainActor final class CaptureSearchState: ObservableObject {
    @Published private(set) var isOpen = false
    @Published private(set) var query = ""
    /// Bumped when the list must show the current match: a step or a new query, never a snapshot.
    @Published private(set) var jumps = 0
    /// Bumped when the current match changed outside a snapshot: the matches are read again.
    @Published private(set) var version = 0
    private(set) var engine: LiveTranscriptSearch?
    private var script: ((String) -> String)?
    private var followBefore = true
    private var fromLine = Int.max

    /// Opens the bar. `follow`: whether the list was following the newest words; `close` gives it back.
    func open(follow: Bool) {
        if isOpen { return }
        followBefore = follow; fromLine = Int.max; query = ""
        engine = LiveTranscriptSearch(script: script ?? { $0 })
        isOpen = true
    }

    /// Closes the bar; returns the follow state from before it opened.
    @discardableResult func close() -> Bool {
        isOpen = false; query = ""; engine = nil
        return followBefore
    }

    /// An external jump (a keyword-alert chip) paused following while the bar was open: closing the bar must not resume it.
    func keepPaused() { followBefore = false }

    /// The script fold is loaded (off the main thread, on the first open): match with it from now on.
    func useScript(_ f: @escaping (String) -> String) {
        if script != nil { return }
        script = f
        if !isOpen { return }
        let e = LiveTranscriptSearch(script: f)
        if !query.trimmingCharacters(in: .whitespaces).isEmpty { e.setQuery(query, fromLine: fromLine) }
        engine = e; version += 1
        // Typed before the fold was ready: the matches changed under the query, so show the new current one.
        if !query.trimmingCharacters(in: .whitespaces).isEmpty { jumps += 1 }
    }

    /// The query typed. `fromLine`: the last line in view; the current match is picked from there up.
    func type(_ q: String, fromLine: Int) {
        self.fromLine = fromLine; query = q
        if engine?.setQuery(q, fromLine: fromLine) == true { version += 1; jumps += 1 }
    }
    func next() { engine?.next(); version += 1; jumps += 1 }
    func prev() { engine?.prev(); version += 1; jumps += 1 }

    /// The matches in the displayed lines; read on each snapshot, only while the bar is open.
    func results(_ texts: [String]) -> LiveSearchResult { engine?.result(texts) ?? .none }
}
