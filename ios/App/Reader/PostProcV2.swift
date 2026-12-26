import Foundation

/// The post-processing of SamplerProfile v2.1 (`postproc: "v2nocap"`, Prime6 v2 Option C RC2): `merge6.py` per part, then
/// `postproc_v2.py` `merge_meeting` without its character ceiling: a single part of up to 2400 body characters is kept verbatim
/// with its lists flattened into prose, several parts are joined with their 決定 / 待辦 lists merged. Line for line twin of
/// Android `PostProcV2.kt` (Python's `\s` / `\d`, `str.strip`, `re.M` with `\n` as the only line end); nothing else touches the
/// text (no timestamp repair, no punctuation tidy).
enum PostProcV2 {
    private static let ws = RestartGuard.ws
    /// nl_util.HEAD (merge6.py): a list heading, `#`s required.
    private static let headM6 = rx("(?md)^\(ws)*#+\(ws)*(決定|待辦)[^\\n]*$")
    /// postproc_v2.HEAD / v5_budget_merge.HEAD: the `#`s optional.
    private static let head = rx("(?md)^\(ws)*(?:#+\(ws)*)?(決定|待辦)[^\\n]*$")
    private static let bullet = rx("(?d)^\(ws)*(?:[-*•](?![-*•])|\\p{Nd}+[.、)](?!\\p{Nd}))\(ws)*(.*\\S)\(ws)*$")
    private static let anchor = rx("\(ws)*\\[[\\p{Nd}:, ]+\\]")
    private static let blanks = rx("\\n{3,}")
    private static let emptyHeading = rx("(?md)^#+\(ws)*(?:決定|待辦)\(ws)*\\n(?=\(ws)*(?:#|\\z))")
    private static let wsRun = rx(ws)
    static let bypassMax = 2400

    private static func cp(_ s: String) -> Int { s.unicodeScalars.count }
    private static func lines(_ s: String) -> [String] { s.unicodeScalars.split(separator: "\n", omittingEmptySubsequences: false).map { String(String.UnicodeScalarView($0)) } }
    private static func whole(_ s: String) -> NSRange { NSRange(location: 0, length: (s as NSString).length) }

    /// `merge6.py` on one part's summary: more than `maxTopics` `## ` sections are merged, the adjacent pair with the shortest
    /// combined body first (the earliest on a tie), titles joined with `join`, paragraphs one per line.
    static func merge6(_ prose: String, maxTopics: Int = 6, join: String = "；") -> String {
        let ns = prose as NSString
        let k = headM6.firstMatch(in: prose, range: whole(prose))
        let headText = k.map { ns.substring(to: $0.range.location) } ?? prose
        let tail = k.map { ns.substring(from: $0.range.location) } ?? ""
        var pre: [String] = [], titles: [String] = [], bodies: [[String]] = []
        for l in lines(headText) {
            if l.hasPrefix("## ") && Array(l.unicodeScalars.prefix(3)) == Array("## ".unicodeScalars) {
                titles.append(RestartGuard.pyStrip(String(String.UnicodeScalarView(l.unicodeScalars.dropFirst(3))))); bodies.append([])
            } else if !bodies.isEmpty { bodies[bodies.count - 1].append(l) } else { pre.append(l) }
        }
        if titles.count <= maxTopics { return prose }
        func len(_ b: [String]) -> Int { cp(replace(wsRun, b.joined(), "")) }
        while titles.count > maxTopics {
            var best = 1
            if titles.count > 2 { for j in 2..<titles.count where len(bodies[j - 1]) + len(bodies[j]) < len(bodies[best - 1]) + len(bodies[best]) { best = j } }
            let a = best - 1
            let body = bodies[a].filter { !RestartGuard.pyStrip($0).isEmpty } + bodies[best].filter { !RestartGuard.pyStrip($0).isEmpty }
            titles[a] = titles[a] + join + titles[best]
            bodies[a] = body + [""]
            titles.remove(at: best); bodies.remove(at: best)
        }
        let h = pre.joined(separator: "\n") + (pre.isEmpty ? "" : "\n") +
            titles.indices.map { "## " + titles[$0] + "\n" + bodies[$0].joined(separator: "\n") }.joined(separator: "\n")
        return RestartGuard.pyRstrip(h) + "\n" + (tail.isEmpty ? "" : "\n" + tail)
    }

    /// `body_chars`: the text before the first list heading, anchors and whitespace out.
    static func bodyChars(_ text: String) -> Int {
        let m = head.firstMatch(in: text, range: whole(text))
        let body = m.map { (text as NSString).substring(to: $0.range.location) } ?? text
        return cp(replace(wsRun, replace(anchor, body, ""), ""))
    }

    /// `flatten_lists`: bullet / number prefixes removed, consecutive items joined as prose (`；` between, `。` at the end).
    static func flattenLists(_ text: String) -> String {
        let ls = lines(text)
        var out: [String] = []
        var i = 0
        let n = ls.count
        func item(_ l: String) -> String? {
            guard let m = bullet.firstMatch(in: l, range: whole(l)) else { return nil }
            return (l as NSString).substring(with: m.range(at: 1))
        }
        while i < n {
            if item(ls[i]) == nil { out.append(ls[i]); i += 1; continue }
            var items: [String] = []
            var j = i
            while j < n {
                if let it = item(ls[j]) { items.append(RestartGuard.pyStrip(it)); j += 1 }
                else if RestartGuard.pyStrip(ls[j]).isEmpty && j + 1 < n && item(ls[j + 1]) != nil { j += 1 }
                else { break }
            }
            let kept = items.filter { $0 != "無" && $0 != "无" }
            if !kept.isEmpty {
                let trim: (String) -> String = { x in
                    var u = Array(x.unicodeScalars)
                    while let l = u.last, "。；;,， ".unicodeScalars.contains(l) { u.removeLast() }
                    return String(String.UnicodeScalarView(u))
                }
                out.append(kept.map(trim).joined(separator: "；") + "。")
            }
            i = j
        }
        let res = RestartGuard.pyRstrip(replace(blanks, out.joined(separator: "\n"), "\n\n")) + "\n"
        return RestartGuard.pyRstrip(replace(emptyHeading, res, "")) + "\n"
    }

