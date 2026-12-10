import Foundation
import AVFoundation

/// E6 (hostile / truncated input) and cover-art round trips for the session container (SessionFileCore).
/// Host-only (Foundation): a truncated, cut-and-pasted or hand-crafted .m4a / .pmin must never crash the importer,
/// a copy cut after the moov (tags come before the audio) must still recover its session, and the `covr` atom
/// (title + cover in ordinary players, Android Mp4Tags) must survive write → read and a rewrite.
/// Android counterpart: PrimeMinutesSessionM4aTest / SessionCoverMp4Test / SessionRobustnessTest.
/// run: SessionRobustnessTests <golden_share dir>

@main struct SessionRobustnessTests {
    typealias M = SessionFile.Manifest
    static var fails = 0, n = 0
    static func ok(_ c: Bool, _ what: String) { n += 1; if !c { fails += 1; print("FAIL \(what)") } }

    static func be32(_ v: Int) -> [UInt8] { [UInt8(v >> 24 & 255), UInt8(v >> 16 & 255), UInt8(v >> 8 & 255), UInt8(v & 255)] }
    static func box(_ t: String, _ p: [UInt8]) -> [UInt8] { be32(p.count + 8) + Array(t.utf8) + p }
    /// (type, offset, length) of the top-level boxes of `d`.
    static func top(_ d: Data) -> [(String, Int, Int)] {
        var o = 0, out: [(String, Int, Int)] = []
        while o + 8 <= d.count {
            let l = d[o..<o + 4].reduce(0) { $0 << 8 | Int($1) }
            guard l >= 8, o + l <= d.count else { break }
            out.append((String(decoding: d[o + 4..<o + 8], as: UTF8.self), o, l)); o += l
        }
        return out
    }
    static func manifest() -> M {
        var m = M(); m.title = "預算會議"; m.summary = "討論了明年的預算與時程。"
        m.utterances = [.init(index: 0, start: 0, end: 0.5, text: "我們來討論預算。", speaker: 0, token_times: [0, 0.1, 0.2])]
        m.speaker_names = ["0": .init(name: "王小明", confidence: "user", reason: "")]
        return m
    }
    /// A minimal JPEG-looking cover (SOI … EOI): the container does not decode it, it carries the bytes.
    static let jpeg = Data([0xFF, 0xD8, 0xFF, 0xE0] + (0..<600).map { UInt8($0 * 7 & 255) } + [0xFF, 0xD9])
    static let png = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A] + (0..<300).map { UInt8($0 * 13 & 255) })

    /// The rewritten file must still decode as audio (chunk offsets point at the moved mdat): AVAudioFile opens it and has frames.
    static func plays(_ u: URL) -> Bool { (try? AVAudioFile(forReading: u)).map { $0.length > 0 } ?? false }
    /// Adds `by` to every stco entry of `d` (the moov grew in front of the mdat by that much).
    static func bumpStco(_ d: inout [UInt8], by: Int) {
        guard let at = (0..<d.count - 16).first(where: { d[$0] == 0x73 && d[$0 + 1] == 0x74 && d[$0 + 2] == 0x63 && d[$0 + 3] == 0x6F }) else { return }   // "stco"
        let n = Int(d[at + 8]) << 24 | Int(d[at + 9]) << 16 | Int(d[at + 10]) << 8 | Int(d[at + 11])
        for i in 0..<n { let o = at + 12 + i * 4; let v = (Int(d[o]) << 24 | Int(d[o + 1]) << 16 | Int(d[o + 2]) << 8 | Int(d[o + 3])) + by; d.replaceSubrange(o..<o + 4, with: be32(v)) }
    }

    static func main() {
        let dir = CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "golden_share"
        let tmp = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("pm-robust-\(getpid())", isDirectory: true)
        try? FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmp) }
        func t(_ n: String) -> URL { tmp.appendingPathComponent(n) }
        let tone = URL(fileURLWithPath: dir + "/tone.m4a")
        let blob = SessionFile.blob(manifest())!
        func write(_ src: URL, _ name: String, cover: Data? = nil, title: String = "預算會議") -> URL? {
            let d = t(name); try? FileManager.default.removeItem(at: d)
            return SessionFile.write(src: src, dest: d, title: title, summary: "s", lrc: "[00:00.00]x", blob: blob, cover: cover) ? d : nil
        }

        // ---- cover art -------------------------------------------------------------------------------------------
        guard let plain = write(tone, "plain.m4a"), let withJpeg = write(tone, "jpeg.m4a", cover: jpeg), let withPng = write(tone, "png.m4a", cover: png) else { print("FAIL write fixtures"); exit(1) }
        ok(plays(tone), "the source fixture decodes (AVAudioFile)")
        for (n, u) in [("plain", plain), ("jpeg", withJpeg), ("png", withPng)] { ok(plays(u), "\(n) rewrite still decodes (chunk offsets follow the mdat)") }
        ok(SessionFile.readCover(plain) == nil, "no cover when none given")
        ok(SessionFile.readCover(withJpeg) == jpeg, "jpeg cover round trip (\(SessionFile.readCover(withJpeg)?.count ?? -1) bytes)")
        ok(SessionFile.readCover(withPng) == png, "png cover round trip")
        ok(SessionFile.coverType(jpeg) == 13 && SessionFile.coverType(png) == 14, "covr data types 13 / 14")
        ok(SessionFile.read(withJpeg)?.title == "預算會議" && SessionFile.read(withJpeg)?.utterances?.first?.text == "我們來討論預算。", "manifest intact beside a cover")
        // the cover is a covr atom inside ilst, with Apple's data atom (type 13, locale 0)
        let raw = try! Data(contentsOf: withJpeg), covrAt = raw.range(of: Data("covr".utf8))!.lowerBound
        ok(raw[covrAt + 8..<covrAt + 12] == Data("data".utf8) && raw[covrAt + 12..<covrAt + 16] == Data(be32(13)), "covr > data type 13")
        // a rewrite without a new cover keeps the one the file has; a new cover replaces it; the manifest is replaced either way
        if let again = write(withJpeg, "again.m4a", title: "改名") {
            ok(SessionFile.readCover(again) == jpeg, "cover kept by a rewrite without one"); ok(plays(again), "again decodes")
            ok(SessionFile.read(again)?.title == "預算會議", "rewrite carries the new blob")
            ok(raw.range(of: Data("改名".utf8)) == nil && (try! Data(contentsOf: again)).range(of: Data("改名".utf8)) != nil, "rewrite carries the new ©nam")
        } else { ok(false, "rewrite of a covered file") }
        if let swapped = write(withJpeg, "swapped.m4a", cover: png) { ok(SessionFile.readCover(swapped) == png, "new cover replaces the old"); ok(plays(swapped), "swapped decodes") } else { ok(false, "rewrite with new cover") }
        // the container still plays: ftyp, moov, mdat, the mdat bytes untouched, chunk offsets shifted to the new mdat
        let a = try! Data(contentsOf: tone), b = raw
        let ta = top(a), tb = top(b)
        ok(tb.map { $0.0 } == ["ftyp", "moov", "mdat"], "layout ftyp, moov, mdat: \(tb.map { $0.0 })")
        if let ma = ta.first(where: { $0.0 == "mdat" }), let mb = tb.first(where: { $0.0 == "mdat" }) { ok(a[ma.1..<ma.1 + ma.2] == b[mb.1..<mb.1 + mb.2], "mdat copied byte for byte") }
        // Android's MediaMuxer writes a QuickTime mdta `meta` (not a FullBox) under moov: dropped, so strict readers reach our udta
        if let moovT = ta.first(where: { $0.0 == "moov" }) {
            let metaBox = box("meta", box("hdlr", [UInt8](repeating: 0, count: 33)))
            var moov = Array(a[moovT.1..<moovT.1 + moovT.2]); moov += metaBox
            var patched = Array(a[0..<moovT.1]) + box("moov", Array(moov[8...])) + Array(a[(moovT.1 + moovT.2)...])
            bumpStco(&patched, by: metaBox.count)   // the moov grew in front of the mdat: its chunk offsets move with it
            try! Data(patched).write(to: t("muxer.m4a"))
            ok(plays(t("muxer.m4a")), "the muxer-style source decodes")
            if let w = write(t("muxer.m4a"), "muxer_out.m4a", cover: jpeg) {
                let o = try! Data(contentsOf: w), mt = top(o).first { $0.0 == "moov" }!
                let moovBytes = o[mt.1..<mt.1 + mt.2]
                ok(plays(w), "muxer_out decodes")
                ok(moovBytes.range(of: Data("hdlr".utf8), options: [], in: moovBytes.startIndex + 8..<moovBytes.endIndex) != nil && SessionFile.readCover(w) == jpeg && SessionFile.read(w) != nil, "muxer file rewritten, tags + cover read")
                // the only `meta` left is inside udta: count the type tags
                var count = 0, from = moovBytes.startIndex; while let r = moovBytes.range(of: Data("meta".utf8), in: from..<moovBytes.endIndex) { count += 1; from = r.upperBound }
                ok(count == 1, "moov-level meta dropped (\(count) meta atoms)")
            } else { ok(false, "rewrite of a muxer-style file") }
        }
        // two udta boxes in one moov (a muxer plus a tagger): the cover of the first that has one survives a rewrite, as readCover finds it
        if let moovT = top(raw).first(where: { $0.0 == "moov" }) {
            let extra = box("udta", box("meta", be32(0) + box("ilst", [])))   // a later udta without a cover
            var two = Array(raw[0..<moovT.1]) + box("moov", Array(raw[moovT.1 + 8..<moovT.1 + moovT.2]) + extra) + Array(raw[(moovT.1 + moovT.2)...])
            bumpStco(&two, by: extra.count); try! Data(two).write(to: t("two_udta.m4a"))
            ok(SessionFile.readCover(t("two_udta.m4a")) == jpeg, "two udta: readCover finds the cover of the first")
            if let w = write(t("two_udta.m4a"), "two_udta_out.m4a") { ok(SessionFile.readCover(w) == jpeg && plays(w), "two udta: the cover survives a rewrite and the file decodes") } else { ok(false, "rewrite of a two-udta file") }
        }
        // Android's own golden files: whatever they carry reads without a crash, and re-writing keeps the cover if there is one
        for g in ["android_v2.m4a", "android_v1.m4a", "voxsum_v1.m4a", "ios_v2.m4a"] {
            let u = URL(fileURLWithPath: dir + "/" + g); let c = SessionFile.readCover(u); ok(SessionFile.read(u) != nil, "\(g) reads")
            if let w = write(u, "rw_" + g) { ok(SessionFile.readCover(w) == c, "\(g) cover preserved across a rewrite (\(c?.count ?? 0) bytes)") }
        }

        // ---- E6: truncated copies ---------------------------------------------------------------------------------
        let full = try! Data(contentsOf: withJpeg)
        let tf = top(full), moovEnd = tf.first { $0.0 == "moov" }.map { $0.1 + $0.2 }!
        let cutFile = t("cut.m4a")
        var recovered = 0, lost = 0
        // every length up to the end of the moov and a spread over the audio: never a crash; the session is recovered exactly
        // when the cut is past the moov (tags first, audio after: an interrupted copy still opens).
        var cuts = Array(0...min(moovEnd + 16, full.count)); cuts += stride(from: moovEnd + 17, to: full.count, by: max(1, (full.count - moovEnd) / 97)).map { $0 }; cuts.append(full.count)
        for len in cuts {
            try! full[0..<len].write(to: cutFile)
            let m = SessionFile.read(cutFile), c = SessionFile.readCover(cutFile)
            if len >= moovEnd { ok(m?.title == "預算會議" && c == jpeg, "cut at \(len) (past moov \(moovEnd)): recovered"); recovered += 1 }
            else { ok(m == nil && c == nil, "cut at \(len) (inside the tags): plain audio, nothing half-read"); lost += 1 }
        }
        // a truncated source never produces a half-written export
        for len in [0, 7, 12, moovEnd - 1, moovEnd, moovEnd + 40, full.count - 1] {
            try! full[0..<len].write(to: cutFile); let d = t("cut_out.m4a"); try? FileManager.default.removeItem(at: d)
            let r = SessionFile.write(src: cutFile, dest: d, title: "x", summary: "", lrc: "", blob: blob)
            ok(!r || SessionFile.read(d) != nil, "write from a source cut at \(len) is false or readable")
            if !r { ok(!FileManager.default.fileExists(atPath: d.path), "no dest left after a failed write (cut \(len))") }
        }
        // ---- E6: hostile structure --------------------------------------------------------------------------------
        /// A hostile file: nothing is read out of it, and writing it either fails (and leaves no output) or gives a readable file.
        /// `writes`: the outcome write must have, when the structure leaves no doubt (an offset that would overflow its field).
        func probe(_ name: String, _ bytes: [UInt8], writes: Bool? = nil) {
            let u = t("h.m4a"); try! Data(bytes).write(to: u)
            ok(SessionFile.read(u) == nil && SessionFile.readCover(u) == nil, "\(name): nothing read")
            let d = t("h_out.m4a"); try? FileManager.default.removeItem(at: d)
            let w = SessionFile.write(src: u, dest: d, title: "t", summary: "s", lrc: "", blob: blob)
            if let writes { ok(w == writes, "\(name): write \(writes ? "succeeds" : "refuses") (got \(w))") }
            if w { ok(SessionFile.read(d) != nil, "\(name): what was written reads back") }
        }
        func chunkMoov(_ stbl: [UInt8]) -> [UInt8] { box("moov", box("trak", box("mdia", box("minf", box("stbl", stbl))))) }
        func be64(_ v: UInt64) -> [UInt8] { (0..<8).map { UInt8(v >> UInt64(56 - 8 * $0) & 255) } }
        let ftyp = box("ftyp", Array("M4A ".utf8) + be32(0) + Array("M4A mp42isom".utf8))
        probe("empty", []); probe("11 bytes", Array(ftyp[0..<11])); probe("ftyp only", ftyp)
        probe("all 0xFF", [UInt8](repeating: 0xFF, count: 4096)); probe("all zero", [UInt8](repeating: 0, count: 4096))
        probe("moov size 4 GB", ftyp + be32(0xFFFFFFFF) + Array("moov".utf8) + [UInt8](repeating: 0, count: 64))
        probe("moov size 0 (to the end)", ftyp + be32(0) + Array("moov".utf8) + box("udta", box("meta", [1, 2, 3])))
        probe("64-bit size, cut header", ftyp + be32(1) + Array("moov".utf8) + [0, 0])
        probe("64-bit size UInt64.max after ftyp", ftyp + be32(1) + Array("moov".utf8) + [UInt8](repeating: 0xFF, count: 8), writes: false)
        probe("64-bit size UInt64.max - 20 (o + len wraps)", ftyp + be32(1) + Array("mdat".utf8) + be64(UInt64.max - 20), writes: false)
        probe("64-bit size UInt64.max after moov", ftyp + box("moov", []) + be32(1) + Array("mdat".utf8) + be64(UInt64.max), writes: false)
        probe("64-bit size past the end", ftyp + be32(1) + Array("moov".utf8) + [0, 0, 0, 1, 0, 0, 0, 0])
        probe("size below header", ftyp + be32(3) + Array("moov".utf8))
        for k in 0...12 { probe("udta.meta with \(k) payload bytes", ftyp + box("moov", box("udta", box("meta", [UInt8](repeating: 0, count: k))))) }   // < 4: no FullBox header
        probe("meta without ilst", ftyp + box("moov", box("udta", box("meta", be32(0) + box("hdlr", [0, 0, 0, 0])))))
        probe("ilst item without data", ftyp + box("moov", box("udta", box("meta", be32(0) + box("ilst", box("covr", []) + box("----", box("mean", [0, 0, 0, 0])))))))
        probe("covr with a short data atom", ftyp + box("moov", box("udta", box("meta", be32(0) + box("ilst", box("covr", box("data", [0, 0, 0, 13]))))))
              + box("mdat", [1, 2, 3]))
        probe("stco count past the box", ftyp + box("moov", box("trak", box("mdia", box("minf", box("stbl", box("stco", be32(0) + be32(0x7FFFFFFF) + be32(100))))))) + box("mdat", [1, 2, 3]))
        probe("co64 with a short box", ftyp + box("moov", box("trak", box("mdia", box("minf", box("stbl", box("co64", [0, 0, 0, 0, 0])))))) + box("mdat", [1]))
        for (n, v) in [("Int.max", UInt64(Int.max)), ("Int.min", UInt64(1) << 63), ("UInt64.max", UInt64.max), ("UInt64.max - 1", UInt64.max - 1)] {
            probe("co64 entry \(n)", ftyp + chunkMoov(box("co64", be32(0) + be32(1) + be64(v))) + box("mdat", [1, 2, 3]), writes: v >= UInt64.max - 1 ? false : nil)   // the moov grows: a positive shift past UInt64.max is refused
        }
        probe("stco entry 0xFFFFFFF0 (shift past 32 bits)", ftyp + chunkMoov(box("stco", be32(0) + be32(1) + be32(0xFFFF_FFF0))) + box("mdat", [1, 2, 3]), writes: false)
        probe("stco table cut short", ftyp + chunkMoov(box("stco", be32(0) + be32(2) + be32(100))) + box("mdat", [1]), writes: false)
        probe("co64 table cut short", ftyp + chunkMoov(box("co64", be32(0) + be32(2) + be64(100))) + box("mdat", [1]), writes: false)
        var deep: [UInt8] = box("stco", be32(0) + be32(0)); for _ in 0..<2000 { deep = box("trak", deep) }
        probe("trak nested 2000 deep", ftyp + box("moov", deep) + box("mdat", [1]))
        // the blob: not base64, not gzip, a gzip bomb, a lying size field, valid gzip of non-JSON
        func ilstWith(_ value: [UInt8]) -> [UInt8] {
            ftyp + box("moov", box("udta", box("meta", be32(0) + box("ilst", box("----", box("mean", be32(0) + Array(SessionFile.mean.utf8)) + box("name", be32(0) + Array(SessionFile.field.utf8)) + box("data", be32(1) + be32(0) + value))))))
        }
        func readBlob(_ v: [UInt8]) -> M? { try! Data(ilstWith(v)).write(to: t("b.m4a")); return SessionFile.read(t("b.m4a")) }
        ok(readBlob(Array("!!! not base64 !!!".utf8)) == nil, "blob: not base64")
        ok(readBlob(Array(Data("plain text".utf8).base64EncodedString().utf8)) == nil, "blob: base64 of non-gzip")
        let bomb = SessionFile.gzip(Data(count: SessionFile.maxJSON + 1024))!
        ok(SessionFile.gunzip(bomb) == nil && readBlob(Array(bomb.base64EncodedString().utf8)) == nil, "blob: gzip larger than maxJSON refused (\(bomb.count) bytes packed)")
        ok(readBlob(Array(SessionFile.gzip(Data("not json".utf8))!.base64EncodedString().utf8)) == nil, "blob: gzip of non-JSON")
        var gz = [UInt8](SessionFile.gzip(Data(#"{"title":"t"}"#.utf8))!)
        ok(readBlob(Array(Data(gz).base64EncodedString().utf8))?.title == "t", "blob: sane gzip reads")
        for k in 0..<gz.count { var g = gz; g[k] ^= 0xFF; _ = SessionFile.gunzip(Data(g)); _ = readBlob(Array(Data(g).base64EncodedString().utf8)) }   // every byte flipped: nil or a manifest, never a trap
        gz[3] = 0x04; gz[10] = 0xFF; gz[11] = 0xFF   // FEXTRA with a length past the end
        ok(SessionFile.gunzip(Data(gz)) == nil, "gzip: extra field longer than the data")
        ok(SessionFile.gunzip(Data([0x1f, 0x8b, 8, 8, 0, 0, 0, 0, 0, 0xff, 0x41, 0x42])) == nil && SessionFile.gunzip(Data()) == nil, "gzip: unterminated name / empty")

        // ---- E6: seeded byte-flip fuzz over the whole tag region ----------------------------------------------------
        var seed: UInt64 = 0x9E3779B97F4A7C15
        func rnd(_ n: Int) -> Int { seed ^= seed << 13; seed ^= seed >> 7; seed ^= seed << 17; return Int(seed % UInt64(n)) }
        let region = min(moovEnd + 64, full.count), fz = t("fuzz.m4a"), fo = t("fuzz_out.m4a")
        var parsed = 0
        for _ in 0..<4000 {
            var d = full[0..<region]
            for _ in 0...rnd(4) { d[d.startIndex + rnd(region)] = UInt8(rnd(256)) }
            if rnd(4) == 0 { d = d[0..<rnd(region + 1)] }
            try! d.write(to: fz)
            if SessionFile.read(fz) != nil { parsed += 1 }
            _ = SessionFile.readCover(fz)
            if rnd(8) == 0 { _ = SessionFile.write(src: fz, dest: fo, title: "t", summary: "s", lrc: "", blob: blob) }
        }
        print("session-robustness: \(recovered) cuts recovered, \(lost) inside the tags, fuzz 4000 mutants (\(parsed) still parse)")
        print(fails == 0 ? "session-robustness: \(n) checks PASS" : "session-robustness: \(fails)/\(n) FAIL"); exit(fails == 0 ? 0 : 1)
    }
}
