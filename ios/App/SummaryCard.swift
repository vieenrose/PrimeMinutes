import Foundation

/// One summary paragraph shared as an image card (#102): how the summary is cut into paragraphs, and what the card says.
/// Foundation only, for the host tests; the drawing is in SummaryCardView.swift. Same layout as Android: title,
/// paragraph, time references, app name.
struct SummaryCard: Equatable, Identifiable {
    /// Speaker names resolved, as the screen shows them.
    let title: String
    /// The paragraph without its `[m:ss]` marks; still markdown.
    let text: String
    /// Those marks, in reading order, once each.
    let times: [String]
    var id: String { title + "\n" + text }

    /// Nil when the paragraph has nothing to read (only time marks).
    init?(title: String, paragraph: String) {
        let ns = paragraph as NSString
        var out = "", last = 0, times: [String] = []
        for m in Self.cite.matches(in: paragraph, range: NSRange(location: 0, length: ns.length)) {
            out += ns.substring(with: NSRange(location: last, length: m.range.location - last))
            last = m.range.location + m.range.length
            // "agreed.[0:06]The launch": the mark was all that kept the two words apart.
            if let next = ns.substring(from: last).first, next.isASCII, next.isLetter || next.isNumber, out.last?.isWhitespace == false { out += " " }
            for t in ns.substring(with: m.range(at: 1)).split(whereSeparator: { ",，、;；".contains($0) }) {
                let t = t.trimmingCharacters(in: .whitespaces)
                if !times.contains(t) { times.append(t) }
            }
        }
        out += ns.substring(from: last)
        text = out.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.contains(where: { $0.isLetter || $0.isNumber }) else { return nil }
        self.title = title.trimmingCharacters(in: .whitespacesAndNewlines)
        self.times = times
    }
    private static let cite = try! NSRegularExpression(pattern: #"[ \t\x{00A0}\x{2060}]*\[(\d+:\d{2}(?::\d{2})?(?:\s*[,，、;；]\s*\d+:\d{2}(?::\d{2})?)*)\]"#)

    var timesLine: String { times.joined(separator: " · ") }

    struct Paragraph: Equatable { var text: String; /** A blank line stands before it. */ var spaced: Bool }
    /// The summary's paragraphs, no text lost. A heading goes with what it introduces, a list with the line above it.
    static func paragraphs(_ summary: String) -> [Paragraph] {
        var out: [Paragraph] = [], blank = false, afterHeading = false
        for line in summary.components(separatedBy: .newlines) {
            guard !line.trimmingCharacters(in: .whitespaces).isEmpty else { blank = true; continue }
            let heading = line.range(of: #"^\s{0,3}#{1,6}\s"#, options: .regularExpression) != nil
            let item = line.range(of: #"^\s*([-*+•]|\d+[.)、])\s"#, options: .regularExpression) != nil
            if !out.isEmpty, !heading, afterHeading || (item && !blank) {
                out[out.count - 1].text += (blank ? "\n\n" : "\n") + line
            } else { out.append(Paragraph(text: line, spaced: blank && !out.isEmpty)) }
            blank = false; afterHeading = heading
        }
        return out
    }

    /// Pixels per point: 3, less only for a card so tall that its bitmap would not be reasonable. The card is never cut.
    static func scale(height: Double, maxPixels: Double = 24_000) -> Double { min(3, max(1, maxPixels / max(height, 1))) }
}
