import Foundation

@main
@MainActor
enum RealtimeSummaryStateTests {
    static func main() {
        testMonotonicAllocatorAcrossAllPaths()
        testPrime6VsPrime8Ordering()
        print("RealtimeSummaryStateTests: PASS")
    }

    private static func assert(_ cond: Bool, _ msg: String) {
        if !cond { fatalError("FAIL: \(msg)") }
    }

    private static func testMonotonicAllocatorAcrossAllPaths() {
        for path in [JobProgressAllocator.EntryPath.importNormal, .importLowRam, .postStopLive, .resummarize] {
            let a = JobProgressAllocator(entryPath: path, isPrime8: false, totalTranscriptChars: 1200, estimatedParts: 2, targetReplyChars: 600)
            var prev = 0.0
            for f in [0.2, 0.6, 1.0] {
                let p = a.updateAsr(fraction: f)
                assert(p >= prev && p <= 0.99, "ASR monotonic failed for \(path)")
                prev = p
            }
            for f in [0.3, 1.0] {
                let p = a.updatePrefill(fraction: f)
                assert(p >= prev && p <= 0.99, "Prefill monotonic failed for \(path)")
                prev = p
            }
            let d1 = a.updateDecode(partIndex: 1, decodedChars: 700)
            assert(d1 >= prev && d1 <= 0.99, "Decode part 1 monotonic failed")
            prev = d1
            let d2 = a.updateDecode(partIndex: 2, decodedChars: 0)
            assert(d2 >= prev && d2 <= 0.99, "Decode part 2 reset must not regress")
            prev = d2
            let t = a.updateTitle(fraction: 1.0)
            assert(t >= prev && t <= 0.99, "Title monotonic failed")
            assert(a.markFinalizing() <= 0.99, "Finalizing must cap at 0.99")
        }
    }

    private static func testPrime6VsPrime8Ordering() {
        let p6 = JobProgressAllocator(entryPath: .importNormal, isPrime8: false)
        _ = p6.updatePrefill(fraction: 1.0)
        let p6Decode = p6.updateDecode(partIndex: 1, decodedChars: 750)
        assert(p6Decode > 0.75 && p6Decode < 0.94, "Prime6 decode should be in 0.75..0.94")

        let p8 = JobProgressAllocator(entryPath: .importNormal, isPrime8: true)
        _ = p8.updatePrefill(fraction: 1.0)
        let p8Title = p8.updateTitle(fraction: 1.0)
        assert(abs(p8Title - 0.80) < 1e-6, "Prime8 title should end at 0.80")
        let p8Decode = p8.updateDecode(partIndex: 1, decodedChars: 450)
        assert(p8Decode > 0.80 && p8Decode <= 0.99, "Prime8 decode should be in 0.80..0.99")
    }
}
