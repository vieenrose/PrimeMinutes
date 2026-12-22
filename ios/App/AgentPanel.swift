import SwiftUI

/// Live state of the meeting-reading agent, folded from `AgentEvent`s (port of Android's AgentUiState).
@MainActor final class AgentUi: ObservableObject {
    struct Step: Identifiable {
        let id = UUID()
        var window: Int
        var restart = false
        var tokens = 0
        var reading = false
        var done = false
        var ms = 0
        var kept = 0
        var dropped = 0
        var ctxBefore = 0
        var ctxAfter = 0
    }
    struct LogLine: Identifiable { let id = UUID(); let prefix: String; let text: String; let dropped: Bool }

    @Published var state: AgentState?
    @Published var phase: SummaryPhase = .idle
    @Published var partIndex: Int = 1
    @Published var totalPartsEst: Int = 1
    @Published var readerDeferred: Bool = false
    @Published var prefilledChars: Int = 0
    @Published var totalChars: Int = 0
    @Published var prefillTokens: Int = 0
    @Published var liveTitle: String? = nil
    @Published var completedParts: [String] = []
    @Published var streamingSettledBlocks: [String] = []
    @Published var streamingTail: String = ""
    @Published var runSummaryMeta: SummaryRunMeta? = nil
    @Published var isPrime8: Bool = false
    @Published var failureReason: String? = nil
    var resummarizeBackupSummary: String? = nil
    var resummarizeBackupTitle: String? = nil
    @Published var notesSoFar = 0
    @Published var reply = ""
    @Published var ctxTokens = 0
    @Published var windowMax = OnePassCard.defaultContext
    @Published var ctxMax = OnePassCard.defaultContext
    @Published var notes: [Note] = []
    @Published var steps: [Step] = []
    @Published var log: [LogLine] = []
    var wholeTranscript = true

    var working: Bool { state != nil && state != .done }
    var windowsRead: Int { steps.filter { !$0.restart && $0.done }.count }

    func reset() { state = nil; phase = .idle; partIndex = 1; totalPartsEst = 1; readerDeferred = false; prefilledChars = 0; totalChars = 0; prefillTokens = 0; liveTitle = nil; completedParts = []; streamingSettledBlocks = []; streamingTail = ""; runSummaryMeta = nil; isPrime8 = false; failureReason = nil; resummarizeBackupSummary = nil; resummarizeBackupTitle = nil; reply = ""; ctxTokens = 0; notesSoFar = 0; notes = []; steps = []; log = [] }

    func beginResummarize(summary: String, title: String) {
        reset()
        resummarizeBackupSummary = summary
        resummarizeBackupTitle = title
        phase = .loadingModel
    }

    func rollbackResummarize() -> (summary: String, title: String)? {
        defer { resummarizeBackupSummary = nil; resummarizeBackupTitle = nil }
        guard let s = resummarizeBackupSummary, let t = resummarizeBackupTitle else { return nil }
        return (s, t)
    }

