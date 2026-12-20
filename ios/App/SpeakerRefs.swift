import Foundation

/// Android SpeakerRefs: the reader writes speakers as S1, S2 (speaker id n is "S{n+1}") and those stay in what is saved;
/// what is shown names them as the transcript does, so a later rename reaches the summary too.
enum SpeakerRefs {
    private static let ref = try! NSRegularExpression(pattern: #"(?<![A-Za-z0-9_])S(\d{1,2})(?![A-Za-z0-9_])"#)
    private static func han(_ c: Character) -> Bool { c.unicodeScalars.first.map { (0x3400...0x9FFF).contains($0.value) || (0xF900...0xFAFF).contains($0.value) } ?? false }

    /// `known`: speaker ids in the transcript; an S-number with no such speaker (a model slip) is left as written.
    static func resolve(_ text: String, label: (Int) -> String, known: Set<Int>?, wrap: (String) -> String = { $0 }) -> String {
        var out = "", last = text.startIndex
        for m in ref.matches(in: text, range: NSRange(text.startIndex..., in: text)) {
            guard let r = Range(m.range, in: text), let g = Range(m.range(at: 1), in: text), let n = Int(text[g]) else { continue }
            let id = n - 1
            out += text[last..<r.lowerBound]; last = r.upperBound
            if id < 0 || (known.map { !$0.contains(id) } ?? false) { out += text[r]; continue }
            let name = label(id)
            // Chinese takes no space before a Chinese name: "而 S1 則" → "而語者 1 則".
            if out.hasSuffix(" "), out.count >= 2, han(out[out.index(out.endIndex, offsetBy: -2)]), let f = name.first, han(f) { out.removeLast() }
            out += wrap(name)
            // A name ending in a digit or Latin letter runs into the Chinese after it: "語者 1將" → "語者 1 將".
            if let l = name.last, l.isLetter || l.isNumber, !han(l), r.upperBound < text.endIndex, han(text[r.upperBound]) { out += " " }
        }
        return out + text[last...]
    }
    /// A name as one unit on screen: it never wraps between "語者" and its number.
    static func unbreakable(_ s: String) -> String { s.replacingOccurrences(of: " ", with: "\u{00A0}") }

    /// A meeting's speakers as `resolve` takes them: the label of an id, and the ids present (nil: any).
    struct Labels { let label: (Int) -> String; let known: Set<Int>? }

    /// Android SpeakerRefs.resolveCited: `resolve` for text citing several meetings (an Ask answer). Each S-number belongs
    /// to the meeting of the citation that follows it (the last one for a tail after the last citation); `labels` maps a
    /// citation match to its meeting's speakers, or nil to leave that part as written.
    static func resolveCited(_ text: String, cite: NSRegularExpression, labels: (NSTextCheckingResult) -> Labels?) -> String {
        let ns = text as NSString
        let cites = cite.matches(in: text, range: NSRange(location: 0, length: ns.length))
        if cites.isEmpty || ref.firstMatch(in: text, range: NSRange(location: 0, length: ns.length)) == nil { return text }
        func segment(_ t: String, _ l: Labels?) -> String { l.map { resolve(t, label: $0.label, known: $0.known) } ?? t }
        var out = "", last = 0
        for (i, m) in cites.enumerated() {
            let l = labels(m)
            out += segment(ns.substring(with: NSRange(location: last, length: m.range.location - last)), l)
            out += ns.substring(with: m.range)
            last = m.range.location + m.range.length
            if i == cites.count - 1 { out += segment(ns.substring(from: last), l) }
        }
        return out
    }

    // ---- Neutral anonymization for summaries / titles (item 245, Carbon 2; twin of Android SpeakerRefs.resolveNeutral) ----
    // Self-contained (no dependency on ModelCard.swift so standalone Swift test targets compile).
    private static let rolePrefix = try! NSRegularExpression(
        pattern: #"(?<![A-Za-z0-9_./-])S(\d{1,2})\s*(強調|表示|提到|認為|指出|補充|說明|建議|詢問|回應|分享|提出)作為([\u3400-\u9FFF\uF900-\uFAFF]{2,8})([，。；\n])"#
    )
    private static let coordPair = try! NSRegularExpression(
        pattern: #"(?<![A-Za-z0-9_./-])S(\d{1,2})\s*(?:與|和|及|、)\s*S(\d{1,2})(?![A-Za-z0-9._+-])"#
    )
    private static let neutralRef = try! NSRegularExpression(pattern: #"(?<![A-Za-z0-9_./-])S(\d{1,2})(?![A-Za-z0-9._+-])"#)
    private static let badPrefixes = ["Galaxy ", "AWS ", "iPhone ", "第", "Q"]
    private static let unitNouns = ["階段", "版本", "型號", "賽季", "晶片", "季", "代", "級", "區", "棟"]
    private static let actionCues = ["明日", "明天", "下週", "下周", "這週", "这周", "將", "将", "會", "会", "負責", "负责", "預計", "预计", "承諾", "承诺", "需", "須", "须"]

    private static func isChineseText(_ s: String) -> Bool {
        var han = 0, foreign = 0
        for sc in s.unicodeScalars {
            let v = sc.value
            if (0x3400...0x9FFF).contains(v) || (0xF900...0xFAFF).contains(v) || (0x20000...0x2FFFF).contains(v) { han += 1 }
            else if (0xAC00...0xD7A3).contains(v) || (0x1100...0x11FF).contains(v) || (0x3130...0x318F).contains(v) ||
                (0x3041...0x3096).contains(v) || (0x30A1...0x30FA).contains(v) { foreign += 1 }
        }
        return han > 0 && foreign * 10 <= han
    }

    private static func isFalsePositive(_ text: String, _ start: String.Index, _ end: String.Index) -> Bool {
        let before = text[..<start]
        for p in badPrefixes {
            if before.count >= p.count {
                let tail = String(before.suffix(p.count))
                if p == "第" ? tail == p : tail.lowercased() == p.lowercased() { return true }
            }
        }
        var j = end
        while j < text.endIndex && (text[j] == " " || text[j] == "\u{3000}") { j = text.index(after: j) }
        if j < text.endIndex {
            let rest = text[j...]
            if unitNouns.contains(where: { rest.hasPrefix($0) }) { return true }
        }
        return false
    }

    /// Resolve `S1`, `S2`, ... for summaries and titles: named speakers keep their name; unnamed speakers render with
    /// Carbon's neutral wording (`與會者` / `一位與會者` / `與會人員` / `<role>強調`) instead of `語者 1`.
    static func resolveNeutral(_ text: String, named: (Int) -> String?, known: Set<Int>?, wrap: (String) -> String = { $0 }) -> String {
        guard text.contains("S") else { return text }
        let chinese = isChineseText(text)
        func knownId(_ id: Int) -> Bool { id >= 0 && (known.map { $0.contains(id) } ?? true) }
        var s = text
        if chinese {
            // 1. "S2強調作為介面設計師，" → "介面設計師強調，" (unnamed only)
            var out1 = "", last1 = s.startIndex
            for m in rolePrefix.matches(in: s, range: NSRange(s.startIndex..., in: s)) {
                guard let r = Range(m.range, in: s), let g1 = Range(m.range(at: 1), in: s),
                      let g2 = Range(m.range(at: 2), in: s), let g3 = Range(m.range(at: 3), in: s),
                      let g4 = Range(m.range(at: 4), in: s), let n = Int(s[g1]) else { continue }
                let id = n - 1
                out1 += s[last1..<r.lowerBound]; last1 = r.upperBound
                if !knownId(id) || named(id) != nil || isFalsePositive(s, r.lowerBound, g1.upperBound) { out1 += s[r] }
                else { out1 += "\(s[g3])\(s[g2])\(s[g4])" }
            }
            s = out1 + s[last1...]
            // 2. "S1與S2" / "S1、S2" / "S1和S2" / "S1及S2" → "與會人員" (both unnamed)
            var out2 = "", last2 = s.startIndex
            for m in coordPair.matches(in: s, range: NSRange(s.startIndex..., in: s)) {
                guard let r = Range(m.range, in: s), let g1 = Range(m.range(at: 1), in: s),
                      let g2 = Range(m.range(at: 2), in: s), let n1 = Int(s[g1]), let n2 = Int(s[g2]) else { continue }
                let id1 = n1 - 1, id2 = n2 - 1
                out2 += s[last2..<r.lowerBound]; last2 = r.upperBound
                if !knownId(id1) || !knownId(id2) || named(id1) != nil || named(id2) != nil || isFalsePositive(s, r.lowerBound, r.upperBound) {
                    out2 += s[r]
                } else {
                    if out2.hasSuffix(" "), out2.count >= 2, han(out2[out2.index(out2.endIndex, offsetBy: -2)]) { out2.removeLast() }
                    out2 += "與會人員"
                }
            }
            s = out2 + s[last2...]
        }
        // 3. Remaining single S\d+ tags
        var out = "", last = s.startIndex
        for m in neutralRef.matches(in: s, range: NSRange(s.startIndex..., in: s)) {
            guard let r = Range(m.range, in: s), let g = Range(m.range(at: 1), in: s), let n = Int(s[g]) else { continue }
            let id = n - 1
            if !knownId(id) || isFalsePositive(s, r.lowerBound, r.upperBound) {
                out += s[last..<r.upperBound]; last = r.upperBound; continue
            }
            if let userName = named(id) {
                out += s[last..<r.lowerBound]; last = r.upperBound
                if out.hasSuffix(" "), out.count >= 2, han(out[out.index(out.endIndex, offsetBy: -2)]), let f = userName.first, han(f) { out.removeLast() }
                out += wrap(userName)
                if let l = userName.last, l.isLetter || l.isNumber, !han(l), r.upperBound < s.endIndex, han(s[r.upperBound]) { out += " " }
                continue
            }
            out += s[last..<r.lowerBound]
            if !chinese {
                out += "a participant"; last = r.upperBound; continue
            }
            var after = r.upperBound
            while after < s.endIndex && (s[after] == " " || s[after] == "\u{3000}") { after = s.index(after: after) }
            let rest = s[after...]
            let lbl = actionCues.contains(where: { rest.hasPrefix($0) }) ? "一位與會者" : "與會者"
            if out.hasSuffix(" "), out.count >= 2, han(out[out.index(out.endIndex, offsetBy: -2)]) { out.removeLast() }
            out += lbl
            last = (after > r.upperBound && after < s.endIndex && han(s[after])) ? after : r.upperBound
        }
        return out + s[last...]
    }
}

/// The live screen's speaker names — Android's `SessionState.speakerNames` while a run is going. Keyed by speaker id
/// and read by each row as it renders, so a name confirmed mid-run is on every line of that speaker in the same frame,
/// and clearing one puts "Speaker n" back at once. A blank entry is a name the user cleared: it keeps the clear from
/// being refilled by the names a re-run carries (Android drops the key: `s.speakerNames - speaker`).
enum LiveNames {
    /// A row's label (Android speakerLabel): the confirmed name, else the numbered default.
    static func label(_ names: [Int: SpeakerLink], _ spk: Int, numbered: (Int) -> String) -> String {
        guard let n = names[spk]?.name.trimmingCharacters(in: .whitespacesAndNewlines), !n.isEmpty else { return numbered(spk) }
        return n
    }
    /// Confirm `link` for `spk` (Android linkSpeaker / commitSpeakerName); a blank or nil link records a clear.
    static func setting(_ names: [Int: SpeakerLink], _ spk: Int, _ link: SpeakerLink?) -> [Int: SpeakerLink] {
        var n = names
        let t = link?.name.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        n[spk] = t.isEmpty ? SpeakerLink(name: "") : SpeakerLink(name: t, person: link?.person)
        return n
    }
    /// Back to "Speaker n" (Android clearSpeakerName); the person stays in the directory.
    static func cleared(_ names: [Int: SpeakerLink], _ spk: Int) -> [Int: SpeakerLink] { setting(names, spk, nil) }
    /// Merge one speaker into another (Android SpeakerEdits.merge: `names - from`): its lines move, its name goes with
    /// the id that is gone. The target keeps its own label, numbered when it has none — as in the finished meeting.
    static func merging(_ names: [Int: SpeakerLink], from: Int, into: Int) -> [Int: SpeakerLink] {
        guard from != into else { return names }
        var n = names
        n[from] = nil
        return n
    }
    /// The names as they are stored: a session file keeps no empty names, no cleared speakers.
    static func stored(_ names: [Int: SpeakerLink]) -> [Int: SpeakerLink] {
        names.filter { !$0.value.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    }
    /// What the run saves over `base` (the names the meeting had, or the ones a re-run carried): the live screen's
    /// choices win and its clears stay cleared (Android: the screen's own names are what persists after a run).
    static func overlaid(_ base: [Int: SpeakerLink], _ live: [Int: SpeakerLink]) -> [Int: SpeakerLink] {
        var n = base
        for (k, l) in live {
            let t = l.name.trimmingCharacters(in: .whitespacesAndNewlines)
            if t.isEmpty { n[k] = nil } else { n[k] = SpeakerLink(name: t, person: l.person) }
        }
        return n
    }
    /// A speaker left without lines loses its name (Android dropName).
    static func kept(_ names: [Int: SpeakerLink], _ lines: [Utterance]) -> [Int: SpeakerLink] {
        let ids = Set(lines.map(\.speaker))
        return names.filter { ids.contains($0.key) && !$0.value.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    }
}
