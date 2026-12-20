import Foundation

/// `restart_guard_v2_1.py` (SamplerProfile v2.1, Prime6 v2 Option C RC2, item 164): the guard of the published
/// `sampler_profile.json` (`restart_guard.mode: "v2.1"`). Twin of Android `RestartGuard.guardV21` / `cutV21` / `state`
/// (checked on the same 624 reference vectors). It never cuts on a divider before the conclusion (a stray divider line is
/// dropped from the kept text; the dividers are banned at decode time), and cuts at the first of: `post_conclusion` (a divider
/// or a bold timestamped title after `## 待辦` / `## 決定`), `replan`, `title_overlap` (4-gram Jaccard >= 0.65 or equal
/// normalised titles), `replay_8gram` (>= 60 % of a line's 8-grams seen, once the plan's topics are written) and
/// `sent_replay` (intra-paragraph loops: 3 consecutive sentences replaying earlier ones, a 5th sentence citing the same anchor
/// with the same 4-character start, or a recap after the plan's topics). The opt-in rules of the reference that are off in the
/// published profile (`ts_wrap`, far / malformed anchors) are not ported. Offsets inside a line are UTF-16 units, as Android's.
extension RestartGuard {
    struct Cut: Equatable {
        var text: String
        var line: Int?
        var reason: String?
    }

