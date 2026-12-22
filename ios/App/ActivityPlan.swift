import Foundation

/// What the Live Activity shows. Also its ActivityKit content state (app and widget extension).
struct LiveState: Codable, Hashable {
    enum Phase: String, Codable { case recording, processing, done }
    var phase: Phase = .recording
    /// now − elapsed at the last update: the widget's timer counts from here by itself.
    var started = Date()
    /// The frozen clock (paused, stopped).
    var elapsed = 0
    var paused = false
    var speaking = false
    var step = 0
    var percent = 0
    /// A summary is coming (processing) or was written (done): else the card says "Transcribing" / "Recording saved".
    var summary = false
}

/// The lock-screen card's colours (WCAG 2.2 AA on the card, checked by WcagContrastTests).
enum LiveColors { static let card = 0x10151C, text = 0xFFFFFF, secondary = 0xB8C0CC, dot = 0xFF6B6F, stopText = 0x10151C }

/// The Stop link names its recording: a bare, stale or forged `primeminutes://stop` does nothing.
enum RecordStopLink {
    static func url(_ job: String) -> URL { URL(string: "primeminutes://stop?t=\(job)")! }
    static func isStop(_ u: URL) -> Bool { u.scheme == "primeminutes" && u.host == "stop" }
    static func token(_ u: URL) -> String? {
        guard isStop(u) else { return nil }
        return URLComponents(url: u, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "t" }?.value
    }
}

/// Decides when the Live Activity changes: only on a state change, never on the clock.
struct ActivityPlan {
    struct Input {
        var recording: UUID?
        var elapsed = 0, paused = false, level: Float = 0
        /// The job the queue is running, its step (1…4) and progress 0…1.
        var active: UUID?, step = 1, progress = 0.0
        /// The activity's job: saved as a meeting / still queued and going to run.
        var saved = false, waiting = false
        /// This phone writes summaries / the saved meeting has one.
        var summarizes = false, summarized = false
    }
    enum Action: Equatable { case start(UUID, LiveState), update(LiveState), end(LiveState?) }

    private(set) var job: UUID?
    private(set) var state = LiveState()
    private var sentAt = Date.distantPast, stoppedAt: Date?
    /// Speaking flips no faster than this.
    static let debounce: TimeInterval = 2
    /// The queue takes a moment to pick the recording up after Stop.
    static let grace: TimeInterval = 10

    mutating func next(_ i: Input, now: Date = Date()) -> [Action] {
        var out: [Action] = []
        if let r = i.recording {
            var s = LiveState(); s.elapsed = i.elapsed; s.paused = i.paused
            s.speaking = !i.paused && i.level > (state.speaking ? 0.2 : 0.35)
            s.started = now.addingTimeInterval(-Double(i.elapsed))
            if job != r {
                if job != nil { out.append(.end(nil)) }
                job = r; state = s; sentAt = now; stoppedAt = nil
                return out + [.start(r, s)]
            }
            let changed = s.paused != state.paused || state.phase != .recording
                || (s.speaking != state.speaking && now.timeIntervalSince(sentAt) >= Self.debounce)
            guard changed else { return [] }
            state = s; sentAt = now; stoppedAt = nil
            return [.update(s)]
        }
        guard job != nil else { return [] }
        if stoppedAt == nil { stoppedAt = now }
        if i.saved {
            var s = state; s.phase = .done; s.summary = i.summarized; s.step = 4; s.percent = 100; s.speaking = false; s.paused = false
            job = nil
            return [.end(s)]
        }
        let running = i.active == job
        guard running || i.waiting || now.timeIntervalSince(stoppedAt!) < Self.grace else { job = nil; return [.end(nil)] }
        var s = state; s.phase = .processing; s.summary = i.summarizes; s.speaking = false; s.paused = false
        if state.phase == .recording { s.elapsed = i.elapsed }
        s.step = running ? i.step : 0
        s.percent = running ? max(0, min(100, Int(i.progress * 20) * 5)) : 0
        guard s != state else { return [] }
        state = s; sentAt = now
        return [.update(s)]
    }
}
