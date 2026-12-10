import Foundation
import Compression

/// Android-compatible Prime Minutes session container (.m4a): audio + `moov.udta.meta.ilst` carrying a freeform
/// `----` atom (mean=studio.primeminutes, name=PRIMEMINUTES) with base64(gzip(JSON)), plus ©nam / ©cmt / ©lyr for ordinary players.
enum SessionFile {
    static let mean = "studio.primeminutes", field = "PRIMEMINUTES"
    // Files written before the rename to Prime Minutes carry the old tag; they are still read.
    static let LEGACY_MEAN = "studio.voxsum", LEGACY_FIELD = "VOXSUM"
    /// A shared meeting travels as `<title>.pmin` (an MPEG-4 file, UTI tw.com.pesi.primeminutes.session,
    /// owned by the app in Info.plist) so AirDrop / Files route it here, not to an audio player. Older .m4a still open.
    static let shareExtension = "pmin"
    /// The extension a handed-over file is stored under in the audio directory: AVFoundation needs .m4a for ours.
    static func storedExtension(_ ext: String) -> String {
        let e = ext.lowercased()
        return e.isEmpty || e == shareExtension ? "m4a" : ext
    }
    static let maxJSON = 16 << 20, maxBlob = 32 << 20

    // MARK: manifest
    struct Manifest: Codable {
        struct SN: Codable { var name: String; var confidence: String?; var reason: String?; var person: String? = nil }   // person: the people directory id (Android SpeakerName.person)
        struct U: Codable { var index: Int?; var start: Double; var end: Double; var text: String; var speaker: Int?; var token_times: [Double]? }
        var primeminutes_version: Int? = SessionFile.schemaMajor   // optional: a file from before the rename carries the old key
        var title: String?, summary: String?, action_items: String?, notes: String?
        var asr_model: String?, asr_backend: String?, llm_model: String?
        var speaker_names: [String: SN]?
        var utterances: [U]?
        var title_user_set: Bool?   // the user typed the title: a re-import keeps it from later runs (TitleEdit)
        // v2 (SessionShare): the meeting's identity across devices, when it took place (ISO-8601 UTC), the sender's script.
        var session_id: String?, created_at: String?, script: String?
        /// What the user hand-edited (Android UserEdits, iOS summaryUserSet / linesUserEdited): a received meeting keeps
        /// its re-run protection.
        struct UE: Codable, Equatable { var summary: Bool?; var lines: Bool? }
        var user_edited: UE?
    }

    // MARK: gzip (Apple's COMPRESSION_ZLIB is raw deflate)
    private static let crcTable: [UInt32] = (0..<256).map { n in (0..<8).reduce(UInt32(n)) { c, _ in c & 1 != 0 ? 0xEDB88320 ^ (c >> 1) : c >> 1 } }
    private static func crc32(_ d: Data) -> UInt32 { ~d.reduce(~UInt32(0)) { crcTable[Int(($0 ^ UInt32($1)) & 0xFF)] ^ ($0 >> 8) } }

    static func gzip(_ d: Data) -> Data? {
        var out = Data([0x1f, 0x8b, 8, 0, 0, 0, 0, 0, 0, 0xff])
        let cap = d.count + d.count / 8 + 1024
        var buf = [UInt8](repeating: 0, count: cap)
        let n = d.withUnsafeBytes { src in compression_encode_buffer(&buf, cap, src.bindMemory(to: UInt8.self).baseAddress!, d.count, nil, COMPRESSION_ZLIB) }
        guard n > 0 else { return nil }
        out.append(contentsOf: buf[0..<n])
        var c = crc32(d).littleEndian, sz = UInt32(truncatingIfNeeded: d.count).littleEndian
        out.append(Data(bytes: &c, count: 4)); out.append(Data(bytes: &sz, count: 4))
        return out
    }