    func apply(_ e: AgentEvent) {
        switch e {
        case let .state(s, window, ctx, n, wMax, cMax):
            if s == .starting { reset() }
            if ctx > 0 { ctxTokens = ctx }
            if wMax > 0 { windowMax = wMax }
            if cMax > 0 { ctxMax = cMax }
            if window > 0 && !steps.contains(where: { !$0.restart && $0.window == window }) { steps.append(Step(window: window)) }
            if s == .reading { reply = ""; edit { $0.reading = true } }
            if s == .starting && phase == .idle { phase = .loadingModel }
            else if s == .listening && !readerDeferred && (phase == .idle || phase == .loadingModel) { phase = .listeningLive }
            notesSoFar = n; state = s
        case let .fed(window, what, tokens, ms, ctx):
            if window > 0 && !steps.contains(where: { !$0.restart && $0.window == window }) { steps.append(Step(window: window)) }
            ctxTokens = ctx
            if what == "segment" { edit { $0.tokens += tokens }; prefilledChars += tokens; prefillTokens = max(prefillTokens, ctx) }
            add("▸", "\(what) · \(tokens) tok · \(String(format: "%.1f", Double(ms) / 1000)) s · ctx \(ctx)")
        case let .turnToken(_, piece): reply += piece
        case let .turnDone(window, _, kept, ms):
            edit { $0.reading = false; $0.done = true; $0.ms = ms }
            add("✎", "window \(window) · \(String(format: "%.1f", Double(ms) / 1000)) s · +\(kept) notes")
        case let .noteKept(n):
            notes.append(n); edit { $0.kept += 1 }; add("+", ReaderProtocol.render(n))
        case let .noteDropped(_, line, reason):
            edit { $0.dropped += 1 }; add("×", "\("\(reason)") · \(line)", dropped: true)
        case let .restart(count, before, after):
            ctxTokens = after
            steps.append(Step(window: 0, restart: true, done: true, ctxBefore: before, ctxAfter: after))
            add("↺", "#\(count) · ctx \(before) → \(after)")
        case let .runStarted(p8):
            isPrime8 = p8
            phase = .loadingModel
        case let .phase(p, part, total, deferred, prefilled, totalC, prefillTok):
            phase = p
            partIndex = max(1, part)
            totalPartsEst = max(1, total)
            if deferred { readerDeferred = true }
            if prefilled > 0 { prefilledChars = prefilled }
            if totalC > 0 { totalChars = totalC }
            if prefillTok > 0 { prefillTokens = prefillTok }
        case let .titleReady(t):
            liveTitle = t
        case let .partReady(part, total, cleanMarkdown):
            totalPartsEst = max(totalPartsEst, total)
            let idx = max(0, part - 1)
            while completedParts.count <= idx { completedParts.append("") }
            completedParts[idx] = cleanMarkdown
            streamingSettledBlocks = []
            streamingTail = ""
        case let .streamUpdate(part, settled, tail, _):
            partIndex = max(1, part)
            streamingSettledBlocks = settled
            streamingTail = tail
        case let .runCompleted(elapsedMs, partsCount, modelLabel, p8):
            phase = .done
            isPrime8 = p8
            resummarizeBackupSummary = nil
            resummarizeBackupTitle = nil
            runSummaryMeta = SummaryRunMeta(
                partsCount: partsCount,
                elapsedMs: elapsedMs,
                modelLabel: modelLabel,
                prefillTokens: prefillTokens,
                readerDeferred: readerDeferred,
                isPrime8: p8,
                phaseTimings: []
            )
        }
    }
    private func edit(_ f: (inout Step) -> Void) { if let i = steps.lastIndex(where: { !$0.restart }) { f(&steps[i]) } }
    private func add(_ p: String, _ t: String, dropped: Bool = false) {
        log.append(LogLine(prefix: p, text: t, dropped: dropped)); if log.count > 200 { log.removeFirst(log.count - 200) }
    }
}

