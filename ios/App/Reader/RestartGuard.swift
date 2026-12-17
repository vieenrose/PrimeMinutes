import Foundation

/// The opt-in restart guard of a one-pass card (`"restart_guard": "v1"`): twin of `restart_guard.py` `guard(mode="v1")`
/// (Sloth/Opus q12 audit, 2026-12-17). Once the summary has written as many `## ` topics as its `# 計畫：` plan line
/// announces, the model has finished; what follows in the audited outputs is a restart (a `---` divider then a second
/// summary, a bold `**…**` block, a new plan line, a duplicated topic title) or a replay of sentences already written.
/// The guard cuts the part at the first such line. With causal decoding (T = 0, or a fixed seed) a post-hoc cut is exactly
/// what an online guard would produce. A card without the key reads `.none`: nothing here runs and the part is unchanged.
extension RestartGuard {
    /// `_rg_apply` of onepass_v6_guard.py: `text` is the part's whole raw reply (plan line kept in front). Returns the text
    /// cut at the first restart (plan line + blank line + the kept body) and the reason, or nil when nothing restarts.
    func apply(_ text: String) -> (text: String, reason: String)? {
        guard self == .v1 else { return nil }
        let (plan, body) = OnePassLane.splitPlan(text.trimmingCharacters(in: .whitespacesAndNewlines))
        guard let cut = Self.guardV1(body, plan: plan ?? "") else { return nil }
        return ((plan.map { $0 + "\n\n" } ?? "") + cut.kept, cut.reason)
    }

    /// `guard(prose, plan, mode="v1")`: `prose` is the summary body without the plan line. `kept` is the body cut before
    /// the offending line (trailing whitespace dropped), `line` the index of that line, `reason` one of dup_title /
    /// divider / bold_restart / replan / replay_8gram.
    static func guardV1(_ prose: String, plan: String) -> (kept: String, line: Int, reason: String)? {
        let nPlan = plan.isEmpty ? 6 : plan.filter { $0 == "；" }.count + 1
        let lines = prose.components(separatedBy: "\n")
        var titles = Set<String>(), seen8 = Set<String>(), sections = 0
        func cut(_ i: Int, _ why: String) -> (kept: String, line: Int, reason: String) {
            (replace(trailing, lines[..<i].joined(separator: "\n"), ""), i, why)
        }
        for (i, l) in lines.enumerated() {
            let s = l.trimmingCharacters(in: .whitespacesAndNewlines)
            if s.hasPrefix("## ") {
                let t = norm(String(s.dropFirst(3)))
                if titles.contains(t) { return cut(i, "dup_title") }
                titles.insert(t)
                sections += 1
            }
            if sections >= nPlan && !s.isEmpty && !s.hasPrefix("## ") {
                if matches(div, s) { return cut(i, "divider") }
                if matches(bold, s) { return cut(i, "bold_restart") }
                if matches(replan, s) { return cut(i, "replan") }
                let g = grams8(s)
                if g.count >= 10 && Double(g.intersection(seen8).count) / Double(g.count) >= 0.6 { return cut(i, "replay_8gram") }
            }
            seen8.formUnion(grams8(s))
        }
        return nil
    }

    // MARK: restart_guard.py's patterns and helpers

    private static let div = rx(#"^\s*(?:-{3,}|\*{3,}|_{3,})\s*$"#)
    private static let bold = rx(#"^\s*\*\*[^*\n]{1,40}\*\*"#)
    private static let replan = rx(#"^\s*[#*]*\s*計畫[：:]"#)
    private static let ts = rx(#"\[\d{1,3}(?::\d{2}){1,2}\]"#)
    private static let skipped = rx(#"[\s,，、]"#)
    private static let trailing = rx(#"\s+$"#)   // Python rstrip

    /// Python `re.match`: anchored at the start (every pattern above starts with `^`).
    private static func matches(_ r: NSRegularExpression, _ s: String) -> Bool {
        r.firstMatch(in: s, range: NSRange(location: 0, length: (s as NSString).length)) != nil
    }

    /// `norm`: no whitespace, no ASCII / full-width commas, no 、.
    private static func norm(_ s: String) -> String { replace(skipped, s, "") }

    /// `grams8`: the 8-character (code point) windows of the line without its `[m:ss]` anchors.
    private static func grams8(_ s: String) -> Set<String> {
        let n = Array(norm(replace(ts, s, "")).unicodeScalars)
        guard n.count >= 8 else { return [] }
        var out = Set<String>()
        for j in 0...(n.count - 8) { var v = String.UnicodeScalarView(); v.append(contentsOf: n[j..<(j + 8)]); out.insert(String(v)) }
        return out
    }
}
