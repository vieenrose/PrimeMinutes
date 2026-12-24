import Foundation

// "Process all" on the queue bar resumes a job the user stopped (it used to stay parked until a relaunch).
@main struct QueueResumeTests {
    static func check(_ c: Bool, _ m: String) { if !c { print("FAIL: \(m)"); exit(1) } }
    /// Models landed while the app is in the background: attempt once, then one notification, withdrawn when it is moot.
    static func modelsReady() {
        typealias S = ModelsReadyPlan.State
        func step(_ change: (inout S) -> Void) -> ModelsReadyPlan.Step { var s = S(); change(&s); return ModelsReadyPlan.step(s) }
        check(step { _ in } == .attempt, "a waiting meeting is tried as soon as its models are here")
        check(step { $0.mayNotify = false } == .attempt, "the attempt needs no notification permission")
        check(step { $0.tried = true } == .notify, "work left after the attempt: notify")
        check(step { $0.tried = true; $0.mayNotify = false } == .leave, "no permission: nothing more")
        for tried in [false, true] {
            check(step { $0.tried = tried; $0.modelsReady = false } == .leave, "a model is still missing")
            check(step { $0.tried = tried; $0.recording = true } == .leave, "never during a recording")
            check(step { $0.tried = tried; $0.batteryLow = true } == .leave, "never on a low battery")
            check(step { $0.tried = tried; $0.windowOpen = true } == .leave, "iOS's own window is processing it")
            check(step { $0.tried = tried; $0.work = false } == .withdraw, "processed meanwhile: withdrawn")
            check(step { $0.tried = tried; $0.inBackground = false } == .withdraw, "opened: withdrawn")
            check(step { $0.tried = tried; $0.inBackground = false; $0.recording = true } == .withdraw, "opened to record: withdrawn")
        }
        check(!ModelsReadyPlan.mustYield(secondsLeft: 20, cpuSeconds: 10), "time left: go on")
        check(ModelsReadyPlan.mustYield(secondsLeft: 6, cpuSeconds: 1), "yields before iOS takes the time back")
        check(ModelsReadyPlan.mustYield(secondsLeft: 20, cpuSeconds: 40), "yields before the CPU limit")
        check(ModelsReadyPlan.mayAttempt(expired: false, secondsLeft: 20), "time left: attempt")
        check(!ModelsReadyPlan.mayAttempt(expired: true, secondsLeft: 20), "time taken back during the checks: no attempt")
        check(!ModelsReadyPlan.mayAttempt(expired: false, secondsLeft: 6), "too little time left: no attempt")
        check(!ModelsReadyPlan.mayDrain(inBackground: true, windowOpen: false, recording: false), "a finished download starts no full run in the background")
        check(ModelsReadyPlan.mayDrain(inBackground: false, windowOpen: false, recording: false), "in front the queue runs")
        check(ModelsReadyPlan.mayDrain(inBackground: true, windowOpen: true, recording: false) && ModelsReadyPlan.mayDrain(inBackground: true, windowOpen: false, recording: true), "a window or a recording keeps the app running")
        // Time taken back while the job was being opened: it does not start, and the next one is not held back by it.
        var r = StopReason()
        check(!r.takeBeforeJob(inBackground: true), "no yield asked: the job runs")
        _ = r.system(alreadyStopping: false)
        check(r.takeBeforeJob(inBackground: true) && !r.takeBeforeJob(inBackground: true), "held back once")
        _ = r.system(alreadyStopping: false)
        check(!r.takeBeforeJob(inBackground: false) && !r.yielding, "back in front: the job runs, nothing is left over")
    }
    /// The attempt lasts until its drain has stopped, and lets go when the app is back in front.
    @MainActor static func attempt() async {
        var ticks = 0, yields = 0
        await ModelsReadyPlan.follow(draining: { ticks < 3 }, mine: { true }, over: { true }, yield: { yields += 1 }, tick: { ticks += 1 })
        check(ticks == 3 && yields > 0, "time over: stops the job and stays until it has stopped (\(ticks), \(yields))")
        ticks = 0; yields = 0
        await ModelsReadyPlan.follow(draining: { ticks < 50 }, mine: { ticks < 2 }, over: { false }, yield: { yields += 1 }, tick: { ticks += 1 })
        check(ticks == 2 && yields == 0, "back in front or a window opened: lets go of a queue that goes on")
    }
    /// A window that expired waits for the job's stop only: back in front, the queue restarts within the same task.
    @MainActor static func passEnd() async {
        var passes = 0, release: [CheckedContinuation<Void, Never>] = [], ended = false
        let gate = DrainGate { true }
        func start() { gate.start(pass: { passes += 1; await withCheckedContinuation { release.append($0) }; return passes == 1 }, finished: {}) }
        func settle() async { for _ in 0..<200 { await Task.yield() } }
        await gate.passEnd()   // nothing runs: returns at once
        start(); await settle()
        Task { await gate.passEnd(); ended = true }
        await settle(); check(!ended && passes == 1, "waits for the running job")
        start(); release[0].resume(); await settle()
        check(passes == 2 && gate.running, "the queue restarted")
        check(ended, "does not wait for the restarted queue")
        release[1].resume(); await gate.task?.value
    }
    /// A stop asked for while the speech model downloads: the model is not loaded.
    static func speechLoad() async {
        for ready in [true, false] {
            var stop = false, loads = 0
            let r = await SpeechLoad<Int>.run(download: { stop = true; return ready }, stopped: { stop }, load: { loads += 1; return 1 })
            guard case .stopped = r, loads == 0 else { check(false, "stopped during the download (ready: \(ready)): nothing is loaded, no error"); return }
        }
        var loads = 0
        if case .loaded(7) = await SpeechLoad<Int>.run(download: { true }, stopped: { false }, load: { 7 }) {} else { check(false, "no stop: the model is loaded") }
        if case .failed = await SpeechLoad<Int>.run(download: { false }, stopped: { false }, load: { loads += 1; return 7 }), loads == 0 {} else { check(false, "download failed") }
        if case .failed = await SpeechLoad<Int>.run(download: { true }, stopped: { false }, load: { nil }) {} else { check(false, "load failed") }
    }
    /// iOS may take a window back the moment the handler is set: it is still opened first, then closed.
    @MainActor static func windowExpiresAtOnce() async {
        var windows: Set<String> = [], order: [String] = []
        // Off the main actor, as BGTaskScheduler calls it.
        await Task.detached {
            WindowStart.run(setExpiration: { $0() }, work: { windows.insert("w"); order.append("work") }, expired: { windows.remove("w"); order.append("expired") })
        }.value
        for _ in 0..<200 where order.count < 2 { try? await Task.sleep(nanoseconds: 5_000_000) }
        check(order == ["work", "expired"] && windows.isEmpty, "an expired window is not left open: \(order)")
    }
    static func main() async {
        let a = UUID(), b = UUID(), c = UUID(), d = UUID()
        let w = [(id: a, downloading: false), (id: b, downloading: false), (id: c, downloading: true), (id: d, downloading: false)]
        // a stopped (parked), b failed (parked with its error), c downloading, d plain queued
        let p = QueueResume.plan(waiting: w, parked: [a, b], failed: [b])
        check(p.run == [a, d], "runs the stopped and the queued job, in order: \(p.run)")
        check(p.unpark == [a], "unparks the stopped job only")
        let only = QueueResume.plan(waiting: [(id: a, downloading: false)], parked: [a], failed: [])
        check(only.run.count == 1 && only.unpark == [a], "a lone paused job: count 1 and it gets unparked (the reported bug)")
        check(QueueResume.plan(waiting: [], parked: [a], failed: []).unpark.isEmpty, "nothing waiting, nothing unparked")
        modelsReady()
        await attempt()
        await passEnd()
        await speechLoad()
        await windowExpiresAtOnce()
        print("QueueResumeTests PASS")
    }
}
