import Foundation

@main
@MainActor
enum JobProgressAllocatorTests {
    static func main() {
        testImportNormalPrime6()
        testImportLowRamPrime8()
        testPostStopLive()
        testResummarize()
        testMonotonicityAcrossParts()
        print("JobProgressAllocatorTests: PASS")
    }

    private static func assert(_ cond: Bool, _ msg: String) {
        if !cond { fatalError("FAIL: \(msg)") }
    }

    private static func testImportNormalPrime6() {
        var a = JobProgressAllocator(entryPath: .importNormal, isPrime8: false, totalTranscriptChars: 1000, estimatedParts: 2, targetReplyChars: 750)
        assert(abs(a.updateAsr(fraction: 1.0) - 0.65) < 1e-6, "ASR 1.0 should be 0.65")
        assert(abs(a.updatePrefill(fraction: 1.0) - 0.75) < 1e-6, "Prefill 1.0 should be 0.75")
        let d1 = a.updateDecode(partIndex: 1, decodedChars: 750)
        assert(d1 > 0.75 && d1 < 0.94, "Decode part 1 should be in (0.75, 0.94)")
        let t1 = a.updateTitle(fraction: 1.0)
        assert(abs(t1 - 0.99) < 1e-6, "Title 1.0 should cap at 0.99")
    }

    private static func testImportLowRamPrime8() {
        var a = JobProgressAllocator(entryPath: .importLowRam, isPrime8: true, totalTranscriptChars: 500, estimatedParts: 1, targetReplyChars: 450)
        assert(abs(a.updateAsr(fraction: 1.0) - 0.55) < 1e-6, "LowRam ASR 1.0 should be 0.55")
        assert(abs(a.updateModelLoad(fraction: 1.0) - 0.60) < 1e-6, "LowRam model load 1.0 should be 0.60")
        assert(abs(a.updatePrefill(fraction: 1.0) - 0.75) < 1e-6, "LowRam prefill 1.0 should be 0.75")
        assert(abs(a.updateTitle(fraction: 1.0) - 0.80) < 1e-6, "Prime8 title 1.0 should be 0.80")
        let d = a.updateDecode(partIndex: 1, decodedChars: 450)
        assert(d > 0.80 && d <= 0.99, "Prime8 decode should be in (0.80, 0.99]")
    }

    private static func testPostStopLive() {
        var a = JobProgressAllocator(entryPath: .postStopLive, isPrime8: false)
        assert(abs(a.updateAsr(fraction: 1.0) - 0.15) < 1e-6, "PostStop ASR 1.0 should be 0.15")
        assert(abs(a.updatePrefill(fraction: 1.0) - 0.40) < 1e-6, "PostStop prefill 1.0 should be 0.40")
        assert(a.markFinalizing() <= 0.99, "Finalizing must cap at 0.99")
    }

    private static func testResummarize() {
        var a = JobProgressAllocator(entryPath: .resummarize, isPrime8: true)
        assert(abs(a.updateAsr(fraction: 1.0) - 0.0) < 1e-6, "Resummarize ASR skipped")
        assert(abs(a.updateModelLoad(fraction: 1.0) - 0.08) < 1e-6, "Resummarize model warm 0.08")
        assert(abs(a.updatePrefill(fraction: 1.0) - 0.30) < 1e-6, "Resummarize prefill 0.30")
        assert(abs(a.updateTitle(fraction: 1.0) - 0.40) < 1e-6, "Resummarize Prime8 title 0.40")
    }

    private static func testMonotonicityAcrossParts() {
        var a = JobProgressAllocator(entryPath: .importNormal, isPrime8: false, estimatedParts: 2, targetReplyChars: 600)
        let p1 = a.updateDecode(partIndex: 1, decodedChars: 900)
        let p2Start = a.updateDecode(partIndex: 2, decodedChars: 0)
        assert(p2Start >= p1, "Progress must never regress across parts")
    }
}
