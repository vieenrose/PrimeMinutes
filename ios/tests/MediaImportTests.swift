import AVFoundation

/// What an import stores (MediaImport): audio only, always readable, nothing left behind on a failure.
enum StatusLog { static func add(_ s: String) {} }

@main struct MediaImportTests {
    static var failures = 0
    static func check(_ ok: Bool, _ what: String) { if !ok { failures += 1; print("FAIL \(what)") } }

    /// One second of black 64×64 video, with a 440 Hz track when `audio`.
    static func movie(_ url: URL, type: AVFileType, audio: Bool) async throws {
        let w = try AVAssetWriter(outputURL: url, fileType: type)
        let v = AVAssetWriterInput(mediaType: .video, outputSettings: [AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 64, AVVideoHeightKey: 64])
        let px = AVAssetWriterInputPixelBufferAdaptor(assetWriterInput: v, sourcePixelBufferAttributes: [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA])
        w.add(v)
        let a = AVAssetWriterInput(mediaType: .audio, outputSettings: [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 16_000, AVNumberOfChannelsKey: 1])
        if audio { w.add(a) }
        guard w.startWriting() else { throw w.error! }
        w.startSession(atSourceTime: .zero)
        var frame: CVPixelBuffer?
        CVPixelBufferCreate(nil, 64, 64, kCVPixelFormatType_32BGRA, nil, &frame)
        for i in 0..<2 {
            while !v.isReadyForMoreMediaData { try await Task.sleep(nanoseconds: 10_000_000) }
            px.append(frame!, withPresentationTime: CMTime(value: CMTimeValue(i), timescale: 2))
        }
        v.markAsFinished()
        if audio {
            var f = AudioStreamBasicDescription(mSampleRate: 16_000, mFormatID: kAudioFormatLinearPCM, mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked, mBytesPerPacket: 2, mFramesPerPacket: 1, mBytesPerFrame: 2, mChannelsPerFrame: 1, mBitsPerChannel: 16, mReserved: 0)
            var format: CMAudioFormatDescription?
            CMAudioFormatDescriptionCreate(allocator: nil, asbd: &f, layoutSize: 0, layout: nil, magicCookieSize: 0, magicCookie: nil, extensions: nil, formatDescriptionOut: &format)
            let tone = (0..<16_000).map { Int16(8_000 * sin(Double($0) * 2 * .pi * 440 / 16_000)) }
            var block: CMBlockBuffer?
            CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: 32_000, blockAllocator: nil, customBlockSource: nil, offsetToData: 0, dataLength: 32_000, flags: kCMBlockBufferAssureMemoryNowFlag, blockBufferOut: &block)
            _ = tone.withUnsafeBytes { CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block!, offsetIntoDestination: 0, dataLength: 32_000) }
            var sample: CMSampleBuffer?
            CMAudioSampleBufferCreateReadyWithPacketDescriptions(allocator: nil, dataBuffer: block!, formatDescription: format!, sampleCount: 16_000, presentationTimeStamp: .zero, packetDescriptions: nil, sampleBufferOut: &sample)
            while !a.isReadyForMoreMediaData { try await Task.sleep(nanoseconds: 10_000_000) }
            a.append(sample!)
            a.markAsFinished()
        }
        await w.finishWriting()
        guard w.status == .completed else { throw w.error! }
    }

    @MainActor static func main() async throws {
        let fm = FileManager.default
        let dir = fm.temporaryDirectory.appendingPathComponent("media-import-\(UUID().uuidString)")
        let sources = dir.appendingPathComponent("sources"), staging = dir.appendingPathComponent("staging")
        for d in [sources, staging] { try fm.createDirectory(at: d, withIntermediateDirectories: true) }
        defer { try? fm.removeItem(at: dir) }
        func stage(_ name: String) throws { try fm.copyItem(at: sources.appendingPathComponent(name), to: staging.appendingPathComponent(name)) }
        func staged() -> [String] { (try? fm.contentsOfDirectory(atPath: staging.path)) ?? [] }
        func clear() { for f in staged() { try? fm.removeItem(at: staging.appendingPathComponent(f)) } }

        try await movie(sources.appendingPathComponent("silent.mov"), type: .mov, audio: false)
        try await movie(sources.appendingPathComponent("talk.mov"), type: .mov, audio: true)
        try await movie(sources.appendingPathComponent("talk.mp4"), type: .mp4, audio: true)

        try stage("silent.mov")
        let none = await MediaImport.prepare("silent.mov", in: staging)
        check(none == nil, "video without an audio track: refused")
        check(staged().isEmpty, "video without an audio track: staging empty, got \(staged())")
        check(fm.fileExists(atPath: sources.appendingPathComponent("silent.mov").path), "the source is kept")

        for name in ["talk.mov", "talk.mp4"] {   // the .mp4 is readable as it is: its video still goes
            clear(); try stage(name)
            guard let m = await MediaImport.prepare(name, in: staging) else { check(false, "\(name): refused"); continue }
            check(m.audio.hasSuffix(".m4a") && staged() == [m.audio], "\(name): only the extracted audio stays, got \(staged())")
            var samples = 0
            try AudioDecode.stream(staging.appendingPathComponent(m.audio)) { samples += $0.count; return true }
            check(samples > 12_000 && samples < 24_000, "\(name): the app's decoder reads about 1 s, got \(samples)")
        }

        clear()
        try Data([1, 2, 3]).write(to: staging.appendingPathComponent("broken.ogg"))
        let broken = await MediaImport.prepare("broken.ogg", in: staging)
        check(broken == nil && staged().isEmpty, "unreadable file: refused, staging empty")

        // The background time ran out during the first two attempts (the export fails): both are tried again in front.
        var tries = 0, waits = 0, cut = true
        let late = await MediaImport.retrying(interrupted: { cut }, foreground: { waits += 1; if waits == 2 { cut = false } }) { () -> String? in
            tries += 1; return tries == 3 ? "ok" : nil }
        check(late == "ok" && tries == 3 && waits == 2, "interrupted import: tried again, got \(late ?? "nil") after \(tries)")
        // A bad file fails once in front: no second try, no endless "importing".
        tries = 0; waits = 0
        let bad = await MediaImport.retrying(interrupted: { false }, foreground: { waits += 1 }) { () -> String? in tries += 1; return nil }
        check(bad == nil && tries == 1 && waits == 0, "failure in front: final")

        if failures > 0 { print("media-import: \(failures) failed"); exit(1) }
        print("media-import: all passed")
    }
}
