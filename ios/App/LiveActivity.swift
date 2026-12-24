import ActivityKit
import Foundation

/// Keeps one Live Activity in step with the recording and then its summary. Fed by the model's own changes
/// (throttled): no timer of its own and no push.
@MainActor final class LiveActivityController {
    static let shared = LiveActivityController()
    private var plan = ActivityPlan()
    private var chain: Task<Void, Never>?

    func sync(_ m: Model) {
        var i = ActivityPlan.Input()
        if m.capture.recording {
            guard let id = m.capture.recordingJob else { return }   // Record tapped, no job yet
            i.recording = id
            i.level = m.capture.meter.bars().suffix(20).max() ?? 0
        }
        i.elapsed = m.capture.elapsed; i.paused = m.capture.micInterrupted
        i.summarizes = Prefs.summarizerSupported
        i.active = m.runner.activeJob; i.step = m.runner.jobStage; i.progress = m.runner.jobProgress
        if let id = plan.job, !m.capture.recording {
            let done = m.library.sessions.first { $0.id == id }
            i.saved = done != nil
            // Silent, failed or empty reads keep no reader, or the "no notes" line.
            i.summarized = done.map { $0.reader != nil && !$0.summary.isEmpty && $0.summary != L("summary_no_notes") } ?? false
            i.waiting = m.runner.activeJob != nil && m.runner.waiting.contains { $0.id == id }
                && !m.runner.parked.contains(id) && m.runner.failed[id] == nil
        }
        for a in plan.next(i) { run(a) }
    }

    /// Activities left by a killed process.
    func endOrphans(recording: Bool) {
        guard !recording, plan.job == nil else { return }
        enqueue { for a in Activity<RecordActivityAttributes>.activities { await a.end(nil, dismissalPolicy: .immediate) } }
    }

    /// Draws the activities again (the in-app language changed): same state, same stale date.
    func redraw() {
        enqueue { for a in Activity<RecordActivityAttributes>.activities where a.activityState == .active || a.activityState == .stale { await a.update(a.content) } }
    }

    private func enqueue(_ work: @escaping @Sendable () async -> Void) {
        let previous = chain
        chain = Task { await previous?.value; await work() }
    }

    private func run(_ action: ActivityPlan.Action) {
        switch action {
        case .start(let id, let s):
            enqueue {
                for a in Activity<RecordActivityAttributes>.activities { await a.end(nil, dismissalPolicy: .immediate) }
                do { _ = try Activity.request(attributes: RecordActivityAttributes(job: id.uuidString), content: ActivityContent(state: s, staleDate: nil)) }
                catch { StatusLog.add("live activity not started: \(error)") }   // off in Settings, or asked from the background
            }
        case .update(let s):
            enqueue { for a in Activity<RecordActivityAttributes>.activities { await a.update(ActivityContent(state: s, staleDate: nil)) } }
        case .end(let s):
            enqueue {
                for a in Activity<RecordActivityAttributes>.activities {
                    await a.end(s.map { ActivityContent(state: $0, staleDate: nil) }, dismissalPolicy: s == nil ? .immediate : .default)
                }
            }
        }
    }
}
