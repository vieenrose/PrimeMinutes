import Foundation

/// "Find and replace" inside one meeting: where a text occurs, and what a line becomes once the chosen occurrences
/// are replaced. Pure text (no state, no UI); the same rules as Android's core/text/FindReplace.kt.
///
/// Never matched: a time tag ("[12:34]", also lists and ranges: the links of the summary) and a speaker mark of the
/// generated texts ("S2", shown as the speaker's name; see SpeakerRefs).
enum FindReplace {
    enum Field: Int, CaseIterable { case transcript, title, summary, actions }
    /// One searched text: a transcript line (`line` = its index), or a whole title / summary / list (0).
    struct Key: Hashable { let field: Field; let line: Int }
    struct Source: Equatable { let key: Key; let text: String }
    /// An occurrence: UTF-16 offsets `start` until `end` of its source's text.
    struct Match: Hashable { let key: Key; let start: Int, end: Int }
    /// The occurrences, and how many only count when words may be split (inside a longer Latin word).
    struct Found: Equatable { var matches: [Match] = []; var insideWords = 0 }

    /// Every occurrence of `query` (letter case ignored), left to right, never overlapping. Without `insideWords` a
    /// query that starts or ends with a Latin letter or digit only matches where the word does too: "Ali" is not
    /// found in "Alipay".
    static func find(_ sources: [Source], _ query: String, insideWords: Bool = false) -> Found {
        let q = Array(query.trimmingCharacters(in: .whitespacesAndNewlines).utf16)
        guard let a = q.first, let z = q.last else { return Found() }
        let all = scan(sources, q, insideWords: true)
        let whole = isWord(a) || isWord(z) ? scan(sources, q, insideWords: false) : all
        return Found(matches: insideWords ? all : whole, insideWords: all.count - whole.count)
    }

    /// `find` on what the screen shows: the query as typed, else as the screen's Chinese script writes it
    /// (`toScreen`): "语音" typed over a Traditional transcript finds "語音".
    static func findShown(_ sources: [Source], _ query: String, insideWords: Bool, toScreen: (String) -> String) -> Found {
        let typed = find(sources, query, insideWords: insideWords)
        if !typed.matches.isEmpty || typed.insideWords > 0 || blank(query) { return typed }
        let shown = toScreen(query)
        return shown == query ? typed : find(sources, shown, insideWords: insideWords)
    }

