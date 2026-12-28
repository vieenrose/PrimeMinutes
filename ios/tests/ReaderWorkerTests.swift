import Foundation

// Host stand-ins for the app's globals (Support.swift is not compiled here).
enum StatusLog {
    nonisolated(unsafe) static var lines: [String] = []; static let m = NSLock()
    static func add(_ s: String) { m.lock(); lines.append(s); m.unlock() }
    static var all: [String] { m.lock(); defer { m.unlock() }; return lines }
}
enum Stage { static func set(_ s: String) {} }
enum StopFlag { nonisolated(unsafe) static var on = false }

final class SlowLineReader: LineReader {
    let delay: TimeInterval
    var journal: [Note] = []
    private(set) var offered = 0
    init(delay: TimeInterval) { self.delay = delay }
    func offer(_ line: Line) throws { offered += 1; if delay > 0 { Thread.sleep(forTimeInterval: delay) } }
}

/// Writes a reply of `tokens` tokens on each line, as a part that closes during a long recording does.
final class WritingReader: LineReader {
    let aside: ReaderAside, m = NSLock()
    var journal: [Note] = []
    private var n = 0
    var written: Int { m.lock(); defer { m.unlock() }; return n }
    init(_ a: ReaderAside) { aside = a }
    func offer(_ line: Line) throws { for _ in 0..<50 { aside.wait(); m.lock(); n += 1; m.unlock(); Thread.sleep(forTimeInterval: 0.004) } }
}

/// ReaderWorker: a worker that starts paused reads nothing until resume() and then reads everything (the closure
/// once captured the init parameter, so resume() never took effect and drain spun until jetsam); drain never
/// spins; stop() ends the thread.
@main struct ReaderWorkerTests {
    static var fails = 0
    static func check(_ c: Bool, _ what: String) { if !c { fails += 1; print("FAIL \(what)") } }
    static func until(_ s: TimeInterval, _ c: () -> Bool) -> Bool { let end = Date().addingTimeInterval(s); while Date() < end { if c() { return true }; Thread.sleep(forTimeInterval: 0.01) }; return c() }
    nonisolated(unsafe) static var made = 0
    static func make(delay: TimeInterval, paused: Bool) -> ReaderWorker {
        made += 1
        return ReaderWorker(SlowLineReader(delay: delay), paused: paused)
    }
    static func feed(_ w: ReaderWorker, _ n: Int) { for i in 0..<n { w.offer(Line(startS: i * 20, speaker: "S1", text: "line \(i)")) } }

