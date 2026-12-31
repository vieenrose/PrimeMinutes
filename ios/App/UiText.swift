import Foundation

/// Display-only text rules (Foundation-only, so the tests compile them as they ship). Nothing here touches stored text.
enum UiText {
    /// `**bold**` as the model writes it → bold, the markers removed; citation links inside stay. A marker with no
    /// partner on its line (or around spaces only) stays as text.
    static func emphasized(_ s: AttributedString) -> AttributedString {
        var out = AttributedString(), rest = s[s.startIndex...]
        while let a = rest.range(of: "**") {
            if let b = rest[a.upperBound...].range(of: "**"), case let inner = rest[a.upperBound..<b.lowerBound],
               case let text = String(inner.characters), text.first?.isWhitespace == false, text.last?.isWhitespace == false, !text.contains("\n") {
                var bold = AttributedString(inner)
                bold.inlinePresentationIntent = .stronglyEmphasized
                out += AttributedString(rest[..<a.lowerBound]); out += bold
                rest = rest[b.upperBound...]
            } else {
                out += AttributedString(rest[..<a.upperBound]); rest = rest[a.upperBound...]
            }
        }
        out += AttributedString(rest)
        return out
    }
    /// "搬 家" → "搬家": a stray ASCII space the model leaves inside a Han compound.
    static func stripHanSpaces(_ s: String) -> String {
        s.replacingOccurrences(of: #"(?<=\p{Han}) +(?=\p{Han})"#, with: "", options: .regularExpression)
    }

    /// A heading the model cut after "的" ("搬遷時程與搬家公司的") loses it; words ending in 的 keep theirs.
    static func trimHeading(_ s: String) -> String {
        let t = s.trimmingCharacters(in: .whitespaces)
        guard t.count > 3, t.hasSuffix("的"), !["目的", "标的", "標的", "是的", "有的", "的的"].contains(where: t.hasSuffix) else { return s }
        return String(t.dropLast())
    }

    private static let cite = try! NSRegularExpression(pattern: #"[ \t\x{00A0}\x{2060}]*\[(\d+(?::\d{2}){1,2})\]"#)
    /// Within one paragraph, a citation that repeats the one just before it is dropped ("甲 [1:27]。乙 [1:27]。" → "甲 [1:27]。乙。").
    static func dedupCites(_ paragraph: String) -> String {
        let ns = paragraph as NSString
        var out = "", last = 0, previous: String?
        for m in cite.matches(in: paragraph, range: NSRange(location: 0, length: ns.length)) {
            let time = ns.substring(with: m.range(at: 1))
            if time == previous {
                out += ns.substring(with: NSRange(location: last, length: m.range.location - last))
                last = m.range.location + m.range.length
            }
            previous = time
        }
        return out + ns.substring(from: last)
    }

    static func hasHan(_ s: String) -> Bool { s.range(of: #"\p{Han}"#, options: .regularExpression) != nil }
    static func endsWithHan(_ s: String) -> Bool {
        guard let v = s.unicodeScalars.last?.value else { return false }
        return (0x3400...0x9FFF).contains(v) || (0x3000...0x303F).contains(v) || (0xFF00...0xFFEF).contains(v)
    }

    /// A meeting's date in the interface language (never the device's: an English UI must not read 2026年12月22日).
    static func dateTime(_ d: Date, locale: Locale, timeZone: TimeZone = .current) -> String {
        d.formatted(Date.FormatStyle(date: .abbreviated, time: .shortened, locale: locale, timeZone: timeZone))
    }
    static func date(_ d: Date, locale: Locale) -> String { d.formatted(Date.FormatStyle(date: .abbreviated, time: .omitted, locale: locale)) }
    static func time(_ d: Date, locale: Locale) -> String { d.formatted(Date.FormatStyle(date: .omitted, time: .shortened, locale: locale)) }

    /// More than 60 % of the letters are ASCII: the transcript is mostly English (the calm "summaries are Chinese" banner).
    static func mostlyEnglish<S: Sequence>(_ lines: S) -> Bool where S.Element == String {
        var ascii = 0, letters = 0
        for line in lines { for c in line.unicodeScalars where c.properties.isAlphabetic { letters += 1; if c.isASCII { ascii += 1 } } }
        return letters > 0 && Double(ascii) / Double(letters) > 0.6
    }
}