    /// A match with the words around it on its own line, for one preview row. The Markdown marks of a summary
    /// (heading, bullet, bold) are left out; a long run before the match is cut.
    static func context(_ text: String, _ m: Match, before keep: Int = 24) -> (before: String, hit: String, after: String) {
        let t = Array(text.utf16), nl = UInt16(10)
        guard m.start <= m.end, m.end <= t.count else { return ("", "", "") }
        let from = t[..<m.start].lastIndex(of: nl).map { $0 + 1 } ?? 0
        let to = t[m.end...].firstIndex(of: nl) ?? t.count
        let plain = m.key.field == .summary || m.key.field == .actions
        func clean(_ s: String) -> String { plain ? s.replacingOccurrences(of: "**", with: "") : s }
        var b = clean(str(t[from..<m.start]))
        if plain, let r = b.range(of: #"^\s*(?:#{1,6}\s+|[-*•]\s+)"#, options: .regularExpression) { b.removeSubrange(r) }
        if b.count > keep { b = "…" + b.suffix(keep) }
        return (b, str(t[m.start..<m.end]), clean(str(t[m.end..<to])))
    }

    /// `text` with each of `matches` (all in this text, in order, not overlapping) replaced by `replacement`, as typed.
    static func replace(_ text: String, _ matches: [Match], _ replacement: String) -> String {
        splice(Array(text.utf16), matches.map { ($0.start, $0.end) }, Array(replacement.utf16))
    }

    static func blank(_ t: String) -> Bool { t.allSatisfy(\.isWhitespace) }

    // MARK: the stored text behind a converted screen

    /// The screens show a meeting converted to the app's Chinese script while its stored text keeps its own
    /// (ScreenScript). The matches are in the `shown` text; this gives the new stored text: the same places of
    /// `stored` replaced, everything around them untouched, the replacement written in the script of the file.
    /// - Parameters:
    ///   - show: stored → shown text (the screen's converter of this field)
    ///   - toStored: the replacement in the other script, when the text is stored in that one (nil: as typed)
    static func replaceStored(_ stored: String, shown: String, _ matches: [Match], _ replacement: String,
                              show: (String) -> String, toStored: ((String) -> String)?) -> String {
        guard !matches.isEmpty else { return stored }
        var forms = [replacement]
        if let f = toStored.map({ $0(replacement) }), f != replacement { forms.insert(f, at: 0) }
        let wanted = replace(shown, matches, replacement)
        let wants = [wanted, show(wanted)]
        func good(_ r: String) -> Bool { wants.contains(show(r)) }
        if stored == shown {
            for f in forms { let r = replace(stored, matches, f); if good(r) { return r } }
            return wanted
        }
        let a = Array(shown.utf16), b = Array(stored.utf16), sa = spans(a), sb = spans(b)
        guard sa.count == sb.count else { return wanted }
        // Same place in the stored text: the same offset of the same span when both are as long, else the split point
        // that converts to the same two halves (a word conversion changed the length: 軟體 / 软件 keeps it, 網絡卡 / 网卡 does not).
        for exact in [false, true] {
            var ranges: [(Int, Int)] = []
            for m in matches {
                guard let i = place(m.start, a, b, sa, sb, exact, show), let j = place(m.end, a, b, sa, sb, exact, show), i <= j else { ranges = []; break }
                ranges.append((i, j))
            }
            if ranges.count == matches.count {
                for f in forms { let r = splice(b, ranges, Array(f.utf16)); if good(r) { return r } }
            }
        }
        // A match that cuts a converted word in two: its span (up to the next punctuation) is stored as shown.
        return bySpans(a, b, sa, sb, matches, replacement)
    }

    /// The new stored texts of a whole "find and replace": `matches` were found in `shown`, the converted `stored`
    /// (same keys, same order). A text the replacement would leave blank keeps what it has (the line editor refuses that
    /// too). Only changed texts are returned; `count` is the number of matches replaced.
    /// - Parameters:
    ///   - show: the screen's converter of a field
    ///   - toOther: the Chinese script that is not on screen; a meeting stored in it gets its replacement in it
    static func apply(stored: [Source], shown: [Source], _ matches: [Match], _ replacement: String,
                      show: (Field, String) -> String, toOther: @escaping (String) -> String) -> (texts: [Key: String], count: Int) {
        guard stored.map(\.key) == shown.map(\.key) else { return ([:], 0) }
        let by = Dictionary(grouping: matches, by: \.key)
        /// A text without a telling character ("我用佩付款") follows the rest of the meeting.
        lazy var meetingOther: Bool = {
            var other = 0, same = 0
            for i in stride(from: 0, to: stored.count, by: max(1, stored.count / 200)) {
                if stored[i].text != shown[i].text { other += 1 } else if toOther(stored[i].text) != stored[i].text { same += 1 }
            }
            return other > same
        }()
        var out: [Key: String] = [:], n = 0
        for (s, v) in zip(stored, shown) {
            guard let ms = by[s.key]?.sorted(by: { $0.start < $1.start }), !blank(replace(v.text, ms, replacement)) else { continue }
            let other = s.text != v.text || (toOther(s.text) == s.text && meetingOther)
            let r = replaceStored(s.text, shown: v.text, ms, replacement, show: { show(s.key.field, $0) }, toStored: other ? toOther : nil)
            n += ms.count
            if r != s.text { out[s.key] = r }
        }
        return (out, n)
    }

    private static func place(_ at: Int, _ a: [UInt16], _ b: [UInt16], _ sa: [Range<Int>], _ sb: [Range<Int>], _ exact: Bool, _ show: (String) -> String) -> Int? {
        guard let k = sa.firstIndex(where: { $0.lowerBound <= at && at <= $0.upperBound }) else { return nil }
        let x = sa[k], y = sb[k], o = at - x.lowerBound
        if o == 0 { return y.lowerBound }
        if o == x.count { return y.upperBound }
        if a[x] == b[y] || (!exact && x.count == y.count) { return y.lowerBound + o }
        let head = str(a[x.lowerBound..<at]), tail = str(a[at..<x.upperBound])
        // Nearest offsets first: the two texts rarely differ by more than a few characters.
        for j in (1..<max(2, y.count)).sorted(by: { abs($0 - o) < abs($1 - o) }) where j < y.count {
            let p = y.lowerBound + j
            if (0xDC00...0xDFFF).contains(b[p]) { continue }
            if show(str(b[y.lowerBound..<p])) == head, show(str(b[p..<y.upperBound])) == tail { return p }
        }
        return nil
    }

    private static func bySpans(_ a: [UInt16], _ b: [UInt16], _ sa: [Range<Int>], _ sb: [Range<Int>], _ ms: [Match], _ replacement: String) -> String {
        var ranges: [(Int, Int)] = [], texts: [[UInt16]] = [], i = 0
        while i < ms.count {
            guard let k0 = sa.firstIndex(where: { ms[i].start <= $0.upperBound }) else { break }
            var j = i, k1 = k0
            while true {   // every match that starts before the end of the spans taken so far
                k1 = max(k1, sa.firstIndex { ms[j].end <= $0.upperBound } ?? sa.count - 1)
                guard j + 1 < ms.count, ms[j + 1].start <= sa[k1].upperBound else { break }
                j += 1
            }
            let from = sa[k0].lowerBound
            texts.append(Array(splice(Array(a[from..<sa[k1].upperBound]), ms[i...j].map { ($0.start - from, $0.end - from) }, Array(replacement.utf16)).utf16))
            ranges.append((sb[k0].lowerBound, sb[k1].upperBound)); i = j + 1
        }
        var out: [UInt16] = [], at = 0
        for (r, t) in zip(ranges, texts) { out += b[at..<r.0]; out += t; at = r.1 }
        return str((out + b[at...])[...])
    }

    /// The runs between OpenCC's span boundaries (whitespace and punctuation): conversion never crosses one, so the
    /// stored and the shown text have the same number of them. Empty runs count.
    private static func spans(_ t: [UInt16]) -> [Range<Int>] {
        var out: [Range<Int>] = [], from = 0
        for (i, c) in t.enumerated() where OpenCC.isBoundary(c) { out.append(from..<i); from = i + 1 }
        out.append(from..<t.count); return out
    }

    // MARK: scanning

    private static func scan(_ sources: [Source], _ q: [UInt16], insideWords: Bool) -> [Match] {
        var out: [Match] = []; let q = q.map(fold), n = q.count
        for src in sources {
            let t = Array(src.text.utf16); guard t.count >= n else { continue }
            let f = t.map(fold); var kept: [Range<Int>]?; var i = 0
            while i + n <= f.count {
                if f[i] != q[0] || !(n == 1 || f[(i + 1)..<(i + n)].elementsEqual(q[1...])) { i += 1; continue }
                let end = i + n
                if kept == nil { kept = protected(src, t) }
                let ok = !kept!.contains { $0.lowerBound < end && i < $0.upperBound } && !(end < t.count && isMark(t[end]))
                    && !splitsPair(t, i) && !splitsPair(t, end) && (insideWords || (!splitsWord(t, i) && !splitsWord(t, end)))
                if ok { out.append(Match(key: src.key, start: i, end: end)) }
                i = ok ? end : i + 1
            }
        }
        return out
    }

    private static let timeTag = try! NSRegularExpression(pattern: #"[\[［](?=[^\]］]*[:：])[0-9:：\s,，、;；\-–~～]+[\]］]"#)
    private static let speakerRef = try! NSRegularExpression(pattern: #"(?<![A-Za-z0-9_])S[0-9]{1,2}(?![A-Za-z0-9_])"#)
    private static func protected(_ s: Source, _ t: [UInt16]) -> [Range<Int>] {
        func all(_ re: NSRegularExpression) -> [Range<Int>] {
            re.matches(in: s.text, range: NSRange(location: 0, length: t.count)).map { $0.range.location..<($0.range.location + $0.range.length) }
        }
        return (t.contains { $0 == 0x5B || $0 == 0xFF3B } ? all(timeTag) : []) + (s.key.field == .transcript ? [] : all(speakerRef))
    }

    private static func splice(_ t: [UInt16], _ ranges: [(Int, Int)], _ r: [UInt16]) -> String {
        var out: [UInt16] = [], at = 0
        for (i, j) in ranges { out += t[at..<i]; out += r; at = j }
        out += t[at...]; return str(out[...])
    }
    private static func str(_ t: ArraySlice<UInt16>) -> String { String(decoding: t, as: UTF16.self) }
    /// Lower case, one UTF-16 unit for one (Chinese has none).
    private static func fold(_ c: UInt16) -> UInt16 {
        if c < 0x80 { return c >= 0x41 && c <= 0x5A ? c + 32 : c }
        if c >= 0x2E80 && c < 0xFF21 { return c }
        guard let s = Unicode.Scalar(c) else { return c }
        let l = s.properties.lowercaseMapping.utf16; return l.count == 1 ? l.first! : c
    }
    /// Position `i` is inside a run of Latin letters and digits.
    private static func splitsWord(_ t: [UInt16], _ i: Int) -> Bool { i > 0 && i < t.count && isWord(t[i - 1]) && isWord(t[i]) }
    private static func splitsPair(_ t: [UInt16], _ i: Int) -> Bool { i > 0 && i < t.count && (0xD800...0xDBFF).contains(t[i - 1]) && (0xDC00...0xDFFF).contains(t[i]) }
    private static func isMark(_ c: UInt16) -> Bool { (0x0300...0x036F).contains(c) }
    private static func isWord(_ c: UInt16) -> Bool {
        switch c {
        case 0x30...0x39, 0x41...0x5A, 0x61...0x7A, 0x0300...0x036F, 0x1E00...0x1EFF, 0xFF10...0xFF19, 0xFF21...0xFF3A, 0xFF41...0xFF5A: return true
        case 0x00C0...0x024F: return c != 0xD7 && c != 0xF7
        default: return false
        }
    }
}
