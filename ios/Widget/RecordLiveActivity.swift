import ActivityKit
import WidgetKit
import SwiftUI

private func rgb(_ hex: Int) -> Color {
    Color(red: Double(hex >> 16 & 0xFF) / 255, green: Double(hex >> 8 & 0xFF) / 255, blue: Double(hex & 0xFF) / 255)
}

struct RecordLiveActivity: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: RecordActivityAttributes.self) { c in
            HStack(spacing: 12) {
                LiveDot(state: c.state)
                VStack(alignment: .leading, spacing: 4) {
                    LiveTitle(state: c.state).font(.headline).foregroundStyle(rgb(LiveColors.text)).lineLimit(1)
                    LiveDetail(state: c.state).font(.subheadline).foregroundStyle(rgb(LiveColors.secondary)).lineLimit(1)
                }
                Spacer(minLength: 8)
                LiveClock(state: c.state).font(.title2.weight(.semibold)).foregroundStyle(rgb(LiveColors.text)).frame(maxWidth: 92, alignment: .trailing)
                if c.state.phase == .recording { LiveStop(job: c.attributes.job) }
            }
            .padding(.horizontal, 16)
            .frame(minHeight: 84)
            .activityBackgroundTint(rgb(LiveColors.card))
            .activitySystemActionForegroundColor(rgb(LiveColors.text))
        } dynamicIsland: { c in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) { LiveDot(state: c.state) }
                DynamicIslandExpandedRegion(.trailing) { LiveClock(state: c.state).font(.title3).frame(maxWidth: 80, alignment: .trailing) }
                DynamicIslandExpandedRegion(.center) { LiveTitle(state: c.state).font(.headline).lineLimit(1) }
                DynamicIslandExpandedRegion(.bottom) {
                    HStack {
                        LiveDetail(state: c.state).font(.subheadline).foregroundStyle(rgb(LiveColors.secondary))
                        Spacer()
                        if c.state.phase == .recording { LiveStop(job: c.attributes.job) }
                    }
                }
            } compactLeading: {
                LiveDot(state: c.state)
            } compactTrailing: {
                if c.state.phase == .recording { LiveClock(state: c.state).frame(maxWidth: 56) }
                else { Text(verbatim: "\(c.state.percent)%").monospacedDigit() }
            } minimal: {
                LiveDot(state: c.state)
            }
            .keylineTint(rgb(LiveColors.dot))
        }
    }
}

private struct LiveDot: View {
    let state: LiveState
    var body: some View {
        Group {
            if state.phase == .done { Image(systemName: "checkmark.circle.fill").foregroundStyle(rgb(LiveColors.text)) }
            else if state.phase == .processing { Image(systemName: "text.badge.checkmark").foregroundStyle(rgb(LiveColors.dot)) }
            else if state.paused { Image(systemName: "pause.circle.fill").foregroundStyle(rgb(LiveColors.dot)) }
            else {
                Circle().fill(rgb(LiveColors.dot)).frame(width: 12, height: 12)
                    .padding(4).overlay(Circle().stroke(rgb(LiveColors.dot).opacity(state.speaking ? 0.9 : 0.3), lineWidth: 2))
            }
        }
        .accessibilityHidden(true)
    }
}

private struct LiveTitle: View {
    let state: LiveState
    var body: some View {
        switch state.phase {
        case .recording: Text(state.paused ? LocalizedStringKey("la_paused") : "la_recording", bundle: SharedLanguage.bundle())
        case .processing: Text(state.summary ? LocalizedStringKey("la_summarizing") : "la_transcribing", bundle: SharedLanguage.bundle())
        case .done: Text(state.summary ? LocalizedStringKey("la_done") : "la_saved", bundle: SharedLanguage.bundle())
        }
    }
}

private struct LiveDetail: View {
    let state: LiveState
    var body: some View {
        switch state.phase {
        case .recording: Text(state.paused ? LocalizedStringKey("la_mic_away") : state.speaking ? "la_voice" : "la_quiet", bundle: SharedLanguage.bundle())
        case .processing:
            if state.step > 0 { Text("la_step \(state.step) \(state.percent)", bundle: SharedLanguage.bundle()) } else { Text("la_queued", bundle: SharedLanguage.bundle()) }
        case .done: Text("la_done_detail", bundle: SharedLanguage.bundle())
        }
    }
}

/// The system counts the running clock: no update per second.
private struct LiveClock: View {
    let state: LiveState
    var body: some View {
        Group {
            if state.phase == .recording && !state.paused {
                Text(timerInterval: state.started...state.started.addingTimeInterval(86_400), countsDown: false)
            } else {
                Text(verbatim: Duration.seconds(state.elapsed).formatted(.time(pattern: state.elapsed >= 3600 ? .hourMinuteSecond : .minuteSecond)))
            }
        }
        .monospacedDigit()
        .multilineTextAlignment(.trailing)
    }
}

/// Opens the app, which stops the recording this activity belongs to.
private struct LiveStop: View {
    let job: String
    var body: some View {
        Link(destination: RecordStopLink.url(job)) {
            Text("la_stop", bundle: SharedLanguage.bundle()).font(.subheadline.weight(.semibold)).foregroundStyle(rgb(LiveColors.stopText))
                .padding(.horizontal, 14).frame(minHeight: 44).background(rgb(LiveColors.dot), in: Capsule())
        }
    }
}