    static func main() {
        // 1. paused: nothing is read; resume() reads every line
        do {
            let w = make(delay: 0, paused: true); feed(w, 5)
            Thread.sleep(forTimeInterval: 0.5)
            check(w.progress.done == 0, "paused worker reads nothing (done=\(w.progress.done))")
            w.resume()
            check(until(5) { w.progress.done == 5 }, "resume() lets the worker read all 5 lines (done=\(w.progress.done))")
            w.stop()
        }
        // 2. not paused: reads at once
        do {
            let w = make(delay: 0, paused: false); feed(w, 3)
            check(until(5) { w.progress.done == 3 }, "unpaused worker reads 3 lines")
            w.stop()
        }
        // 3. drain on a paused worker with a queue resumes it, finishes, and ticks at most once per interval
        do {
            let w = make(delay: 0.15, paused: true); feed(w, 4)
            var ticks = 0; let t0 = Date()
            w.drain(tickEvery: 0.1) { _, _ in ticks += 1 }
            let el = Date().timeIntervalSince(t0)
            check(w.progress.done == 4, "drain returns after every line was read (done=\(w.progress.done))")
            check(ticks >= 1 && Double(ticks) <= el / 0.1 + 2, "ticks bounded: \(ticks) in \(el) s")
            w.stop()
        }
        // 4. drain with a stop request returns early, without spinning
        do {
            let w = make(delay: 0.4, paused: false); feed(w, 20)
            var ticks = 0; let t0 = Date()
            w.drain(tickEvery: 0.1, stopRequested: { Date().timeIntervalSince(t0) > 0.5 }) { _, _ in ticks += 1 }
            let el = Date().timeIntervalSince(t0)
            check(el < 2 && w.progress.done < 20, "stop request ends drain early (\(el) s, done=\(w.progress.done))")
            check(Double(ticks) <= el / 0.1 + 2, "ticks bounded under a stop request: \(ticks)")
            w.stop()
        }
        // 5. drain on an idle worker returns at once
        do {
            let w = make(delay: 0, paused: false); let t0 = Date()
            w.drain { _, _ in }
            check(Date().timeIntervalSince(t0) < 0.5, "empty drain returns at once")
            w.stop()
        }
        // A recording in the background: its reader waits between lines and in the middle of a reply, loses nothing, and goes
        // on in front (`set(false)`), once the recording is over (`drain`), or ends with its run (`stop`).
        for end in ["front", "drain", "end", "stop"] {
            let a = ReaderAside(), r = WritingReader(a); made += 1
            let w = ReaderWorker(r, aside: a); feed(w, 2)
            check(until(5) { r.written >= 5 }, "the reply started")
            a.set(true); Thread.sleep(forTimeInterval: 0.1)
            let at = r.written; Thread.sleep(forTimeInterval: 0.4)
            check(at < 50 && r.written == at, "\(end): held in the middle of a reply (\(at), then \(r.written))")
            switch end {
            case "front": a.set(false); check(until(30) { w.progress.done == 2 } && r.written == 100, "in front: everything is read (\(r.written))")
            case "drain": w.drain { _, _ in }; check(w.progress.done == 2 && r.written == 100, "the recording is over: everything is read (\(r.written))")
            case "end": a.end(); check(until(30) { w.progress.done == 2 } && r.written == 100, "aside.end(): releases a worker held mid-reply (\(r.written))")
            default: break   // the thread's end is checked below
            }
            w.stop()
        }
        do {
            let a = ReaderAside(); a.set(true); made += 1
            let r = SlowLineReader(delay: 0), w = ReaderWorker(r, aside: a); feed(w, 3); Thread.sleep(forTimeInterval: 0.3)
            check(w.progress.done == 0, "held before the first line (done=\(w.progress.done))")
            w.stop(); let ended = until(5) { StatusLog.all.filter { $0.contains("reader worker ended") }.count >= made - 1 }
            Thread.sleep(forTimeInterval: 0.2)
            check(ended && r.offered == 0 && w.progress.done == 0, "stopped while held: the line it was about to read is not read (\(r.offered))")
        }
        // A stop cuts the line in progress short: that is not a reading error of the meeting.
        do {
            final class Cut: LineReader { var journal: [Note] = []; func offer(_ l: Line) throws { Thread.sleep(forTimeInterval: 0.3); throw ReaderError(description: "cancelled") } }
            made += 2
            let w = ReaderWorker(Cut()); feed(w, 1); Thread.sleep(forTimeInterval: 0.1); w.stop(); Thread.sleep(forTimeInterval: 0.5)
            check(w.failure == nil, "a stop is not a failure")
            let e = ReaderWorker(Cut()); feed(e, 1)
            check(until(5) { e.failure != nil }, "an error without a stop is one"); e.stop()
        }
        // 6. stop() ends the thread, also of a paused worker
        do {
            let a = make(delay: 0, paused: true), b = make(delay: 0, paused: false); feed(a, 2)
            a.stop(); b.stop()
            check(until(5) { StatusLog.all.filter { $0.contains("reader worker ended") }.count == made }, "stop() ends every worker thread (\(made) made)")
            check(a.progress.done == 0, "a stopped paused worker read nothing")
        }
        print(fails == 0 ? "reader worker: all passed" : "reader worker: \(fails) failed"); exit(fails == 0 ? 0 : 1)
    }
}