struct AgentPanel: View {
    @ObservedObject var agent: AgentUi
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    headerCard
                    timelineCard
                    Vox.micro(L("pipeline_transcript_via", "X-ASR", L("pipeline_diar_nemotron")))
                }
                .padding(Vox.gutter)
            }
            .navigationTitle(L("summary_run_info_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(L("done")) { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
    }

    private var headerCard: some View {
        HStack(spacing: 10) {
            Dot(color: phaseColor(agent.phase), pulsing: isActivePhase(agent.phase))
            VStack(alignment: .leading, spacing: 2) {
                Text(L("summary_run_info_header")).font(.headline)
                if let model = agent.runSummaryMeta?.modelLabel, !model.isEmpty {
                    Text(model).font(.caption).foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 0)
            Text(L("summary_offline_badge"))
                .font(.caption.weight(.medium))
                .foregroundStyle(.secondary)
                .padding(.horizontal, 8).padding(.vertical, 3)
                .background(Color(.tertiarySystemFill), in: Capsule())
        }
        .padding(12)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: Vox.radiusMD))
    }

    private var timelineCard: some View {
        let isPrime8 = agent.isPrime8 || (agent.runSummaryMeta?.isPrime8 ?? false)
        return VStack(alignment: .leading, spacing: 12) {
            timelineRow(
                title: L("timeline_step_transcribed"),
                detail: agent.phase == .transcribing ? L("phase_chip_transcribing") : nil,
                state: stepState(for: .transcribing)
            )
            timelineRow(
                title: L("timeline_step_prefilled"),
                detail: prefillDetail,
                state: stepState(for: .prefilling)
            )
            if isPrime8 {
                timelineRow(title: L("timeline_step_title"), detail: nil, state: stepState(for: .generatingTitle))
                timelineRow(title: L("timeline_step_writing"), detail: writingDetail, state: stepState(for: .writingSummary))
            } else {
                timelineRow(title: L("timeline_step_writing"), detail: writingDetail, state: stepState(for: .writingSummary))
                timelineRow(title: L("timeline_step_title"), detail: nil, state: stepState(for: .generatingTitle))
            }
            if agent.phase == .done, let meta = agent.runSummaryMeta {
                Divider()
                HStack {
                    Text(L("timeline_total_duration", max(1, meta.elapsedMs / 1000)))
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(.secondary)
                    Spacer()
                }
            }
        }
        .padding(14)
        .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: Vox.radiusMD))
    }

    private var prefillDetail: String? {
        if agent.readerDeferred { return L("timeline_deferred_low_ram") }
        if agent.prefillTokens > 0 { return L("timeline_prefill_meta", max(1, agent.totalPartsEst), agent.prefillTokens) }
        return nil
    }

    private var writingDetail: String? {
        if agent.phase == .writingSummary && agent.totalPartsEst > 1 {
            return L("summary_line_streaming_part", agent.partIndex, agent.totalPartsEst)
        }
        return nil
    }

    private enum StepState { case pending, active, done, failed }

    private func stepState(for step: SummaryPhase) -> StepState {
        if agent.phase == .done || (agent.phase == .idle && agent.state == .done) { return .done }
        if agent.phase == .failed {
            if step == .writingSummary || step == .generatingTitle { return .failed }
            return .done
        }
        if agent.phase == .cancelled { return .pending }

        let normalizedCurrent: SummaryPhase
        switch agent.phase {
        case .idle, .transcribing, .deferredLowRam: normalizedCurrent = .transcribing
        case .loadingModel, .listeningLive, .prefilling: normalizedCurrent = .prefilling
        case .structuring, .writingSummary: normalizedCurrent = .writingSummary
        case .generatingTitle: normalizedCurrent = .generatingTitle
        case .finalizing, .done: normalizedCurrent = .done
        case .failed, .cancelled: normalizedCurrent = .transcribing
        }

        if normalizedCurrent == step { return .active }
        let isPrime8 = agent.isPrime8 || (agent.runSummaryMeta?.isPrime8 ?? false)
        let order: [SummaryPhase] = isPrime8
            ? [.transcribing, .prefilling, .generatingTitle, .writingSummary, .done]
            : [.transcribing, .prefilling, .writingSummary, .generatingTitle, .done]
        guard let cur = order.firstIndex(of: normalizedCurrent), let target = order.firstIndex(of: step) else { return .pending }
        return cur > target ? .done : .pending
    }

    private func timelineRow(title: String, detail: String?, state: StepState) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Group {
                switch state {
                case .done: Image(systemName: "checkmark.circle.fill").voxFore(Vox.success)
                case .active: ProgressView().controlSize(.small)
                case .pending: Image(systemName: "circle").foregroundStyle(.tertiary)
                case .failed: Image(systemName: "exclamationmark.circle.fill").voxFore(Vox.danger)
                }
            }
            .frame(width: 18, height: 18)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.subheadline.weight(state == .active ? .semibold : .regular))
                if let detail, !detail.isEmpty { Text(detail).font(.caption).foregroundStyle(.secondary) }
            }
            Spacer(minLength: 0)
        }
    }

    static func phaseColor(_ p: SummaryPhase) -> Color {
        switch p {
        case .done: Vox.success.color
        case .failed: Vox.danger.color
        case .deferredLowRam: Vox.warning.color
        case .idle, .cancelled: .secondary
        default: .accentColor
        }
    }

    static func isActivePhase(_ p: SummaryPhase) -> Bool {
        switch p {
        case .idle, .done, .failed, .cancelled: false
        default: true
        }
    }

    func phaseColor(_ p: SummaryPhase) -> Color { Self.phaseColor(p) }
    func isActivePhase(_ p: SummaryPhase) -> Bool { Self.isActivePhase(p) }
}

