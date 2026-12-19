import Foundation

/// The opt-in restart guard of a one-pass card (`"restart_guard": "v1"`): twin of `restart_guard.py` `guard(mode="v1")`
/// (Sloth/Opus q12 audit, 2026-12-17) and of Android `RestartGuard.kt`. Once the summary has written as many `## ` topics as
/// its `# 計畫：` plan line announces (`；` + 1, 6 without a plan), what the model writes next is a restart: a `---` / `***` /
/// `___` divider, a bold `**…**` block, a new plan line, or a line whose 8-grams were mostly written already; a `## ` title
/// written twice is a restart at any point. The reply is cut right before the first such line. A card without the key reads
/// `.none`: nothing here runs and the part is unchanged.
///
/// Code point for code point like the Python (checked on the 431 reference vectors, tests/resources/restart_guard_v1_vectors.json):
/// Python's `\s` / `str.isspace` and `str.strip` (not ICU's `\s` nor Foundation's whitespace sets, which differ on U+001C–U+001F,
/// U+000B and U+0085), `\d` = `\p{Nd}`, lines split on U+000A only (a Swift `Character` would glue `\r\n`), titles and 8-grams
/// compared as code points (Swift `String` equality is canonical equivalence, Python's is not).
extension RestartGuard {
    /// `_rg_apply` of onepass_v6_guard.py: `text` is the part's whole raw reply (plan line kept in front). Returns the text
    /// cut at the first restart (plan line + blank line + the kept body), the line cut at (in the body) and the reason, or nil
    /// when nothing restarts (the caller keeps `text` as it is, byte for byte).
    func apply(_ text: String) -> (text: String, line: Int, reason: String)? {
        switch self {
        case .none: return nil
        case .v1: return Self.applyV1(text)
        case .v21: return Self.applyV21(text)
        }
    }

    static func applyV1(_ text: String) -> (text: String, line: Int, reason: String)? {
        let (plan, body) = splitPlan(pyStrip(text))
        guard let cut = guardV1(body, plan: plan ?? "") else { return nil }
        return ((plan.map { $0 + "\n\n" } ?? "") + cut.kept, cut.line, cut.reason)
    }

