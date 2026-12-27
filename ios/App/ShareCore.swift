import Foundation

/// Share v2 (docs: one "Share" entry, pick WHAT then WHERE): the decisions behind the sheet, without UI so the host
/// tests check them. WHAT = the whole session (.pmin), the PDF (± the audio as a separate .m4a), or the audio alone.
enum ShareWhat: String, CaseIterable, Identifiable {
    case session, pdf, audio
    var id: String { rawValue }
}

/// WHERE the files go: AirDrop (nearby), e-mail with the files attached, or the system share sheet (other apps).
enum ShareWhere: String, CaseIterable { case nearby, mail, other }

enum ShareCore {
    /// Above this the audio switch of the PDF option starts off (the size is shown either way).
    static let largeAudio: Int64 = 25_000_000
    /// Mail servers commonly refuse messages over ~20–25 MB: above this the mail row warns.
    static let mailLimit: Int64 = 20_000_000

    /// Summary text that leaves as text (copied): it says itself that AI wrote it.
    static func withNotice(_ text: String, _ notice: String) -> String { text.trimmingCharacters(in: .whitespacesAndNewlines) + "\n\n" + notice }

    /// What the meeting can give: the session needs audio and a transcript, the PDF a transcript, the audio a file.
    static func available(hasLines: Bool, hasAudio: Bool) -> [ShareWhat] {
        ShareWhat.allCases.filter { w in
            switch w { case .session: return hasAudio && hasLines; case .pdf: return hasLines; case .audio: return hasAudio }
        }
    }

    /// The preselected option: a recorded (or received) meeting → the whole session; an online-source meeting (podcast)
    /// → the PDF without audio (the session and the audio carry someone else's recording and need an explicit choice).
    static func defaultWhat(online: Bool, hasLines: Bool, hasAudio: Bool) -> ShareWhat? {
        let a = available(hasLines: hasLines, hasAudio: hasAudio)
        let order: [ShareWhat] = online ? [.pdf, .session, .audio] : [.session, .pdf, .audio]
        return order.first { a.contains($0) }
    }

    /// The PDF's "attach the recording" switch starts on only for an own recording of a reasonable size.
    static func defaultAttachAudio(online: Bool, audioBytes: Int64) -> Bool { !online && audioBytes > 0 && audioBytes <= largeAudio }

    /// Whether the choice carries the recording.
    static func carriesAudio(_ w: ShareWhat, attachAudio: Bool) -> Bool { w != .pdf || attachAudio }

    enum Hint: Equatable { case none, voices, copyright }
    /// The hint under the options: a recording's voices are the participants' own; an online source's audio is
    /// someone else's work.
    static func hint(_ w: ShareWhat, attachAudio: Bool, online: Bool) -> Hint {
        guard carriesAudio(w, attachAudio: attachAudio) else { return .none }
        return online ? .copyright : .voices
    }

    /// The size of the .m4a the share writes: an AAC source is copied as is; anything else (the recorder's WAV,
    /// MP3…) is re-encoded by AVAssetExportPresetAppleM4A at about `aacBytesPerSecond`.
    static let aacBytesPerSecond: Double = 8_000
    static func audioEstimate(sourceBytes: Int64, sourceExtension: String, seconds: Double) -> Int64 {
        if ["m4a", "aac", "mp4", "pmin"].contains(sourceExtension.lowercased()) { return sourceBytes }
        let enc = Int64(max(0, seconds) * aacBytesPerSecond)
        return sourceBytes > 0 ? min(sourceBytes, max(enc, 1)) : enc
    }
    /// The .pmin: the encoded audio plus the manifest (the transcript, as JSON, about 3× its text).
    static func sessionEstimate(audio: Int64, textChars: Int) -> Int64 { audio + Int64(textChars * 3) + 4_096 }

    /// The bytes of a choice (the PDF's own size is known once rendered; `pdf` is 0 until then).
    static func total(_ w: ShareWhat, attachAudio: Bool, session: Int64, pdf: Int64, audio: Int64) -> Int64 {
        switch w { case .session: return session; case .pdf: return pdf + (attachAudio ? audio : 0); case .audio: return audio }
    }

    private static let windowsReservedNames: Set<String> = [
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    ]