    /// Bounded gunzip: nil when malformed or larger than `maxJSON`.
    static func gunzip(_ d: Data) -> Data? {
        let b = [UInt8](d)
        guard b.count > 18, b[0] == 0x1f, b[1] == 0x8b, b[2] == 8 else { return nil }
        var p = 10; let flg = b[3]
        if flg & 4 != 0 { guard p + 2 <= b.count else { return nil }; p += 2 + Int(b[p]) + Int(b[p + 1]) << 8 }
        for bit in [8, 16] as [UInt8] where flg & bit != 0 { while p < b.count && b[p] != 0 { p += 1 }; p += 1 }
        if flg & 2 != 0 { p += 2 }
        guard p < b.count - 8 else { return nil }
        var out = [UInt8](repeating: 0, count: maxJSON)
        let n = b[p..<(b.count - 8)].withUnsafeBufferPointer { compression_decode_buffer(&out, maxJSON, $0.baseAddress!, $0.count, nil, COMPRESSION_ZLIB) }
        guard n > 0, n < maxJSON else { return nil }
        return Data(out[0..<n])
    }

    // MARK: MP4 boxes
    private static func u32(_ d: Data, _ o: Int) -> Int { d[o..<o + 4].reduce(0) { $0 << 8 | Int($1) } }
    private static func be32(_ v: Int) -> [UInt8] { [UInt8(v >> 24 & 255), UInt8(v >> 16 & 255), UInt8(v >> 8 & 255), UInt8(v & 255)] }
    private static func box(_ t: [UInt8], _ payload: Data) -> Data { Data(be32(payload.count + 8) + t) + payload }
    private static func box(_ t: String, _ payload: Data) -> Data { box(Array(t.utf8), payload) }
    private static let A9: UInt8 = 0xA9
    private static func dataBox(_ s: Data, type: Int = 1) -> Data { box("data", Data(be32(type) + be32(0)) + s) }
    private static func text(_ t: [UInt8], _ s: String) -> Data { box(t, dataBox(Data(s.utf8))) }

    /// (type, content range) for each child box of `d[range]`.
    private static func children(_ d: Data, _ r: Range<Int>) -> [(String, Range<Int>, Range<Int>)] {
        var o = r.lowerBound, out: [(String, Range<Int>, Range<Int>)] = []
        while o + 8 <= r.upperBound {
            var sz = u32(d, o); var hdr = 8
            if sz == 1 { guard o + 16 <= r.upperBound else { break }; sz = u32(d, o + 12); hdr = 16 }   // 64-bit size (low word; moov never exceeds 4 GB)
            if sz == 0 { sz = r.upperBound - o }
            guard sz >= hdr, sz <= r.upperBound - o else { break }   // subtraction: o + sz cannot wrap
            let t = String(decoding: d[o + 4..<o + 8], as: UTF8.self)
            out.append((t == "\u{FFFD}" ? "?" : t, o..<o + sz, o + hdr..<o + sz)); o += sz
        }
        return out
    }
    /// Adds `delta` to every chunk offset (stco 32-bit, co64 64-bit) under `r`. False when a table is truncated, a chunk
    /// offset would leave its field (stco: 0…UInt32.max, co64: 0…UInt64.max) or the nesting is not a real moov: the caller
    /// writes nothing then, since offsets left unshifted would point into the wrong bytes.
    private static func shift(_ d: inout Data, _ r: Range<Int>, by delta: Int, depth: Int = 0) -> Bool {
        guard depth < 8 else { return false }   // moov > trak > mdia > minf > stbl is 5 deep
        for (t, _, c) in children(d, r) {
            switch t {
            case "trak", "mdia", "minf", "stbl": guard shift(&d, c, by: delta, depth: depth + 1) else { return false }
            case "stco":
                guard c.count >= 8 else { return false }
                let n = u32(d, c.lowerBound + 4); guard n <= (c.count - 8) / 4 else { return false }   // a count past the box would read out of range
                for i in 0..<n {
                    let o = c.lowerBound + 8 + i * 4, v = u32(d, o) + delta
                    guard v >= 0, v <= Int(UInt32.max) else { return false }   // be32 would wrap modulo 2^32
                    d.replaceSubrange(o..<o + 4, with: be32(v))
                }
            case "co64":
                guard c.count >= 8 else { return false }
                let n = u32(d, c.lowerBound + 4); guard n <= (c.count - 8) / 8 else { return false }
                let mag = UInt64(delta.magnitude)
                for i in 0..<n {
                    let o = c.lowerBound + 8 + i * 8; var u: UInt64 = 0; for k in 0..<8 { u = u << 8 | UInt64(d[o + k]) }
                    let v: UInt64
                    if delta >= 0 { guard u <= UInt64.max - mag else { return false }; v = u + mag } else { guard u >= mag else { return false }; v = u - mag }
                    d.replaceSubrange(o..<o + 8, with: (0..<8).map { UInt8(v >> UInt64(56 - 8 * $0) & 255) })
                }
            default: break
            }
        }
        return true
    }

