import SwiftUI

/// The capture screen's find bar (#54): a compact bar under the waveform (query field, `current/total`, previous / next,
/// close). Return steps to the next match. The match state lives in `CaptureSearchState`, apart from the saved-meeting search.
struct CaptureFindBar: View {
    @ObservedObject var search: CaptureSearchState
    let result: LiveSearchResult
    /// The last transcript line in view: a new query picks its current match from there up.
    let fromLine: () -> Int
    let onClose: () -> Void
    @FocusState private var focused: Bool
    @State private var text = ""

    private var hasQuery: Bool { !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        HStack(spacing: 6) {
            Image(systemName: "magnifyingglass").foregroundStyle(.secondary).accessibilityHidden(true)
            TextField(L("search_transcript_hint"), text: $text)
                .focused($focused).submitLabel(.next).autocorrectionDisabled().textInputAutocapitalization(.never)
                .onSubmit { if result.count > 0 { search.next() }; focused = true }   // Return: the next match, the keyboard stays
                .onChange(of: text) { _, q in search.type(q, fromLine: fromLine()) }
                .onKeyPress(.escape) { onClose(); return .handled }
                .accessibilityIdentifier("capture-find-field")
            if hasQuery {
                Text(result.count == 0 ? L("search_no_matches") : L("search_match_count", result.current + 1, result.count))
                    .font(.caption.monospacedDigit()).foregroundStyle(.secondary).lineLimit(1)
                    .accessibilityIdentifier("capture-find-count")
            }
            Button { search.prev() } label: { Image(systemName: "chevron.up").frame(minWidth: 36, minHeight: 44) }
                .disabled(result.count == 0).accessibilityLabel(L("search_prev"))
            Button { search.next() } label: { Image(systemName: "chevron.down").frame(minWidth: 36, minHeight: 44) }
                .disabled(result.count == 0).accessibilityLabel(L("search_next"))
            Button(action: onClose) { Image(systemName: "xmark.circle.fill").frame(minWidth: 36, minHeight: 44) }
                .foregroundStyle(.secondary).accessibilityLabel(L("capture_find_close_cd"))
                .accessibilityIdentifier("capture-find-close")
        }
        .buttonStyle(.borderless)
        .padding(.horizontal, 12)
        .background(Color(.secondarySystemFill), in: RoundedRectangle(cornerRadius: Vox.radiusMD))
        .padding(.horizontal, Vox.gutterWide).padding(.bottom, 4)
        .onAppear { focused = true }
        // VoiceOver's two-finger scrub closes the find bar first, never the recording.
        .accessibilityAction(.escape) { onClose() }
    }
}

/// The lines in view, kept off the observation graph (scrolling must not re-render the screen): which transcript lines are laid out.
final class VisibleLines {
    private var ids = Set<UUID>()
    func appear(_ id: UUID) { ids.insert(id) }
    func disappear(_ id: UUID) { ids.remove(id) }
    /// The last of `lines` in view; `Int.max` (the newest) when nothing is laid out yet.
    func lastIndex(in lines: [Utterance]) -> Int { lines.lastIndex { ids.contains($0.id) } ?? Int.max }
}

extension AttributedString {
    /// `text` with its find matches marked: `strong` on the current one, `wash` on the others. Ranges are the displayed line's
    /// UTF-16 offsets (`LiveHit`), so a fold that changed lengths still marks the displayed characters.
    static func marked(_ text: String, hits: [LiveHit], current: LiveHit?) -> AttributedString {
        var a = AttributedString(text)
        for h in hits {
            guard let r = h.range(in: text), let lo = AttributedString.Index(r.lowerBound, within: a), let hi = AttributedString.Index(r.upperBound, within: a) else { continue }
            a[lo..<hi][Attr.Background.self] = h == current ? Color.yellow.opacity(0.9) : Color.yellow.opacity(0.4)
            if h == current { a[lo..<hi][Attr.Foreground.self] = .black }
        }
        return a
    }
}

/// The latest keyword alert on the capture screen (#53): the word and when it was said. Tap it to see the line; the cross dismisses it.
struct KeywordAlertChip: View {
    let alert: KeywordAlerts.Alert
    let onShow: () -> Void
    let onDismiss: () -> Void
    private var title: String { L("alerts_heard", alert.keywords.joined(separator: ", "), Export.mmss(alert.startSec)) }

    var body: some View {
        HStack(spacing: 0) {
            Button(action: onShow) {
                Label { Text(alert.keywords.joined(separator: ", ") + " · " + Export.mmss(alert.startSec)).font(.footnote.weight(.semibold)).lineLimit(1) }
                    icon: { Image(systemName: "bell.fill") }
                    .padding(.leading, 14).padding(.trailing, 6).frame(minHeight: 44)
            }
            .accessibilityLabel(title).accessibilityHint(L("alerts_show_line"))
            .accessibilityIdentifier("alert-chip")
            Button(action: onDismiss) { Image(systemName: "xmark").font(.footnote.weight(.bold)).frame(minWidth: 44, minHeight: 44) }
                .accessibilityLabel(L("alerts_dismiss"))
        }
        .buttonStyle(.plain)
        .foregroundStyle(Vox.ink)
        .background(.regularMaterial, in: Capsule())
        .overlay(Capsule().stroke(Vox.accent.opacity(0.6), lineWidth: 1))
        .shadow(radius: 3, y: 1)
        .padding(.top, 8)
        .onAppear { AccessibilityNotification.Announcement(title).post() }
    }
}
