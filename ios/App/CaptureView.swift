import SwiftUI
import UIKit
import os

/// Live recording screen: a toolbar with the recording pill (pulsing dot + elapsed time) and a ⋯ menu, a warning
/// banner only when something needs attention (heat, memory, storage) or when the meters are pinned from the menu, a
/// Voice-Memos waveform, the live transcript filling the screen from the top, the AI-notes line/card, then the
/// round stop button with 下一場 beside it. No pause (a meeting is recorded whole).
struct CaptureView: View {
    @ObservedObject var m: Model
    private static let palette = speakerPalette
    @AppStorage("captureShowMeters") private var showMeters = false
    @StateObject private var health = CaptureHealth()
    @State private var agentOpen = false
    @State private var following = true
    /// Find in the live transcript (#54): its own state, apart from a saved meeting's search.
    @StateObject private var search = CaptureSearchState()
    private let visible = VisibleLines()
    /// Name and keyword alerts (#53): the chip, and the jumps a chip or a notification asks for.
    @ObservedObject private var alerts = KeywordAlerts.shared
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        let found = findResult
        return NavigationStack {
            VStack(spacing: 0) {
                if m.capture.offline { offlineBanner }
                if let w = warning { banner(w) }
                else if showMeters { HwStatusLine(force: true).padding(.vertical, 6).frame(maxWidth: .infinity) }
                WaveformStrip(meter: m.capture.meter).frame(height: 40).padding(.horizontal, Vox.gutterWide).padding(.vertical, 8)
                if search.isOpen {
                    CaptureFindBar(search: search, result: found, fromLine: { visible.lastIndex(in: m.screen.lines) }, onClose: closeFind)
                }
                transcript(found)
                if Prefs.summarizerSupported && !m.capture.offline {
                    AgentStrip(agent: m.screen.agent)
                        .environment(\.speakerRefs, { [known = Set(m.screen.lines.map(\.speaker))] t in
                            SpeakerRefs.resolveNeutral(t, named: { _ in nil }, known: known.isEmpty ? nil : known) })
                        .onTapGesture { agentOpen = true }
                        .accessibilityAddTraits(.isButton)
                }
                controls
                    .overlay(alignment: .top) { ToastHost(bottom: 8).alignmentGuide(.top) { $0[.bottom] } }
            }
            .background(Vox.bg)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button { search.isOpen ? closeFind() : openFind() } label: {
                        Image(systemName: search.isOpen ? "magnifyingglass.circle.fill" : "magnifyingglass").frame(minWidth: 44, minHeight: 44)
                    }
                    .accessibilityLabel(L("capture_find_cd")).accessibilityIdentifier("capture-find")
                }
                ToolbarItem(placement: .principal) { pill }
                ToolbarItem(placement: .topBarTrailing) {
                    Menu {
                        Toggle(L("menu_show_meters"), isOn: $showMeters)
                    } label: { Image(systemName: "ellipsis.circle").accessibilityLabel(L("cd_more")) }
                }
            }
            .navigationBarTitleDisplayMode(.inline)
            .sheet(isPresented: $agentOpen) {
                AgentPanel(agent: m.screen.agent)
            }
        }
        .onAppear { health.start(); alerts.captureShown(true) }.onDisappear { health.stop(); alerts.captureShown(false) }
        .task { await alerts.refreshAuthorization() }
        // The 繁/简 fold loads off the main thread the first time the find bar opens (OpenCC reads its dictionaries): matching uses it from then on.
        .task(id: search.isOpen) {
            guard search.isOpen else { return }
            await Task.detached(priority: .userInitiated) { _ = PeopleStore.fold("預算") }.value
            search.useScript { PeopleStore.fold($0) }
        }
        .onChange(of: scenePhase) { _, p in if p == .active { alerts.withdrawNotification() } }   // back in the app: its chip shows what buzzed
        // VoiceOver hears start-up progress and errors (models loading, mic error) without hunting for them.
        .onChange(of: m.screen.status) { _, s in
            if m.capture.elapsed == 0, !s.isEmpty { AccessibilityNotification.Announcement(s).post() }
        }
        .onChange(of: warning) { _, w in if let w { AccessibilityNotification.Announcement(L(w.key)).post() } }
    }

    /// A lost microphone outranks heat, memory and storage.
    private var warning: CaptureHealth.Warning? { m.capture.micInterrupted ? .mic : health.warning }

    /// Recording dot + elapsed time; before the first audio (elapsed 0) the status (e.g. models loading) instead.
    private var pill: some View {
        let starting = m.capture.elapsed == 0 && !m.screen.status.isEmpty
        return HStack(spacing: 8) {
            RecDot()
            Text(starting ? m.screen.status : Export.mmss(Double(m.capture.elapsed)))
                .font(.headline.monospacedDigit()).lineLimit(1).minimumScaleFactor(0.6)
                .dynamicTypeSize(...DynamicTypeSize.accessibility1)
        }
        .padding(.horizontal, 14).padding(.vertical, 6)
        .background(Color(.secondarySystemFill), in: Capsule())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(L("a11y_rec_pill", Export.mmss(Double(m.capture.elapsed))))
        .accessibilityAddTraits(.updatesFrequently)
    }

    private var offlineBanner: some View {
        Label(L("capture_offline_banner"), systemImage: "waveform.badge.exclamationmark").font(.footnote.weight(.semibold))
            .foregroundStyle(Vox.warning.color)
            .padding(10).frame(maxWidth: .infinity, alignment: .leading)
            .background(Vox.warning.color.opacity(0.12), in: RoundedRectangle(cornerRadius: Vox.radiusMD))
            .padding(.horizontal, Vox.gutterWide).padding(.top, 4)
            .accessibilityElement(children: .combine).accessibilityIdentifier("offlineBanner")
    }

    private func banner(_ w: CaptureHealth.Warning) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Label(L(w.key), systemImage: "exclamationmark.triangle.fill").font(.footnote.weight(.semibold))
            HwStatusLine(force: true)
        }
        .foregroundStyle(Vox.warning.color)
        .padding(10).frame(maxWidth: .infinity, alignment: .leading)
        .background(Vox.warning.color.opacity(0.12), in: RoundedRectangle(cornerRadius: Vox.radiusMD))
        .padding(.horizontal, Vox.gutterWide).padding(.top, 4)
        .accessibilityElement(children: .combine)
    }

    /// The find matches in the lines on screen (only while the bar is open). Read on each snapshot: the engine keeps its folds.
    private var findResult: LiveSearchResult { search.isOpen ? search.results(m.screen.lines.map(\.text)) : .none }

    private func openFind() { search.open(follow: following); following = false }   // new words must not yank the viewport while the user reads a match
    private func closeFind() {
        following = search.close()
        if following { resumeTick += 1 }   // following again: back to the newest words
    }
    @State private var resumeTick = 0

    private func scroll(_ proxy: ScrollViewProxy, to id: UUID, anchor: UnitPoint) {
        if reduceMotion { proxy.scrollTo(id, anchor: anchor) } else { withAnimation { proxy.scrollTo(id, anchor: anchor) } }
    }

    /// Scroll to the line a keyword alert was heard on (its chip, or its notification). Following stops (it would scroll straight
    /// back down), and with the find bar open closing it must not resume following either (`keepPaused`).
    private func showAlertLine(_ proxy: ScrollViewProxy, sec: Double) {
        let i = KeywordAlertMatcher.lineAt(m.screen.lines, sec)
        guard i >= 0 else { return }
        following = false
        if search.isOpen { search.keepPaused() }
        scroll(proxy, to: m.screen.lines[i].id, anchor: .top)
    }

    private func transcript(_ result: LiveSearchResult) -> some View {
        let lineIndex: [UUID: Int] = search.isOpen ? Dictionary(m.screen.lines.enumerated().map { ($1.id, $0) }, uniquingKeysWith: { a, _ in a }) : [:]
        return ScrollViewReader { proxy in
            ScrollView {
                // Top-aligned: lines start under the waveform and push down until they fill, then the view follows.
                LazyVStack(alignment: .leading, spacing: TranscriptStyle.stackSpacing) {
                    if m.screen.lines.isEmpty && !m.capture.offline {
                        HStack(spacing: 8) {
                            ProgressView().controlSize(.small)
                            Text(L("capture_listening_hint")).foregroundStyle(.secondary)
                        }
                        if m.capture.elapsed == 0, !m.screen.status.isEmpty {
                            Text(m.screen.status).font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                    ForEach(Array(m.screen.lines.enumerated()), id: \.element.id) { i, l in
                        let c = Self.palette[max(0, l.speaker) % Self.palette.count]
                        VStack(alignment: .leading, spacing: TranscriptStyle.textSpacing) {
                            HStack(spacing: TranscriptStyle.headerSpacing) {
                                Text(L("speaker_n", max(0, l.speaker) + 1)).transcriptSpeaker(c)
                                Text(Export.mmss(l.start)).transcriptTime()
                            }
                            lineText(l, result, lineIndex, cut: i + 1 < m.screen.lines.count && SoftConnector.continues(l.text, end: l.end, nextStart: m.screen.lines[i + 1].start))
                        }
                        .padding(.vertical, TranscriptStyle.rowPadding())
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .id(l.id)
                        .accessibilityElement(children: .combine)
                        .onAppear { visible.appear(l.id) }.onDisappear { visible.disappear(l.id) }
                    }
                    Color.clear.frame(height: 1).id("end")
                        .onAppear { if !search.isOpen { following = true } }   // the user scrolled back to the bottom (the find bar keeps following paused)
                }
                .padding(.horizontal, Vox.gutterWide).padding(.top, 4)
            }
            // Only a real drag up stops following: a layout change (notes card growing, meters shown) that pushes
            // the end marker out of view must not, so there is no onDisappear on it.
            .simultaneousGesture(DragGesture(minimumDistance: 8).onChanged { g in if g.translation.height > 0 { following = false } })
            .background(GeometryReader { g in
                Color.clear.onChange(of: g.size.height) { _, _ in
                    if following { proxy.scrollTo("end", anchor: .bottom) }   // viewport resized while following: stay pinned
                }
            })
            .overlay(alignment: .bottom) {
                if !following && !m.screen.lines.isEmpty {
                    Button { if !search.isOpen { following = true }; withAnimation { proxy.scrollTo("end", anchor: .bottom) } } label: {
                        Label(L("capture_jump_latest"), systemImage: "arrow.down").font(.footnote.weight(.semibold))
                    }
                    .buttonStyle(.voxProminent).buttonBorderShape(.capsule).controlSize(.small).padding(.bottom, 8)
                }
            }
            .onChange(of: m.screen.lines.last?.text) { _, _ in
                if following { withAnimation { proxy.scrollTo("end", anchor: .bottom) } }
            }
            // Name and keyword alerts (#53): the chip over the transcript, and the jumps its tap or a notification asks for.
            .overlay(alignment: .top) {
                if let a = alerts.latest {
                    KeywordAlertChip(alert: a, onShow: { showAlertLine(proxy, sec: a.startSec) }, onDismiss: { alerts.dismiss(a) }).id(a.id)
                }
            }
            .onChange(of: alerts.jump) { _, j in
                guard let j else { return }
                showAlertLine(proxy, sec: j.sec); alerts.consume(j)
            }
            // Find (#54): a step or a new query brings the current match into view (instantly under Reduce Motion); a snapshot never does.
            .onChange(of: search.jumps) { _, _ in
                guard search.isOpen, let h = findResult.currentHit, m.screen.lines.indices.contains(h.line) else { return }
                scroll(proxy, to: m.screen.lines[h.line].id, anchor: .center)
            }
            .onChange(of: resumeTick) { _, _ in
                if reduceMotion { proxy.scrollTo("end", anchor: .bottom) } else { withAnimation { proxy.scrollTo("end", anchor: .bottom) } }
            }
            .onAppear {
                if let j = alerts.jump { showAlertLine(proxy, sec: j.sec); alerts.consume(j) }
            }
        }
    }

    /// A transcript line's text, its find matches marked while the bar is open.
    @ViewBuilder private func lineText(_ l: Utterance, _ result: LiveSearchResult, _ lineIndex: [UUID: Int], cut: Bool) -> some View {
        let hits = lineIndex[l.id].map { result.hits(in: $0) } ?? []
        var a = hits.isEmpty ? AttributedString(l.text) : AttributedString.marked(l.text, hits: hits, current: result.currentHit)
        if cut { a.append(AttributedString.softCut) }
        return Text(a).transcriptText()
    }

    @AppStorage("splitHintSeen") private var splitHintSeen = false
    private var controls: some View {
        VStack(spacing: 8) {
        if !splitHintSeen {
            Text(L("capture_split_hint")).font(.footnote).foregroundStyle(Vox.ink2).multilineTextAlignment(.center)
                .accessibilityIdentifier("splitHint")
        }
        ViewThatFits(in: .horizontal) {
            HStack(alignment: .center) {
                markButton(oneLine: true).frame(maxWidth: .infinity)
                stopButton
                nextTalkButton(oneLine: true).frame(maxWidth: .infinity)
            }
            // Large type on a narrow phone: the side buttons get their own full-width rows.
            VStack(spacing: 8) {
                stopButton
                markButton(oneLine: false)
                nextTalkButton(oneLine: false)
            }
        }
        }
        .padding(.horizontal, Vox.gutterWide).padding(.top, 10).padding(.bottom, Vox.inset)
    }

    private var stopButton: some View {
        Button { Haptics.toggle(false); m.capture.toggleRecord() } label: {
            VStack(spacing: 6) {
                ZStack {
                    Circle().stroke(Color(.separator), lineWidth: 4).frame(width: 72, height: 72)
                    RoundedRectangle(cornerRadius: 6).fill(Vox.record).frame(width: 30, height: 30)
                }
                Text(L("capture_stop")).font(.caption).foregroundStyle(.primary).lineLimit(2).multilineTextAlignment(.center)
            }
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(L("cd_capture_stop")).accessibilityAddTraits(.isButton)
    }

    private func nextTalkButton(oneLine: Bool) -> some View {
        Button { Haptics.toggle(true); splitHintSeen = true; m.capture.nextTalk() } label: {
            sideLabel(Text(L("capture_next_talk")), oneLine: oneLine)
        }
        .accessibilityLabel(L("cd_next_talk")).accessibilityIdentifier("splitAndNext")
    }

    /// 標記重點: one tap pins the current moment; opposite 分段另存, same size.
    private func markButton(oneLine: Bool) -> some View {
        Button {
            guard let t = m.capture.mark() else { return }
            Haptics.success()
            Toasts.shared.push("bookmark", L("toast_bookmark", Export.mmss(t)), seconds: 2)
        } label: {
            sideLabel(Label(L("capture_bookmark"), systemImage: m.capture.bookmarkCount > 0 ? "bookmark.fill" : "bookmark").labelStyle(.titleAndIcon), oneLine: oneLine)
        }
        .accessibilityLabel(L("cd_capture_bookmark", m.capture.bookmarkCount)).accessibilityIdentifier("bookmark")
    }

    /// `oneLine`: ideal width, so ViewThatFits sees when the row no longer fits; else full width, wrapping.
    private func sideLabel(_ content: some View, oneLine: Bool) -> some View {
        content.font(.body).multilineTextAlignment(.center)
            .lineLimit(oneLine ? 1 : nil).fixedSize(horizontal: oneLine, vertical: !oneLine)
            .padding(.horizontal, 12).frame(minWidth: 44, maxWidth: oneLine ? nil : .infinity, minHeight: 44)
            .overlay(RoundedRectangle(cornerRadius: Vox.radiusButton).stroke(Vox.hairline, lineWidth: 1))
            .contentShape(Rectangle())
    }
}

/// The red recording dot: pulses 1 → 0.25 over 1.2 s, static under Reduce Motion.
private struct RecDot: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var dim = false
    var body: some View {
        Circle().fill(Vox.record).frame(width: 10, height: 10).opacity(dim ? 0.25 : 1)
            .onAppear { if !reduceMotion { withAnimation(.easeInOut(duration: 0.6).repeatForever(autoreverses: true)) { dim = true } } }
    }
}

/// Voice-Memos style level strip: bars scroll right → left, one per 50 ms, redrawn at 20 Hz from `LevelMeter`.
/// Older bars fade; silence is a flat line. Hidden from VoiceOver (decoration).
struct WaveformStrip: View {
    let meter: LevelMeter
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    var body: some View {
        TimelineView(.periodic(from: .now, by: reduceMotion ? 0.25 : 0.05)) { tl in
            // The Canvas only redraws when its closure reads the timeline's date: reading the meter alone (a reference
            // type) left the first frame on screen, a flat strip.
            Canvas { ctx, size in
                _ = tl.date
                let bars = meter.bars(), n = bars.count
                let step = size.width / CGFloat(n), w = max(1.5, step * 0.55)
                for (i, v) in bars.enumerated() {
                    let h = max(3, CGFloat(v) * size.height)
                    let r = CGRect(x: CGFloat(i) * step + (step - w) / 2, y: (size.height - h) / 2, width: w, height: h)
                    let old = i < n * 35 / 100
                    ctx.fill(Path(roundedRect: r, cornerRadius: w / 2), with: .color(Vox.record.opacity(old ? 0.35 : 1)))
                }
            }
        }
        .accessibilityHidden(true)
    }
}

/// Watches what can spoil a recording: heat (thermal state ≥ serious), memory (< 300 MB of headroom before the app's jetsam limit; the
/// spec's "< 10 % of RAM" would fire all the time while E4B is resident) and
/// storage (< 500 MB). A warning stays up 30 s after recovery so it does not flicker.
@MainActor final class CaptureHealth: ObservableObject {
    enum Warning: Equatable {
        case heat, memory, storage, mic
        var key: String { switch self { case .mic: return "capture_warn_mic"; case .heat: return "capture_warn_heat"; case .memory: return "capture_warn_memory"; case .storage: return "capture_warn_storage" } }
    }
    @Published private(set) var warning: Warning?
    private var task: Task<Void, Never>?
    private var clearAt: Date?
    func start() {
        task?.cancel()
        task = Task { while !Task.isCancelled { check(); try? await Task.sleep(nanoseconds: 5_000_000_000) } }
    }
    func stop() { task?.cancel() }
    private func check() {
        let now = current()
        if let now { warning = now; clearAt = nil }
        else if warning != nil {
            if let t = clearAt { if Date() >= t { warning = nil; clearAt = nil } } else { clearAt = Date().addingTimeInterval(30) }
        }
    }
    private func current() -> Warning? {
        let t = ProcessInfo.processInfo.thermalState
        if t == .serious || t == .critical { return .heat }
        let avail = os_proc_available_memory()
        if avail > 0, avail < 300 * 1_048_576 { return .memory }
        let home = URL(fileURLWithPath: NSHomeDirectory())
        if let free = try? home.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage,
           free > 0, free < 500_000_000 { return .storage }
        return nil
    }
}