    /// Largest ftyp / moov read into memory (Android Mp4Tags: 64 MB): the tables of a multi-hour recording are far smaller.
    static let maxMoov = 64 << 20

    /// Copy `src` (m4a) to `dest` as ftyp + moov(+udta) + mdat with the session tags injected. False on any structural surprise.
    /// `cover` (JPEG or PNG bytes) becomes the `covr` atom so ordinary players show it; nil keeps the one `src` already has.
    static func write(src: URL, dest: URL, title: String, summary: String, lrc: String, blob: String, tag: (String, String) = (mean, field), cover: Data? = nil) -> Bool {
        guard let rh = try? FileHandle(forReadingFrom: src) else { return false }
        defer { try? rh.close() }
        guard let size = try? rh.seekToEnd() else { return false }
        var ftyp: Data?, moov: Data?, mdat: (off: UInt64, len: UInt64)?
        var o: UInt64 = 0
        while size >= 8, o <= size - 8 {   // subtraction, never o + len: a 64-bit size field near UInt64.max would wrap
            try? rh.seek(toOffset: o)
            guard let h = try? rh.read(upToCount: 16), h.count >= 8 else { return false }
            var len = UInt64(u32(h, 0)); var hdr: UInt64 = 8
            if len == 1 { guard h.count == 16 else { return false }; len = h[8..<16].reduce(0) { $0 << 8 | UInt64($1) }; hdr = 16 }
            if len == 0 { len = size - o }
            guard len >= hdr, len <= size - o else { return false }
            let t = String(decoding: h[4..<8], as: UTF8.self)
            if t == "ftyp" || t == "moov" {
                guard len <= UInt64(maxMoov) else { return false }
                try? rh.seek(toOffset: o)
                guard let d = try? rh.read(upToCount: Int(len)), d.count == Int(len) else { return false }
                if t == "ftyp" { ftyp = d } else { moov = d }
            } else if t == "mdat" { mdat = (o, len) }
            o += len
        }
        guard let ftyp, let moov, let mdat else { return false }

        // Dropped from moov: the old udta (rebuilt below) and a moov-level `meta`. Android's MediaMuxer writes a QuickTime
        // `mdta` meta there that is not a FullBox; strict tag readers (AVFoundation, TagLib, mutagen) misparse it and
        // stop before our udta.meta.ilst, so players would show no title or cover.
        var kept = Data(), oldCover: Data?
        for (t, r, c) in children(moov, 8..<moov.count) {
            if t == "udta" { if cover == nil, oldCover == nil { oldCover = coverAtom(in: moov, udta: c) } }   // the first udta that has a cover (readCover's rule)
            else if t != "meta" { kept += moov[r] }
        }
        let hdlr = box("hdlr", Data(be32(0) + be32(0) + Array("mdir".utf8) + Array("appl".utf8) + [UInt8](repeating: 0, count: 9)))
        let free = box("----", box("mean", Data(be32(0) + Array(tag.0.utf8))) + box("name", Data(be32(0) + Array(tag.1.utf8))) + dataBox(Data(blob.utf8)))
        var ilst = free + text([A9, 0x6e, 0x61, 0x6d], title) + text([A9, 0x63, 0x6d, 0x74], summary)
        if !lrc.isEmpty { ilst += text([A9, 0x6c, 0x79, 0x72], lrc) }
        if let cover { ilst += box("covr", dataBox(cover, type: coverType(cover))) } else if let oldCover { ilst += oldCover }
        let udta = box("udta", box("meta", Data(be32(0)) + hdlr + box("ilst", ilst)))
        var newMoov = box("moov", kept + udta)
        guard newMoov.count <= maxMoov else { return false }   // what we write must stay readable (moovBytes has the same cap)
        guard shift(&newMoov, 8..<newMoov.count, by: ftyp.count + newMoov.count - Int(mdat.off)) else { return false }

        FileManager.default.createFile(atPath: dest.path, contents: nil)
        guard let wh = try? FileHandle(forWritingTo: dest) else { return false }
        defer { try? wh.close() }
        wh.write(ftyp); wh.write(newMoov)
        try? rh.seek(toOffset: mdat.off)
        var left = mdat.len
        while left > 0 {
            guard let c = try? rh.read(upToCount: Int(min(left, 1 << 20))), !c.isEmpty else { return false }
            wh.write(c); left -= UInt64(c.count)
        }
        return true
    }

