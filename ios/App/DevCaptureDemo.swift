import SwiftUI

/// DEV (Simulator QA, no microphone and no models): VOX_CAPTURE_DEMO=1 opens the capture screen on a scripted live transcript so
/// the find bar (#54) and the keyword-alert chip (#53) can be driven by XCUITest. =stream also appends a line every 2 s (new words
/// arriving while a match is on screen); =alert raises an alert on the line at 0:20 after 3 s. Release builds compile the body out (`#if VOX_DEV`).
@MainActor enum DevCaptureDemo {
    static func run(_ m: Model) {
        #if VOX_DEV   // compiled out of release / TestFlight builds (build_app.sh without DEV=1), not only switched off by Dev.on
        guard Dev.on, let mode = Dev.env["VOX_CAPTURE_DEMO"] else { return }
        let script: [(Double, Int, String)] = [
            (0, 0, "Good morning everyone, let's start."), (6, 1, "The Budget numbers for Q3 are in."), (12, 0, "今年的预算比去年緊。"),
            (20, 1, "Luigi, can you take the budget?"), (27, 0, "我們請 Luigi 說明預算的細節。"), (33, 1, "Sure, I'll look at the chair and the ai tooling."),
            (41, 0, "Next topic: hiring. Hiring is on hold until the BUDGET is final."), (50, 1, "好的，會後再討論。"),
            (58, 0, "Any other business?"), (64, 1, "None from me."), (70, 0, "Then we are done, thanks all."),
        ]
        m.screen.clear()
        m.screen.lines = script.map { Utterance(speaker: $0.1, start: $0.0, end: $0.0 + 5, text: $0.2) }
        m.capture.recording = true
        m.capture.elapsed = 75
        if mode == "stream" {
            Task { var t = 80.0; while true { try? await Task.sleep(nanoseconds: 2_000_000_000); m.screen.lines.append(Utterance(speaker: 0, start: t, end: t + 4, text: "New words at \(Int(t)) s, the budget again.")); t += 5 } }
        }
        if mode == "alert" {
            Task {
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                KeywordAlerts.shared.begin("demo")
                KeywordAlerts.shared.alert("demo", KeywordAlertMatcher.Hit(keywords: ["Luigi"], index: 3, startSec: 20, text: "Luigi, can you take the budget?"))
            }
        }
        #endif
    }
}
