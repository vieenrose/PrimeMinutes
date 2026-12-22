import XCTest

/// The queue's start logic as the app ships it (App/QueueResume.swift), over a fake processor: no app, no models.
@MainActor final class QueueStartTests: XCTestCase {
    /// A queue of named jobs and one suspended "process()" at a time, the way JobRunner drives `DrainGate`.
    @MainActor private final class Fake {
        var queued: [String]
        var active = true, yielding = false, passes = 0
        private(set) var done: [String] = []
        private var running: CheckedContinuation<Void, Never>?
        lazy var gate = DrainGate { [unowned self] in active }
        init(_ jobs: [String]) { queued = jobs }
        var isProcessing: Bool { running != nil }
        func drain() { gate.start(pass: { [unowned self] in await pass() }, finished: {}) }
        private func pass() async -> Bool {
            passes += 1
            while let job = queued.first {
                await withCheckedContinuation { running = $0 }
                if yielding { yielding = false; return true }   // stays queued
                queued.removeFirst(); done.append(job)
            }
            return false
        }
        /// Lets the suspended process() return.
        func finishProcess() { let r = running; running = nil; r?.resume() }
    }
    private func until(_ what: () -> Bool) async {
        for _ in 0..<1000 where !what() { await Task.yield() }
        XCTAssertTrue(what())
    }

    func testForegroundDrainDuringAnExpiredJobsUnwindRestartsIt() async {
        let f = Fake(["a"])
        f.drain(); await until { f.isProcessing }
        f.yielding = true    // the background window expired
        f.drain()            // back in front while process() has not returned yet
        f.finishProcess()
        await until { f.isProcessing }   // the queued job restarted by itself
        f.finishProcess(); await f.gate.task?.value
        XCTAssertEqual(f.done, ["a"]); XCTAssertEqual(f.passes, 2); XCTAssertFalse(f.gate.running)
    }

    func testNoRestartInTheBackgroundOrWithoutARequest() async {
        for (asked, active) in [(true, false), (false, true)] {
            let f = Fake(["a"])
            f.drain(); await until { f.isProcessing }
            f.yielding = true; f.active = active
            if asked { f.drain() }
            f.finishProcess(); await f.gate.task?.value
            XCTAssertEqual(f.passes, 1, "asked \(asked), active \(active)"); XCTAssertEqual(f.queued, ["a"]); XCTAssertFalse(f.gate.running)
        }
    }

    /// Waiting for models → Process now / Process all → the prompt → Download now: the download starts and the job runs.
    func testProcessWhileWaitingForModelsAsksThenRunsOnDownloadNow() async {
        for entry in ["Process now", "Process all"] {
            let f = Fake(["a"])
            var blocked = true, prompt: (() -> Void)?, downloads = 0
            QueueStart.start(blocked: blocked, ask: { prompt = $0 }) { f.drain() }
            XCTAssertNotNil(prompt, "\(entry): the size prompt is shown"); XCTAssertEqual(f.passes, 0)
            blocked = false      // "Download now"
            QueueStart.answered(waitsForWifi: false, prefetch: { downloads += 1 }, action: prompt, ready: { XCTFail("the action runs the queue") })
            await until { f.isProcessing }
            f.finishProcess(); await f.gate.task?.value
            XCTAssertEqual(downloads, 1, entry); XCTAssertEqual(f.done, ["a"], entry); XCTAssertFalse(blocked)
        }
    }

    /// Stop while an expired job is still unwinding: neither the restart asked for meanwhile nor the yield survives it.
    func testStopClearsTheRestartRequest() async {
        let f = Fake(["a"])
        f.drain(); await until { f.isProcessing }
        f.yielding = true    // the background window expired
        f.drain()            // back in front: a restart is asked for
        f.gate.forgetRequest(); f.yielding = false   // the user taps Stop
        f.finishProcess(); await f.gate.task?.value
        XCTAssertEqual(f.passes, 1); XCTAssertFalse(f.gate.running)
    }

    func testTheUsersStopBeatsTheSystemYieldInEitherOrder() {
        var a = StopReason()
        XCTAssertTrue(a.system(alreadyStopping: false)); a.user(); XCTAssertFalse(a.take())
        var b = StopReason()
        b.user(); XCTAssertFalse(b.system(alreadyStopping: true)); XCTAssertFalse(b.take())
        var c = StopReason()
        XCTAssertTrue(c.system(alreadyStopping: false)); XCTAssertTrue(c.take()); XCTAssertFalse(c.take())
    }

    /// Wi-Fi only on mobile data: a pending import is still taken into the queue, nothing downloads.
    func testWifiOnlyKeepsAPendingImport() {
        var imported = 0
        QueueStart.answered(waitsForWifi: true, keepsAction: true, prefetch: { XCTFail("no download on mobile data") }, action: { imported += 1 }, ready: { XCTFail("no run") })
        XCTAssertEqual(imported, 1)
    }

    /// FAILED_CORRUPT: media with no readable length is permanent, any positive length is not.
    func testCorruptMediaIsRecognized() {
        for bad in [nil, 0, -1, Double.nan, .infinity] as [Double?] { XCTAssertTrue(MediaCheck.isCorrupt(seconds: bad), "\(String(describing: bad))") }
        XCTAssertFalse(MediaCheck.isCorrupt(seconds: 0.5))
    }

    func testWifiOnlyOnMobileDataRunsNothing() {
        QueueStart.answered(waitsForWifi: true, prefetch: { XCTFail("no download on mobile data") }, action: { XCTFail("no run") }, ready: { XCTFail("no run") })
    }
}
