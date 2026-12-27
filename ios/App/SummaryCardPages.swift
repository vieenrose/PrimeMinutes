import CoreText
import Foundation
import ImageIO
import UniformTypeIdentifiers

/// The pictures of one summary card (#102), most often one. Messaging apps shrink a very tall picture until it cannot be read,
/// so a longer card goes on in the next one, cut between two lines: no line is lost or repeated. CoreText only, for the host
/// tests. Laid out once; each picture is drawn on demand, on any thread, so none but the one in use is in memory.
struct SummaryCardPages: @unchecked Sendable {   // CTLine and CGColor are immutable
    /// In points. A picture is 1080 px wide and at most 2400 px high, as on Android.
    static let width = 360.0, maxHeight = 800.0, scale = 3.0
    static let margin = 24.0, gap = 14.0, spacing = 6.0, noticeGap = 2.0, titleLines = 3
    static var inner: Double { width - 2 * margin }

    struct Line { let ct: CTLine, ascent, height: Double, range: NSRange }
    struct Page {
        /// Lines of the paragraph, then of the times.
        let body, times: Range<Int>
        let height: Double
    }
    let id = UUID()
    let title, body, times: [Line]
    let pages: [Page]
    private let feet: [Line], caution: [Line], notice: String, text: NSAttributedString, marks: NSAttributedString, name: NSAttributedString
    private let paper, rule: CGColor

    init(title: NSAttributedString, text: NSAttributedString, times marks: NSAttributedString, name: NSAttributedString, notice: NSAttributedString, paper: CGColor, rule: CGColor) {
        self.text = text; self.marks = marks; self.name = name; self.paper = paper; self.rule = rule
        let caution = Self.lines(notice)   // on every picture: each can be sent on alone
        self.caution = caution; self.notice = notice.string
        let head = Self.lines(title, atMost: Self.titleLines), body = Self.lines(text), times = Self.lines(marks)
        self.title = head; self.body = body; self.times = times
        // The numbers in the footer never make it taller.
        let foot = Self.lines(name, atMost: 1).first?.height ?? 0
        let fixed = 2 * Self.margin + Self.tall(head) + (head.isEmpty ? 0 : Self.gap) + 2 * Self.gap + 1 + foot + (caution.isEmpty ? 0 : Self.noticeGap + Self.tall(caution))
        let room = Self.maxHeight - fixed
        var out: [Page] = [], b0 = 0, t0 = 0, used = 0.0
        func close(_ b: Int, _ t: Int) { out.append(Page(body: b0..<b, times: t0..<t, height: fixed + used)); b0 = b; t0 = t; used = 0 }
        for (i, l) in body.enumerated() {
            if used > 0, used + Self.spacing + l.height > room { close(i, 0) }
            used += (used > 0 ? Self.spacing : 0) + l.height
        }
        for (i, l) in times.enumerated() {
            let before = used == 0 ? 0 : i == 0 ? Self.gap : Self.spacing
            if used > 0, used + before + l.height > room { close(body.count, i); used = l.height } else { used += before + l.height }
        }
        close(body.count, times.count)
        pages = out
        let count = out.count
        feet = out.indices.compactMap { Self.lines(Self.foot(name, $0, of: count), atMost: 1).first }
    }

    private static func foot(_ name: NSAttributedString, _ i: Int, of n: Int) -> NSAttributedString {
        guard n > 1 else { return name }
        let s = NSMutableAttributedString(attributedString: name)
        s.replaceCharacters(in: NSRange(location: s.length, length: 0), with: "  ·  \(i + 1)/\(n)")
        return s
    }
    private static func tall(_ ls: [Line]) -> Double { ls.reduce(0) { $0 + $1.height } + spacing * Double(max(0, ls.count - 1)) }