    /// `split_lists`: the body and the `-` items of each list section (an empty `- 無` item is left out).
    private static func splitLists(_ prose: String) -> (body: String, lists: [String: [String]]) {
        let ms = head.matches(in: prose, range: whole(prose))
        if ms.isEmpty { return (RestartGuard.pyStrip(prose), [:]) }
        let ns = prose as NSString
        let body = RestartGuard.pyStrip(ns.substring(to: ms[0].range.location))
        var lists: [String: [String]] = [:]
        for (j, h) in ms.enumerated() {
            let from = h.range.location + h.range.length
            let to = j + 1 < ms.count ? ms[j + 1].range.location : ns.length
            let seg = ns.substring(with: NSRange(location: from, length: max(0, to - from)))
            lists[ns.substring(with: h.range(at: 1)), default: []] += lines(seg).map { RestartGuard.pyStrip($0) }
                .filter { $0.hasPrefix("-") && $0 != "- 無" && $0 != "-無" }
        }
        return (body, lists)
    }

    /// `merge_meeting(part_proses, cap=False)`: the parts' `merge6`d summaries as the meeting's minutes.
    static func mergeMeeting(_ parts: [String]) -> String {
        if parts.count == 1 && bodyChars(parts[0]) <= bypassMax { return flattenLists(parts[0]) }
        var bodies: [String] = []
        var lists: [(key: String, items: [String])] = [("決定", []), ("待辦", [])]
        for p in parts {
            let (b, l) = splitLists(p)
            bodies.append(b)
            for i in lists.indices { for x in (l[lists[i].key] ?? []) where !lists[i].items.contains(x) { lists[i].items.append(x) } }
        }
        let prose = bodies.joined(separator: "\n\n") + lists.map { "\n\n## \($0.key)\n\n" + ($0.items.isEmpty ? "- 無" : $0.items.joined(separator: "\n")) }.joined()
        return flattenLists(prose)
    }

    /// One part's reply as the reference's `prose`: the plan line off, `strip()`, then `merge6`. Returns (plan, prose).
    static func partProse(_ raw: String, maxTopics: Int, join: String) -> (plan: String?, prose: String) {
        let (plan, body) = RestartGuard.splitPlan(RestartGuard.pyStrip(raw))
        return (plan, merge6(body, maxTopics: maxTopics, join: join))
    }
}

/// The model's private notes, taken out of a finished reply before the parts are merged for storage and display. Twin of the
/// Android rule (same test vectors, ios/tests/golden/self_notes.json). The decoder and Gate A (`Rc2Parity`) never see it.
///
/// Removed, whole lines only:
///  - a self-note in brackets, `（註：…）` or `(註: …)`; without its closing bracket only as the part's last line (cut off);
///  - a `# 計畫：` line that is not the part's leading plan line (`PostProcV2.partProse` takes that one off, as before).
/// Every other line stays as it is, `（註：…）` inside a sentence included; a reply without such lines is returned unchanged.
/// The card's `meta_cut` is not used here: it also matches real sentences (字數, 備註…).
enum SelfNotes {
    private static let note = rx("^[（(]註[：:]")

    static func strip(_ reply: String) -> String {
        let ls = reply.components(separatedBy: "\n")
        func blank(_ l: String) -> Bool { RestartGuard.pyStrip(l).isEmpty }
        let isPlan = ls.map { RestartGuard.matches(RestartGuard.planStart, $0) }
        let kind = ls.map(noteKind)
        var drop = kind.map { $0 == .closed }
        if let first = ls.indices.first(where: { !drop[$0] && !blank(ls[$0]) }) {
            for i in ls.indices where i > first && isPlan[i] { drop[i] = true }
        }
        if let last = ls.indices.last(where: { !drop[$0] && !blank(ls[$0]) }), kind[last] == .open { drop[last] = true }
        guard drop.contains(true) else { return reply }
        var out: [String] = [], gap = false
        for (i, l) in ls.enumerated() {
            if drop[i] { gap = true; continue }
            if gap && blank(l) && (out.last.map(blank) ?? true) { continue }   // one blank line where the notes were
            if !blank(l) { gap = false }
            out.append(l)
        }
        while let l = out.last, blank(l) { out.removeLast() }
        return out.joined(separator: "\n")
    }

    private enum Kind { case none, closed, open }

    /// `closed`: the bracket opened by the note closes at the end of the line; `open`: it never closes; `none`: text follows it.
    private static func noteKind(_ line: String) -> Kind {
        let s = RestartGuard.pyStrip(line)
        guard RestartGuard.matches(note, s) else { return .none }
        var depth = 0
        let cs = Array(s.unicodeScalars)
        for (i, c) in cs.enumerated() {
            if c == "（" || c == "(" { depth += 1 } else if c == "）" || c == ")" { depth -= 1 }
            if depth == 0 { return i == cs.count - 1 ? .closed : .none }
        }
        return .open
    }
}