private struct Dot: View {
    let color: Color; let pulsing: Bool
    @State private var lit = false
    var body: some View {
        Circle().fill(color).frame(width: 8, height: 8)
            .opacity(pulsing ? (lit ? 0.35 : 1) : 1)
            .onChange(of: pulsing, initial: true) { _, active in
                if active {
                    withAnimation(.easeInOut(duration: 0.9).repeatForever(autoreverses: true)) { lit = true }
                } else {
                    withAnimation(.default) { lit = false }
                }
            }
            .accessibilityHidden(true)
    }
}

struct DockedStrip<Leading: View, Content: View, Trailing: View>: View {
    @ViewBuilder var leading: Leading
    @ViewBuilder var content: Content
    @ViewBuilder var trailing: Trailing
    init(@ViewBuilder leading: () -> Leading, @ViewBuilder content: () -> Content, @ViewBuilder trailing: () -> Trailing = { EmptyView() }) {
        self.leading = leading(); self.content = content(); self.trailing = trailing()
    }
    var body: some View {
        HStack(spacing: 10) {
            leading
            content
            Spacer(minLength: 0)
            trailing
            Image(systemName: "chevron.right").font(.caption.weight(.semibold)).foregroundStyle(.tertiary).accessibilityHidden(true)
        }
        .frame(minHeight: 44).padding(.horizontal, Vox.gutterWide)
        .overlay(alignment: .top) { Divider() }
        .contentShape(Rectangle())
    }
}

/// The reader's status pinned above the recording controls: one quiet line until the first notes, then a card with
/// the latest three (one line each). Tapping it opens the full Agent panel.
struct AgentStrip: View {
    @ObservedObject var agent: AgentUi

    var body: some View {
        if agent.phase != .idle || agent.state != nil {
            DockedStrip {
                Dot(color: AgentPanel.phaseColor(agent.phase), pulsing: AgentPanel.isActivePhase(agent.phase))
            } content: {
                HStack(spacing: 6) {
                    Text(stripCopy)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                    if agent.totalPartsEst > 1 && (agent.phase == .writingSummary || agent.phase == .listeningLive) {
                        Text(L("capture_part_pill", agent.partIndex, agent.totalPartsEst))
                            .font(.caption2.weight(.medium))
                            .foregroundStyle(.secondary)
                            .padding(.horizontal, 6).padding(.vertical, 2)
                            .background(Color(.tertiarySystemFill), in: Capsule())
                    }
                }
            }
        }
    }

    private var stripCopy: String {
        switch agent.phase {
        case .loadingModel:
            return L("capture_strip_loading")
        case .deferredLowRam:
            return L("capture_strip_low_ram")
        case .listeningLive:
            if agent.partIndex > 1 { return L("capture_strip_listening_part", agent.partIndex) }
            return agent.prefilledChars > 0 ? L("capture_strip_listening") : L("capture_strip_ready")
        case .writingSummary:
            return L("capture_strip_writing_part", agent.partIndex)
        case .transcribing:
            return agent.readerDeferred ? L("capture_strip_low_ram") : L("capture_strip_ready")
        case .prefilling:
            return L("summary_line_prefilling")
        case .structuring:
            return L("summary_line_structuring")
        case .generatingTitle:
            return L("summary_line_naming")
        case .finalizing:
            return L("top_status_finalizing")
        case .done:
            return L("phase_chip_done")
        case .failed:
            return L("phase_chip_failed")
        case .idle, .cancelled:
            return L("capture_strip_ready")
        }
    }
}