    /// `guard(prose, plan, mode="v1")`: `prose` is the summary body without the plan line. `kept` is the body cut before
    /// the offending line (trailing whitespace dropped), `line` the index of that line, `reason` one of dup_title /
    /// divider / bold_restart / replan / replay_8gram.
    static func guardV1(_ prose: String, plan: String) -> (kept: String, line: Int, reason: String)? {
        let nPlan = plan.isEmpty ? 6 : plan.unicodeScalars.filter { $0 == "；" }.count + 1
        let lines = prose.unicodeScalars.split(separator: "\n", omittingEmptySubsequences: false).map { String(String.UnicodeScalarView($0)) }
        var titles: [[Unicode.Scalar]] = [], seen8 = Set<[Unicode.Scalar]>(), sections = 0
        func cut(_ i: Int, _ why: String) -> (kept: String, line: Int, reason: String) {
            (pyRstrip(lines[..<i].joined(separator: "\n")), i, why)
        }
        for (i, l) in lines.enumerated() {
            let s = pyStrip(l)
            let su = Array(s.unicodeScalars)
            let isTitle = su.starts(with: Self.titleMark)
            if isTitle {
                let t = Array(norm(String(String.UnicodeScalarView(su.dropFirst(3)))).unicodeScalars)
                if titles.contains(t) { return cut(i, "dup_title") }
                titles.append(t)
                sections += 1
            }
            if sections >= nPlan && !su.isEmpty && !isTitle {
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

    /// The guard while a reply streams (pass 1, `MfaSession`'s per-token `GenerationGuard`): each time a line completes, the
    /// reply's complete lines are checked and the generation ends at the first restart. A later token cannot change a complete
    /// line and the cut keeps only earlier lines, so stopping there gives the post-hoc cut of the whole reply (with causal
    /// decoding) without decoding the restarted second draft. `finish` is that post-hoc cut: it also catches a restart on an
    /// unterminated last line, and is all an engine without streaming (the tests' fakes) applies.
    final class Online: GenerationGuard {
        /// The cut `finish` applied (reason), or nil.
        private(set) var cutReason: String?
        /// Whether `step` asked the engine to stop.
        private(set) var stopped = false
        private var lastNl = -1
        private let mode: RestartGuard
        /// Text already written before the generated one (a min-length round continues a reply): the guard sees both.
        private let prefix: String
        /// `finish` keeps the text as generated (the caller cuts it itself); `cutReason` is still set.
        private let keepRaw: Bool

        init(mode: RestartGuard = .v1, prefix: String = "", keepRaw: Bool = false) { self.mode = mode; self.prefix = prefix; self.keepRaw = keepRaw }

        func step(_ text: String) -> GenerationGuardStep {
            let r = step0(prefix + text)
            if r.stop { stopped = true }
            return r
        }

        private func step0(_ text: String) -> GenerationGuardStep {
            let u = text.utf8
            guard let nl = u.lastIndex(of: 10) else { return GenerationGuardStep() }
            let off = u.distance(from: u.startIndex, to: nl)
            if off > lastNl {
                lastNl = off
                let head = String(text[...nl])
                // Only the plan line so far: its body is not written yet (the plan regex needs the lines after it), so the plan
                // line would read as a second plan. A complete reply never looks like this.
                if mode == .v21 {
                    let st = RestartGuard.pyStrip(head)
                    if !st.contains("\n") && RestartGuard.matches(RestartGuard.planStart, st) { return GenerationGuardStep() }
                }
                if mode.apply(head) != nil { return GenerationGuardStep(eosBoost: 0, stop: true) }
            }
            return GenerationGuardStep()
        }

        func finish(_ text: String) -> String {
            guard let c = mode.apply(prefix + text) else { return text }
            cutReason = c.reason
            if keepRaw { return text }
            return c.text.hasPrefix(prefix) ? String(c.text.dropFirst(prefix.count)) : c.text
        }
    }

    // MARK: restart_guard.py's patterns and helpers

    /// Python's `\s` for str patterns (= `str.isspace`, every code point checked on CPython; Android `RestartGuard.WS`).
    static let ws = #"[\t\n\x{0B}\f\r\x{1C}-\x{1F} \x{85}\x{A0}\x{1680}\x{2000}-\x{200A}\x{2028}\x{2029}\x{202F}\x{205F}\x{3000}]"#
    static let div = rx("^\(ws)*(?:-{3,}|\\*{3,}|_{3,})\(ws)*$")
    static let bold = rx("^\(ws)*\\*\\*[^*\\n]{1,40}\\*\\*")
    static let replan = rx("^\(ws)*[#*]*\(ws)*計畫[：:]")
    static let ts = rx(#"\[\p{Nd}{1,3}(?::\p{Nd}{2}){1,2}\]"#)
    /// onepass_v6_guard.py `split_plan`: `re.match(r"\s*(# ?計畫[：:][^\n]*)\n+", text)`.
    static let plan = rx("^\(ws)*(# ?計畫[：:][^\\n]*)\\n+")
    static let titleMark = Array("## ".unicodeScalars)

    /// `str.isspace()` of one code point.
    static func isPySpace(_ c: Unicode.Scalar) -> Bool {
        switch c.value {
        case 0x09...0x0D, 0x1C...0x20, 0x85, 0xA0, 0x1680, 0x2000...0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000: return true
        default: return false
        }
    }

    /// Python `str.strip()` / `str.rstrip()`.
    static func pyStrip(_ s: String) -> String {
        let u = s.unicodeScalars
        guard let a = u.firstIndex(where: { !isPySpace($0) }), let b = u.lastIndex(where: { !isPySpace($0) }) else { return "" }
        return String(String.UnicodeScalarView(u[a...b]))
    }
    static func pyRstrip(_ s: String) -> String {
        let u = s.unicodeScalars
        guard let b = u.lastIndex(where: { !isPySpace($0) }) else { return "" }
        return String(String.UnicodeScalarView(u[...b]))
    }

    /// `split_plan`: (plan line or nil, the rest stripped); without a plan line the text as given.
    static func splitPlan(_ text: String) -> (plan: String?, body: String) {
        let ns = text as NSString
        guard let m = plan.firstMatch(in: text, range: NSRange(location: 0, length: ns.length)) else { return (nil, text) }
        return (ns.substring(with: m.range(at: 1)), pyStrip(ns.substring(from: m.range.location + m.range.length)))
    }

    /// Python `re.match`: anchored at the start (every pattern above starts with `^`).
    static func matches(_ r: NSRegularExpression, _ s: String) -> Bool {
        r.firstMatch(in: s, range: NSRange(location: 0, length: (s as NSString).length)) != nil
    }

    /// `norm`: no whitespace, no `,` / `，` / `、`.
    static func norm(_ s: String) -> String {
        var o = String.UnicodeScalarView()
        for c in s.unicodeScalars where !isPySpace(c) && c != "," && c != "，" && c != "、" { o.append(c) }
        return String(o)
    }

    /// `grams8`: the 8-code-point windows of the line without its `[m:ss]` anchors.
    static func grams8(_ s: String) -> Set<[Unicode.Scalar]> {
        let n = Array(norm(replace(ts, s, "")).unicodeScalars)
        guard n.count >= 8 else { return [] }
        var out = Set<[Unicode.Scalar]>()
        for j in 0...(n.count - 8) { out.insert(Array(n[j..<(j + 8)])) }
        return out
    }
}