    /// The shared files' base name: `2026-10-29 Weekly sync`, characters Files / mail / FAT / APFS refuse replaced,
    /// at most 60 title characters and 180 UTF-8 bytes total; no title → `2026-10-29 Prime Minutes`.
    static func fileBase(title: String, date: Date?, timeZone: TimeZone = .current) -> String {
        let normalized = title.precomposedStringWithCanonicalMapping
        let illegal: Set<Character> = Set("/\\:*?\"<>|;\u{FF1A}\u{FF1B}\u{FF1F}\u{FF0F}\u{FF3C}\u{FF0A}\u{FF02}\u{FF1C}\u{FF1E}\u{FF5C}\n\r\t")
        var t = ""
        t.reserveCapacity(normalized.count)
        for ch in normalized {
            let isControlOrFormat = ch.unicodeScalars.contains {
                CharacterSet.controlCharacters.contains($0)
                    || $0.value == 0x0085 || $0.value == 0x2028 || $0.value == 0x2029
                    || $0.properties.generalCategory == .format
            }
            t.append((illegal.contains(ch) || isControlOrFormat) ? " " : ch)
        }
        t = t.replacingOccurrences(of: #"\.{2,}"#, with: " ", options: .regularExpression)
            .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
            .trimmingCharacters(in: CharacterSet(charactersIn: " ."))

        func hasAlnum(_ s: String) -> Bool {
            s.unicodeScalars.contains { CharacterSet.alphanumerics.contains($0) }
        }
        func isWindowsReserved(_ s: String) -> Bool {
            let stem = s.split(separator: ".", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? s
            return windowsReservedNames.contains(stem.trimmingCharacters(in: .whitespaces).uppercased())
        }

        if t.isEmpty || !hasAlnum(t) { t = "Prime Minutes" }
        if isWindowsReserved(t) { t = "_\(t)" }

        let prefix: String
        if let date {
            var c = Calendar(identifier: .gregorian); c.timeZone = timeZone
            let d = c.dateComponents([.year, .month, .day], from: date)
            prefix = String(format: "%04d-%02d-%02d ", d.year ?? 0, d.month ?? 0, d.day ?? 0)
        } else {
            prefix = ""
        }

        let maxBytes = max(1, 180 - prefix.utf8.count)
        var clipped = ""
        var byteCount = 0
        var charCount = 0
        for ch in t {
            let chBytes = String(ch).utf8.count
            if charCount >= 60 || byteCount + chBytes > maxBytes { break }
            clipped.append(ch)
            byteCount += chBytes
            charCount += 1
        }
        clipped = clipped.trimmingCharacters(in: CharacterSet(charactersIn: " ."))
        if clipped.isEmpty || !hasAlnum(clipped) { clipped = "Prime Minutes" }
        if prefix.isEmpty && isWindowsReserved(clipped) {
            let guarded = "_" + clipped
            if guarded.count <= 60 && guarded.utf8.count <= maxBytes {
                clipped = guarded
            } else {
                clipped = "Prime Minutes"
            }
        }
        return prefix + clipped
    }

    // MARK: PDF internal links

    /// `m:ss` / `h:mm:ss` → seconds.
    static func seconds(_ t: String) -> Int { t.split(separator: ":").reduce(0) { $0 * 60 + (Int($1) ?? 0) } }
    /// The transcript turn a cite at `sec` jumps to: the last one starting at or before it (else the first).
    static func target(_ sec: Int, _ starts: [Int]) -> Int? {
        guard !starts.isEmpty else { return nil }
        var best = 0
        for (i, s) in starts.enumerated() where s <= sec { best = i }
        return best
    }
    /// A transcript turn's PDF destination name (one per start second).
    static func turnDest(_ sec: Int) -> String { "t-\(sec)" }
    static let summaryDest = "summary"
    /// Where a turn's "↑" goes back to: the first cite that points at it (`c-<n>`), else the summary's heading.
    static func backDest(turnSec: Int, citeTargets: [(cite: Int, turnSec: Int)]) -> String {
        citeTargets.first { $0.turnSec == turnSec }.map { "c-\($0.cite)" } ?? summaryDest
    }
    /// The times inside a cite (`[0:15, 1:02]` → ["0:15", "1:02"]).
    static func citeTimes(_ inner: String) -> [String] {
        let re = try! NSRegularExpression(pattern: #"\d+:\d{2}(?::\d{2})?"#), ns = inner as NSString
        return re.matches(in: inner, range: NSRange(location: 0, length: ns.length)).map { ns.substring(with: $0.range) }
    }
}
