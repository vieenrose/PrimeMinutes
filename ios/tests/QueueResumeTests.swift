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
        // Time taken back while the job was being opened: it does not start, and the next one is not held back by it.
        var r = StopReason()
        check(!r.takeBeforeJob(inBackground: true), "no yield asked: the job runs")
        _ = r.system(alreadyStopping: false)
        check(r.takeBeforeJob(inBackground: true) && !r.takeBeforeJob(inBackground: true), "held back once")
        _ = r.system(alreadyStopping: false)
        check(!r.takeBeforeJob(inBackground: false) && !r.yielding, "back in front: the job runs, nothing is left over")
    }
    static func main() {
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
        print("QueueResumeTests PASS")
    }
}