    static let planStart = rx("^\(ws)*# ?計畫[：:]")
    private static let anchorRx = rx(#"\[(\p{Nd}{1,3}(?::\p{Nd}{2}){1,2})\]"#)
    private static let boldTs = rx("^\(ws)*\\*\\*[^*\\n]+\\*\\*\(ws)*[(（]\\p{Nd}+:\\p{Nd}+")
    private static let todoHead = rx("^\(ws)*#+\(ws)*(?:待辦|決定)")
    private static let sentSplit = rx("[^。！？\\n]+[。！？]?")
    private static let danglingTitle = rx("(?:^|\\n)[ \\t]*##[^\\n]*$")
    private static let sentOffset = 550
    private static let sentRatio = 0.68
    private static let sentSameAnchor = 5
    private static let sentStreak = 3
    private static let recapCont = 0.35
    private static let recapStreak = 2

    private static func cpLen(_ s: String) -> Int { s.unicodeScalars.count }
    private static func ns(_ s: String) -> NSString { s as NSString }
    private static func whole(_ s: String) -> NSRange { NSRange(location: 0, length: (s as NSString).length) }

    /// `g4`: the 4-code-point windows of the `norm`ed text.
    static func grams4(_ s: String) -> Set<[Unicode.Scalar]> {
        let n = Array(norm(s).unicodeScalars)
        guard n.count >= 4 else { return [] }
        var out = Set<[Unicode.Scalar]>()
        for j in 0...(n.count - 4) { out.insert(Array(n[j..<(j + 4)])) }
        return out
    }

    private struct Pre: Hashable { var anchor: String; var pre: [Unicode.Scalar] }

    /// `sent_loop_cut`: the UTF-16 offset in line `l` of the first looping sentence, or nil; adds the 8-grams of every sentence
    /// of the line to `seen8Sents` (and the anchors' 4-grams to `anchorG4`).
    private static func sentLoopCut(_ l: String, _ seen8Sents: inout Set<[Unicode.Scalar]>, nPlanOk: Bool,
                                    anchorG4: inout [String: [Set<[Unicode.Scalar]>]], extraSection: Bool) -> Int? {
        var groups: [Pre: Int] = [:]
        let lns = ns(l)
        var spos = 0, run = 0, rrun = 0, rrunFirst = -1, runFirst = -1
        for m in sentSplit.matches(in: l, range: whole(l)) {
            let sent = lns.substring(with: m.range)
            var k = spos <= lns.length ? lns.range(of: sent, options: .literal, range: NSRange(location: spos, length: lns.length - spos)).location : NSNotFound
            if k == NSNotFound { k = spos }
            spos = k + (sent as NSString).length
            if pyStrip(sent).isEmpty { continue }
            let sg = grams8(sent)
            let bad = (nPlanOk || k >= sentOffset) && sg.count >= 10 && Double(sg.intersection(seen8Sents).count) / Double(sg.count) >= sentRatio
            if bad { if run == 0 { runFirst = k }; run += 1 } else { run = 0 }
            if run >= sentStreak { return runFirst }
            let sNs = ns(sent)
            var anchors = Set<String>()
            for a in anchorRx.matches(in: sent, range: whole(sent)) { anchors.insert(sNs.substring(with: a.range(at: 1))) }
            let noTs = replace(ts, sent, "")
            let pre = Array(norm(noTs).unicodeScalars.prefix(4))
            let sg4 = grams4(noTs)
            var recap = false
            if !anchors.isEmpty && !sg4.isEmpty && anchors.allSatisfy({ anchorG4[$0] != nil }) {
                recap = anchors.allSatisfy { a in
                    (anchorG4[a] ?? []).map { o in Double(sg4.intersection(o).count) / Double(sg4.count) }.max()! >= recapCont
                }
            }
            if recap && extraSection { if rrun == 0 { rrunFirst = k }; rrun += 1 } else { rrun = 0 }
            for a in anchors { anchorG4[a, default: []].append(sg4) }
            if rrun >= recapStreak { return rrunFirst }
            if !anchors.isEmpty && pre.count >= 4 {
                for a in anchors {
                    let key = Pre(anchor: a, pre: pre)
                    let c = (groups[key] ?? 0) + 1
                    groups[key] = c
                    if c >= sentSameAnchor { return k }
                }
            }
            seen8Sents.formUnion(sg)
        }
        return nil
    }

    /// `restart_guard_v2_1.guard(prose, plan)` (no valid timestamps, `ts_wrap` and the opt-in sentence checks off).
    static func guardV21(_ prose: String, plan: String?) -> Cut {
        let nPlan = (plan?.isEmpty == false) ? plan!.unicodeScalars.filter { $0 == "；" }.count + 1 : 6
        let lines = prose.unicodeScalars.split(separator: "\n", omittingEmptySubsequences: false).map { String(String.UnicodeScalarView($0)) }
        var titles: [(g: Set<[Unicode.Scalar]>, n: [Unicode.Scalar])] = []
        var seen8 = Set<[Unicode.Scalar]>(), seen8Sents = Set<[Unicode.Scalar]>()
        var anchorG4: [String: [Set<[Unicode.Scalar]>]] = [:]
        var keptDiv = Set<Int>()
        var sections = 0, todo = false
        var pos = 0   // UTF-16 offset of the start of line i
        let proseNs = ns(prose)
        func cut(_ i: Int, _ why: String) -> Cut { Cut(text: pyRstrip(proseNs.substring(to: pos)), line: i, reason: why) }
        for (i, l) in lines.enumerated() {
            let s = pyStrip(l)
            if !s.isEmpty && matches(replan, s) { return cut(i, "replan") }
            let isTitle = s.hasPrefix("## ") && Array(s.unicodeScalars.prefix(3)) == Array("## ".unicodeScalars)
            if isTitle {
                let rest = String(String.UnicodeScalarView(s.unicodeScalars.dropFirst(3)))
                let t = grams4(rest), tn = Array(norm(rest).unicodeScalars)
                for old in titles {
                    let inter = t.intersection(old.g).count
                    if !t.isEmpty && !old.g.isEmpty && Double(inter) / Double(t.count + old.g.count - inter) >= 0.65 { return cut(i, "title_overlap") }
                    if tn.count >= 2 && tn == old.n { return cut(i, "title_overlap") }
                }
                titles.append((t, tn)); sections += 1
            }
            if matches(todoHead, s) { todo = true }
            let isDiv = matches(div, s)
            if todo && !s.isEmpty && (isDiv || matches(boldTs, s)) { return cut(i, "post_conclusion") }
            let lLen = ns(l).length
            if isDiv && !todo { keptDiv.insert(i); pos += lLen + 1; continue }   // a stray divider: neither a cut nor counted
            if !s.isEmpty && !isTitle && !isDiv {
                if let k = sentLoopCut(l, &seen8Sents, nPlanOk: sections >= nPlan, anchorG4: &anchorG4, extraSection: sections > nPlan) {
                    let head = pyRstrip(proseNs.substring(to: pos + k))
                    return Cut(text: pyRstrip(replace(danglingTitle, head, "")), line: i, reason: "sent_replay")
                }
            }
            if sections >= nPlan && !s.isEmpty && !isTitle {
                let g = grams8(s)
                if g.count >= 10 && Double(g.intersection(seen8).count) / Double(g.count) >= 0.6 { return cut(i, "replay_8gram") }
            }
            seen8.formUnion(grams8(s)); pos += lLen + 1
        }
        let kept = keptDiv.isEmpty ? prose : lines.enumerated().filter { !keptDiv.contains($0.offset) }.map(\.element).joined(separator: "\n")
        return Cut(text: kept, line: nil, reason: nil)
    }

    /// `restart_guard_v2_1.state`: the latest `[m:ss]` cited, whether `## 待辦` / `## 決定` was opened, the `## ` sections.
    struct State: Equatable { var maxTs: Int; var todoSeen: Bool; var sections: Int }

    static func state(_ prose: String) -> State {
        var mx = 0, todo = false, sec = 0
        for l in prose.unicodeScalars.split(separator: "\n", omittingEmptySubsequences: false).map({ String(String.UnicodeScalarView($0)) }) {
            let s = pyStrip(l)
            if s.hasPrefix("## ") { sec += 1 }
            if matches(todoHead, s) { todo = true }
            let lns = ns(l)
            for a in anchorRx.matches(in: l, range: whole(l)) { mx = max(mx, toSec(lns.substring(with: a.range(at: 1)))) }
        }
        return State(maxTs: mx, todoSeen: todo, sections: sec)
    }

    /// `tosec`: `[h:]m:ss` in seconds; the digits are `\p{Nd}` as Python's `int()` reads them (fullwidth `７:２２` = 442).
    static func toSec(_ a: String) -> Int {
        a.split(separator: ":").reduce(0) { acc, part in
            acc * 60 + part.reduce(0) { $0 * 10 + ($1.wholeNumberValue ?? 0) }
        }
    }

    /// `_rg_apply` under v2.1: the text cut at its first restart (plan line + blank line + kept body), nil without one.
    static func applyV21(_ text: String) -> (text: String, line: Int, reason: String)? {
        let (plan, body) = splitPlan(pyStrip(text))
        let c = guardV21(body, plan: plan ?? "")
        guard let why = c.reason, let line = c.line else { return nil }
        return ((plan.map { $0 + "\n\n" } ?? "") + c.text, line, why)
    }

    /// `_cut2` of onepass_v2_1.py: `text` (a whole reply, plan line first) through the guard; the plan line is put back in front
    /// and, unlike `apply`, the text is returned rewritten (stray dividers dropped) even when nothing is cut.
    static func cutV21(_ text: String) -> Cut {
        let (plan, body) = splitPlan(pyStrip(text))
        let c = guardV21(body, plan: plan ?? "")
        return Cut(text: (plan.map { $0 + "\n\n" } ?? "") + c.text, line: c.line, reason: c.reason)
    }

    // ---- ts_rollback (item 245, Prime Minutes 0.59.2; twin of Android RestartGuard.tsRollback) ----

    static func tsRollback(_ prose: String, tStart: Int, tEnd: Int) -> Int? {
        let span = tEnd - tStart
        guard span > 0 else { return nil }
        var secMax = -1
        var covered = false
        var pos = 0
        for l in prose.split(separator: "\n", omittingEmptySubsequences: false).map(String.init) {
            if pyStrip(l).hasPrefix("## ") { secMax = -1; covered = false; pos += l.utf16.count + 1; continue }
            let chars = Array(l.utf16)
            var k = 0
            while k < chars.count {
                var e = k
                while e < chars.count && chars[e] != 0x3002 && chars[e] != 0xFF01 && chars[e] != 0xFF1F { e += 1 }
                let end = e < chars.count ? e + 1 : e
                let sent = String(decoding: chars[k..<end], as: UTF16.self)
                for a in MinutesTidy.anchors(sent) {
                    if covered && a + 120 < secMax && (a - tStart) * 4 <= span { return pos + k }
                    if a > secMax { secMax = a }
                    if (secMax - tStart) * 100 >= span * 88 || secMax + 30 >= tEnd { covered = true }
                }
                k = end
            }
            pos += l.utf16.count + 1
        }
        return nil
    }

    static func cutTsRollback(_ text: String, tStart: Int, tEnd: Int) -> Cut {
        let (pl, body) = splitPlan(pyStrip(text))
        guard let k = tsRollback(body, tStart: tStart, tEnd: tEnd) else { return Cut(text: text, line: nil, reason: nil) }
        let idx = body.utf16.index(body.utf16.startIndex, offsetBy: k)
        let prefix = pyRstrip(String(body[..<idx]))
        let kept = pyRstrip(replace(danglingTitle, prefix, ""))
        return Cut(text: (pl.map { $0 + "\n\n" } ?? "") + kept, line: nil, reason: "ts_rollback")
    }

    final class RollbackOnline: GenerationGuard {
        private let inner: GenerationGuard?
        private let tStart: Int, tEnd: Int
        private let prefix: String
        private(set) var stopped = false
        private var checked = 0
        init(inner: GenerationGuard?, tStart: Int, tEnd: Int, prefix: String = "") {
            self.inner = inner; self.tStart = tStart; self.tEnd = tEnd; self.prefix = prefix
        }
        func step(_ text: String) -> GenerationGuardStep {
            let st = inner?.step(text) ?? GenerationGuardStep()
            if st.stop { return st }
            let full = prefix + text
            let u = Array(full.utf16)
            var last = -1
            if u.count > checked {
                for i in stride(from: u.count - 1, through: checked, by: -1) {
                    let c = u[i]
                    if c == 0x3002 || c == 0xFF01 || c == 0xFF1F || c == 0x0A { last = i; break }
                }
            }
            if last >= checked {
                checked = last + 1
                let idx = full.utf16.index(full.utf16.startIndex, offsetBy: checked)
                if RestartGuard.cutTsRollback(String(full[..<idx]), tStart: tStart, tEnd: tEnd).reason != nil {
                    stopped = true
                    return GenerationGuardStep(eosBoost: 0, stop: true)
                }
            }
            return st
        }
        func finish(_ text: String) -> String { inner?.finish(text) ?? text }
    }
}