    /// `s` set in lines of the card's width. `atMost`: the last line allowed ends in "…" when more follows.
    static func lines(_ s: NSAttributedString, atMost: Int = .max) -> [Line] {
        let setter = CTTypesetterCreateWithAttributedString(s), n = s.length
        var out: [Line] = [], at = 0
        while at < n, out.count < atMost {
            var len = max(1, CTTypesetterSuggestLineBreak(setter, at, inner)), ct = CTTypesetterCreateLine(setter, CFRange(location: at, length: len))
            if out.count == atMost - 1, at + len < n {
                len = n - at
                let dots = CTLineCreateWithAttributedString(NSAttributedString(string: "…", attributes: s.attributes(at: at, effectiveRange: nil)))
                ct = CTLineCreateTruncatedLine(CTTypesetterCreateLine(setter, CFRange(location: at, length: len)), inner, .end, dots) ?? ct
            }
            var up: CGFloat = 0, down: CGFloat = 0, lead: CGFloat = 0
            CTLineGetTypographicBounds(ct, &up, &down, &lead)
            out.append(Line(ct: ct, ascent: up, height: (up + down + lead).rounded(.up), range: NSRange(location: at, length: len)))
            at += len
        }
        return out
    }

    /// The words on picture `i`, for VoiceOver; the title is read once, on the first.
    func spoken(_ i: Int, title: String) -> String {
        func part(_ s: NSAttributedString, _ ls: ArraySlice<Line>) -> String {
            guard let a = ls.first?.range, let b = ls.last?.range else { return "" }
            return (s.string as NSString).substring(with: NSRange(location: a.location, length: b.upperBound - a.location)).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let p = pages[i]
        return [i == 0 ? title : "", part(text, body[p.body]), part(marks, times[p.times]), Self.foot(name, i, of: pages.count).string, notice]
            .filter { !$0.isEmpty }.joined(separator: "\n")
    }

    /// Picture `i`. The preview asks for a smaller `scale` than what is sent, from the same lines.
    func image(_ i: Int, scale k: Double = Self.scale) -> CGImage? {
        let p = pages[i], h = Int((p.height * k).rounded())
        guard let ctx = CGContext(data: nil, width: Int((Self.width * k).rounded()), height: h, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        ctx.setFillColor(paper); ctx.fill(CGRect(x: 0, y: 0, width: ctx.width, height: h))
        ctx.scaleBy(x: k, y: k)
        var y = Double(h) / k - Self.margin   // CoreGraphics counts from the bottom
        func draw(_ ls: ArraySlice<Line>) {
            for (n, l) in ls.enumerated() {
                if n > 0 { y -= Self.spacing }
                ctx.textPosition = CGPoint(x: Self.margin, y: y - l.ascent)
                CTLineDraw(l.ct, ctx)
                y -= l.height
            }
        }
        if !title.isEmpty { draw(title[...]); y -= Self.gap }
        draw(body[p.body])
        if !p.body.isEmpty, !p.times.isEmpty { y -= Self.gap }
        draw(times[p.times])
        y -= Self.gap + 1
        ctx.setFillColor(rule); ctx.fill(CGRect(x: Self.margin, y: y, width: Self.inner, height: 1))
        y -= Self.gap
        draw(feet[i...i])
        y -= Self.noticeGap
        draw(caution[...])
        return ctx.makeImage()
    }

    #if os(iOS)
    private static let writing: Data.WritingOptions = [.atomic, .completeFileProtection]
    #else
    private static let writing: Data.WritingOptions = .atomic   // the host tests: a Mac has no such protection
    #endif
    /// Writes every picture into `dir`, emptied first: drawn, encoded and let go one at a time. The names say nothing of the
    /// meeting. Off the main thread; a cancelled task leaves no file.
    func write(to dir: URL) async throws -> [URL] {
        let fm = FileManager.default
        try? fm.removeItem(at: dir)
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        do {
            return try pages.indices.map { i in
                try Task.checkCancellation()
                return try autoreleasepool {
                    let data = NSMutableData()
                    guard let image = image(i), let to = CGImageDestinationCreateWithData(data, UTType.png.identifier as CFString, 1, nil) else { throw CocoaError(.fileWriteUnknown) }
                    CGImageDestinationAddImage(to, image, nil)
                    guard CGImageDestinationFinalize(to) else { throw CocoaError(.fileWriteUnknown) }
                    let url = dir.appendingPathComponent(pages.count > 1 ? "Prime Minutes \(i + 1).png" : "Prime Minutes.png")
                    try (data as Data).write(to: url, options: Self.writing)
                    return url
                }
            }
        } catch { try? fm.removeItem(at: dir); throw error }
    }
}