    // MARK: open
    /// The moov box of an MPEG-4 file (size bounded by `maxMoov`); nil for anything else, unreadable, or cut before the moov ends.
    private static func moovBytes(_ url: URL) -> Data? {
        guard let h = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? h.close() }
        guard let size = try? h.seekToEnd(), size >= 12 else { return nil }
        try? h.seek(toOffset: 0)
        guard let head = try? h.read(upToCount: 12), head.count == 12, String(decoding: head[4..<8], as: UTF8.self) == "ftyp" else { return nil }
        var o: UInt64 = 0
        while o <= size - 8 {   // size >= 12 here; subtraction so a huge 64-bit box size cannot wrap o + len
            try? h.seek(toOffset: o)
            guard let hd = try? h.read(upToCount: 16), hd.count >= 8 else { return nil }
            var len = UInt64(u32(hd, 0))
            if len == 1 { guard hd.count == 16 else { return nil }; len = hd[8..<16].reduce(0) { $0 << 8 | UInt64($1) } }
            if len == 0 { len = size - o }
            guard len >= 8, len <= size - o else { return nil }   // a box that runs past the end: the file was cut here
            if String(decoding: hd[4..<8], as: UTF8.self) == "moov" {
                guard len <= UInt64(maxMoov) else { return nil }
                try? h.seek(toOffset: o)
                guard let m = try? h.read(upToCount: Int(len)), m.count == Int(len) else { return nil }
                return m
            }
            o += len
        }
        return nil
    }

    /// The embedded manifest of an .m4a, or nil (plain audio / unreadable). A copy cut short after the moov (the tags
    /// are written before the audio) still reads: an interrupted transfer or copy recovers its session.
    static func read(_ url: URL) -> Manifest? { moovBytes(url).flatMap { blob(in: $0) } }

    /// The `covr` data type for `d`: 14 for PNG, 13 (JPEG) otherwise.
    static func coverType(_ d: Data) -> Int { d.starts(with: [0x89, 0x50, 0x4E, 0x47]) ? 14 : 13 }

    /// The ilst items (type, whole atom range, content range) of a `moov.udta.meta` (a FullBox: 4 bytes of version/flags first).
    private static func ilstItems(in moov: Data, udta c: Range<Int>) -> [(String, Range<Int>, Range<Int>)] {
        var out: [(String, Range<Int>, Range<Int>)] = []
        for (t2, _, c2) in children(moov, c) where t2 == "meta" && c2.count >= 4 {
            for (t3, _, c3) in children(moov, (c2.lowerBound + 4)..<c2.upperBound) where t3 == "ilst" { out += children(moov, c3) }
        }
        return out
    }
    private static func coverBytes(in moov: Data, _ c: Range<Int>) -> Data? {
        for (t, _, d) in children(moov, c) where t == "data" && d.count > 8 { return Data(moov[d.lowerBound + 8..<d.upperBound]) }
        return nil
    }
    /// The whole `covr` atom of a udta (carried over when a file is rewritten without a new cover), nil when there is none.
    private static func coverAtom(in moov: Data, udta c: Range<Int>) -> Data? {
        ilstItems(in: moov, udta: c).first { $0.0 == "covr" && coverBytes(in: moov, $0.2) != nil }.map { Data(moov[$0.1]) }
    }
    /// The embedded cover image (JPEG / PNG bytes) of an .m4a / .pmin; nil when it has none or is unreadable.
    static func readCover(_ url: URL) -> Data? {
        guard let moov = moovBytes(url) else { return nil }
        for (t, _, c) in children(moov, 8..<moov.count) where t == "udta" {
            for it in ilstItems(in: moov, udta: c) where it.0 == "covr" { if let b = coverBytes(in: moov, it.2) { return b } }
        }
        return nil
    }

    private static func blob(in moov: Data) -> Manifest? {
        for (t, _, c) in children(moov, 8..<moov.count) where t == "udta" {
            for (t2, _, c2) in children(moov, c) where t2 == "meta" && c2.count >= 4 {   // < 4: no FullBox header (hostile; the range below would trap)
                for (t3, _, c3) in children(moov, (c2.lowerBound + 4)..<c2.upperBound) where t3 == "ilst" {
                    for (t4, _, c4) in children(moov, c3) where t4 == "----" {
                        var mn = "", nm = "", val: Data?
                        for (t5, _, c5) in children(moov, c4) {
                            if t5 == "mean", c5.count > 4 { mn = String(decoding: moov[c5.lowerBound + 4..<c5.upperBound], as: UTF8.self) }
                            if t5 == "name", c5.count > 4 { nm = String(decoding: moov[c5.lowerBound + 4..<c5.upperBound], as: UTF8.self) }
                            if t5 == "data", c5.count > 8 { val = moov[c5.lowerBound + 8..<c5.upperBound] }
                        }
                        guard (mn == mean && nm == field) || (mn == LEGACY_MEAN && nm == LEGACY_FIELD), let val, val.count <= maxBlob,
                              let gz = Data(base64Encoded: val, options: .ignoreUnknownCharacters), let json = gunzip(gz) else { continue }
                        return try? JSONDecoder().decode(Manifest.self, from: json)
                    }
                }
            }
        }
        return nil
    }

    // MARK: sharing (manifest v2; Android SessionShare)
    /// The newest manifest major this app reads: a newer one (a newer app wrote it) imports as plain audio.
    static let schemaMajor = 2
    static func supported(_ m: Manifest) -> Bool { (m.primeminutes_version ?? 1) <= schemaMajor }

    /// The manifest as it leaves the device. The Codable struct IS the allowlist (an unknown field cannot be
    /// encoded); people links are dropped, speaker names stay as plain labels.
    static func forShare(_ m: Manifest, sessionId: String?, createdAt: Date?, script: String?, userEdited: Manifest.UE? = nil) -> Manifest {
        var o = m
        if let userEdited { o.user_edited = userEdited }
        o.primeminutes_version = schemaMajor
        o.speaker_names = m.speaker_names.map { $0.mapValues { var n = $0; n.person = nil; return n } }
        o.session_id = sessionId; o.created_at = createdAt.map(iso); o.script = script
        return o
    }
    static func iso(_ d: Date) -> String { let f = ISO8601DateFormatter(); f.formatOptions = [.withInternetDateTime]; return f.string(from: d) }
    static func parseIso(_ s: String?) -> Date? { s.flatMap { ISO8601DateFormatter().date(from: $0) } }

    /// The text in the receiver's script: `transcript` for what was said, `generated` for the rest (span-gated OpenCC).
    static func converted(_ m: Manifest, generated: (String) -> String, transcript: (String) -> String) -> Manifest {
        var o = m
        o.title = m.title.map(generated); o.summary = m.summary.map(generated)
        o.action_items = m.action_items.map(generated); o.notes = m.notes.map(generated)
        o.speaker_names = m.speaker_names.map { $0.mapValues { var n = $0; n.name = generated(n.name); return n } }
        o.utterances = m.utterances.map { $0.map { var u = $0; u.text = transcript(u.text); return u } }
        return o
    }

    /// gzip + base64, the PRIMEMINUTES value.
    static func blob(_ m: Manifest) -> String? {
        guard let json = try? JSONEncoder().encode(m), let gz = gzip(json) else { return nil }
        let b = gz.base64EncodedString(); return b.utf8.count <= maxBlob ? b : nil
    }
}
