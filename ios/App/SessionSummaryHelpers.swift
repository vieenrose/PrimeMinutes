import SwiftUI
import UIKit

/// SessionView summary-tab views, extracted verbatim from SessionView to keep the
/// whole-module solver under its ceiling. Same-module structs taking plain values
/// and closures; SessionView keeps thin forwarders with identical parameters.
struct SessionSummaryTab: View {
    let session: Session
    let busy: Bool
    let showActions: Bool
    let showProcess: Bool
    let palette: [Color]
    let names: [(String, Color)]
    let refs: (String) -> String
    let playerAvailable: Bool
    let onSeekPlay: (Double) -> Void
    let onCopySummary: () -> Void
    let onEditSummary: () -> Void
    let onCopyActions: () -> Void
    let onEditActions: () -> Void
    let onToggleProcess: () -> Void
    let notesSection: (String, [String]) -> AnyView
    /// A run is reading this meeting (LiveJobView): the status line says so and shows from the start (Android AgentStatusLine).
    var running = false
    var agent: AgentUi? = nil
    var onRetrySummary: (() -> Void)? = nil
    var body: some View {
        if let agent {
            ObservedSessionSummaryBody(
                agent: agent,
                session: session,
                busy: busy,
                palette: palette,
                names: names,
                refs: refs,
                playerAvailable: playerAvailable,
                onSeekPlay: onSeekPlay,
                onCopySummary: onCopySummary,
                onEditSummary: onEditSummary,
                onToggleProcess: onToggleProcess,
                notesSection: notesSection,
                running: running,
                onRetrySummary: onRetrySummary
            )
        } else {
            StaticSessionSummaryBody(
                agent: nil,
                session: session,
                busy: busy,
                palette: palette,
                names: names,
                refs: refs,
                playerAvailable: playerAvailable,
                onSeekPlay: onSeekPlay,
                onCopySummary: onCopySummary,
                onEditSummary: onEditSummary,
                onToggleProcess: onToggleProcess,
                notesSection: notesSection,
                running: running,
                onRetrySummary: onRetrySummary
            )
        }
    }
}

private struct ObservedSessionSummaryBody: View {
    @ObservedObject var agent: AgentUi
    let session: Session
    let busy: Bool
    let palette: [Color]
    let names: [(String, Color)]
    let refs: (String) -> String
    let playerAvailable: Bool
    let onSeekPlay: (Double) -> Void
    let onCopySummary: () -> Void
    let onEditSummary: () -> Void
    let onToggleProcess: () -> Void
    let notesSection: (String, [String]) -> AnyView
    let running: Bool
    let onRetrySummary: (() -> Void)?

    var body: some View {
        StaticSessionSummaryBody(
            agent: agent,
            session: session,
            busy: busy,
            palette: palette,
            names: names,
            refs: refs,
            playerAvailable: playerAvailable,
            onSeekPlay: onSeekPlay,
            onCopySummary: onCopySummary,
            onEditSummary: onEditSummary,
            onToggleProcess: onToggleProcess,
            notesSection: notesSection,
            running: running,
            onRetrySummary: onRetrySummary
        )
    }
}

private struct StaticSessionSummaryBody: View {
    let agent: AgentUi?
    let session: Session
    let busy: Bool
    let palette: [Color]
    let names: [(String, Color)]
    let refs: (String) -> String
    let playerAvailable: Bool
    let onSeekPlay: (Double) -> Void
    let onCopySummary: () -> Void
    let onEditSummary: () -> Void
    let onToggleProcess: () -> Void
    let notesSection: (String, [String]) -> AnyView
    let running: Bool
    let onRetrySummary: (() -> Void)?

    var body: some View {
        VStack(spacing: 12) {
            // Redesign: one AI status line (Details opens the Summary Run Info sheet) instead of the agent card.
            if running || agent?.phase == .failed || agent?.runSummaryMeta != nil || (!session.summary.isEmpty && (agent?.state == .done || agent?.phase == .done)) {
                Button { onToggleProcess() } label: {
                    HStack(spacing: 8) {
                        Circle().fill(statusColor).frame(width: 7, height: 7).accessibilityHidden(true)
                        Text(statusText).font(Vox.fontMeta).foregroundStyle(Vox.ink2).lineLimit(2)
                        Spacer(minLength: 4)
                        Text(L("summary_action_info")).font(Vox.fontGroup).foregroundStyle(Vox.accent)
                    }.frame(minHeight: 44).contentShape(Rectangle())
                }.buttonStyle(.plain)
                .accessibilityElement(children: .combine).accessibilityHint(L("summary_action_info"))
                .onChange(of: agent?.phase) { _, newPhase in
                    if let newPhase, newPhase != .idle {
                        UIAccessibility.post(notification: .announcement, argument: statusText)
                    }
                }
            }
            if !session.summary.isEmpty && !running { VStack(alignment: .leading, spacing: 10) {
                // No card, no heading: the prose sits on the page; citations are pills (seek + play). Copy / Edit are in ⋯
                // and on long press.
                Collapsible(lines: 14) { Text(Markdown.render(refs(session.summary), anchors: playerAvailable ? Vox.accent : nil, speakers: names)).font(Vox.fontBody).lineSpacing(6).foregroundStyle(Vox.ink) }.environment(\.openURL, OpenURLAction { u in
                    if u.scheme == "vox", let t = Double(u.host ?? "") { onSeekPlay(t); return .handled }
                    return .systemAction })
                    .contextMenu { CardActionItems(onCopy: onCopySummary, onEdit: onEditSummary) }
                    .frame(maxWidth: .infinity, alignment: .leading)
                Text(L("ai_disclaimer")).font(Vox.fontMeta).foregroundStyle(Vox.ink3)
            } }
            if !running, let ag = agent, ag.phase == .failed {
                HStack(spacing: 10) {
                    Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.red)
                    Text(L("summary_failed_banner", ag.failureReason ?? "")).font(Vox.fontMeta).foregroundStyle(Vox.ink2)
                    Spacer(minLength: 4)
                    if let onRetrySummary {
                        Button(L("summary_failed_retry")) { onRetrySummary() }
                            .font(Vox.fontGroup).buttonStyle(.borderedProminent).controlSize(.small)
                    }
                }
                .padding(12)
                .background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: Vox.radiusMD))
            }
            // Android NotesSection: what the v2 NOTES format adds to a prose summary, an empty section shows nothing.
            if let n = session.legacyNotes.flatMap(MeetingNotes.parse) {
                notesSection(L("notes_decisions"), n.decisions)
                notesSection(L("notes_open"), n.open)
                notesSection(L("notes_topics"), n.topics)
                ForEach(n.extra) { notesSection($0.key, $0.lines) }
            }
            if !session.lines.isEmpty { SpeakerStats(lines: session.lines, names: session.speakerNames, palette: palette).id("stats") }
            if running || session.summary.isEmpty {
                if running, let ag = agent {
                    let hasProse = !ag.completedParts.isEmpty || !ag.streamingSettledBlocks.isEmpty || !ag.streamingTail.isEmpty
                    if hasProse {
                        LazyVStack(alignment: .leading, spacing: 10) {
                            ForEach(Array(ag.completedParts.enumerated()), id: \.offset) { _, partText in
                                if !partText.isEmpty {
                                    Text(Markdown.render(refs(partText), anchors: playerAvailable ? Vox.accent : nil, speakers: names))
                                        .font(Vox.fontBody).lineSpacing(6).foregroundStyle(Vox.ink)
                                }
                            }
                            ForEach(Array(ag.streamingSettledBlocks.enumerated()), id: \.offset) { _, block in
                                Text(Markdown.render(refs(block), anchors: nil, speakers: names))
                                    .font(Vox.fontBody).lineSpacing(6).foregroundStyle(Vox.ink)
                            }
                            if !ag.streamingTail.isEmpty {
                                Text(Markdown.render(refs(ag.streamingTail + " ▍"), anchors: nil, speakers: names))
                                    .font(Vox.fontBody).lineSpacing(6).foregroundStyle(Vox.ink)
                            }
                            if ag.totalPartsEst > 1 && (ag.phase == .writingSummary || ag.phase == .structuring || (ag.phase == .prefilling && !ag.completedParts.isEmpty)) {
                                Text(L("summary_multipart_footer", min(ag.totalPartsEst, ag.completedParts.count + 1), ag.totalPartsEst))
                                    .font(Vox.fontMeta).foregroundStyle(Vox.ink2)
                                    .padding(.top, 4)
                            }
                        }
                        .environment(\.openURL, OpenURLAction { u in
                            if u.scheme == "vox", let t = Double(u.host ?? "") { onSeekPlay(t); return .handled }
                            return .systemAction
                        })
                        .frame(maxWidth: .infinity, alignment: .leading)
                    } else {
                        VStack(alignment: .leading, spacing: 10) {
                            RoundedRectangle(cornerRadius: 4).fill(Color(.tertiarySystemFill)).frame(height: 14)
                            RoundedRectangle(cornerRadius: 4).fill(Color(.tertiarySystemFill)).frame(height: 14)
                            RoundedRectangle(cornerRadius: 4).fill(Color(.tertiarySystemFill)).frame(width: 220, height: 14)
                            Text(L(ag.phase == .transcribing || ag.phase == .deferredLowRam ? "summary_skeleton_asr_hint" : "summary_skeleton_llm_hint"))
                                .font(Vox.fontMeta).foregroundStyle(Vox.ink2).padding(.top, 4)
                        }
                        .padding(.top, 8)
                    }
                } else {
                    Vox.hint(L(busy ? "summary_pending_hint" : session.lines.isEmpty ? "status_no_speech" : !Prefs.summarizerSupported ? "summary_unsupported" : "summary_missing_hint")).padding(.top, 12)
                }
            }
        }.padding(.horizontal, Vox.gutter)
    }

    private var statusColor: Color {
        guard let p = agent?.phase else { return running ? Vox.info.color : Vox.success.color }
        switch p {
        case .done: return Vox.success.color
        case .failed: return .red
        case .deferredLowRam: return .orange
        default: return running ? Vox.info.color : Vox.success.color
        }
    }

    private var statusText: String {
        if let meta = agent?.runSummaryMeta, !running {
            let sec = max(1, meta.elapsedMs / 1000)
            return meta.partsCount > 1 ? L("summary_line_done_parts", meta.partsCount, sec) : L("summary_line_done_single", sec)
        }
        guard let ag = agent else { return L(running ? "summary_line_streaming" : "summary_line_done_legacy") }
        switch ag.phase {
        case .transcribing, .deferredLowRam: return L("summary_line_transcribing")
        case .loadingModel, .listeningLive, .prefilling: return L("summary_line_prefilling")
        case .structuring: return L("summary_line_structuring")
        case .writingSummary:
            return ag.totalPartsEst > 1 ? L("summary_line_streaming_part", ag.partIndex, ag.totalPartsEst) : L("summary_line_streaming")
        case .generatingTitle, .finalizing:
            return ag.isPrime8 ? L("summary_line_naming_prime8") : L("summary_line_naming")
        case .done:
            if let meta = ag.runSummaryMeta {
                let sec = max(1, meta.elapsedMs / 1000)
                return meta.partsCount > 1 ? L("summary_line_done_parts", meta.partsCount, sec) : L("summary_line_done_single", sec)
            }
            return L("summary_line_done_legacy")
        case .failed: return L("phase_chip_failed")
        case .idle, .cancelled:
            return running ? L("summary_line_streaming") : L("summary_line_done_legacy")
        }
    }
}

struct SessionNotesSection: View {
    let header: String
    let items: [String]
    let names: [(String, Color)]
    let refs: (String) -> String
    let playerAvailable: Bool
    let onSeekPlay: (Double) -> Void
    var body: some View {
        if !items.isEmpty {
            SessionCard {
                Vox.subhead(header)
                ForEach(Array(items.enumerated()), id: \.offset) { _, it in
                    Text(Markdown.render("- " + refs(it), anchors: playerAvailable ? Vox.info.color : nil, speakers: names)).font(.subheadline)
                }
            }.environment(\.openURL, OpenURLAction { u in
                if u.scheme == "vox", let t = Double(u.host ?? "") { onSeekPlay(t); return .handled }
                return .systemAction })
        }
    }
}

/// The 筆記 segment (redesign): the reader's notes grouped by type, one line each; the time on the left plays from
/// there; 核對 only on the error-prone types (decision, action, number).
struct SessionNotesTab: View {
    let notes: [Note]
    let playerAvailable: Bool
    let onSeekPlay: (Double) -> Void
    /// 核對: the citation preview (CitePreviewPanel), also without audio when there is a transcript.
    var citable = false
    var onVerify: ((Double) -> Void)? = nil
    /// A run is still reading the meeting (LiveJobView): an empty list means "not yet", not "none".
    var running = false
    @Environment(\.speakerRefs) private var refs
    static func kind(_ n: Note) -> String {
        let t = (n.tag ?? "").uppercased()
        return ["DECISION", "ACTION", "PROPOSAL", "OPEN-ISSUE", "NUMBER"].first { !t.isEmpty && $0.hasPrefix(t) } ?? "OTHER"
    }
    static func color(_ k: String) -> Color {
        switch k { case "DECISION": return Vox.noteDecision; case "ACTION": return Vox.noteAction; case "PROPOSAL": return Vox.noteProposal
        case "OPEN-ISSUE": return Vox.noteOpen; case "NUMBER": return Vox.noteNumber; default: return Vox.ink2 }
    }
    static func label(_ k: String) -> String {
        switch k { case "DECISION": return L("agent_tag_decision"); case "ACTION": return L("agent_tag_action"); case "OPEN-ISSUE": return L("agent_tag_open")
        case "NUMBER": return L("agent_tag_number"); case "PROPOSAL": return L("agent_tag_proposal"); default: return L("notes_other") }
    }
    var body: some View {
        let order = ["DECISION", "ACTION", "PROPOSAL", "OPEN-ISSUE", "NUMBER", "OTHER"]
        let groups = Dictionary(grouping: notes, by: Self.kind)
        LazyVStack(alignment: .leading, spacing: 0) {
            if notes.isEmpty { Vox.hint(L(running ? "watch_live_hint" : "notes_none")).padding(.top, 12) }
            ForEach(order.filter { groups[$0] != nil }, id: \.self) { k in
                HStack(spacing: 6) {
                    Text(Self.label(k)).font(Vox.fontPill).foregroundStyle(Self.color(k))
                        .padding(.horizontal, 7).padding(.vertical, 3).background(Self.color(k).opacity(0.12), in: RoundedRectangle(cornerRadius: Vox.radiusTag))
                    Text("\(groups[k]!.count)").font(Vox.fontMeta).foregroundStyle(Vox.ink3)
                }.padding(.top, 16).padding(.bottom, 6).accessibilityAddTraits(.isHeader)
                ForEach(groups[k]!) { n in row(n, k); Vox.hairline.frame(height: 1) }
            }
        }.padding(.horizontal, Vox.gutter)
    }
    private func row(_ n: Note, _ k: String) -> some View {
        let sec = ReaderProtocol.parseTs(n.ts)
        return HStack(alignment: .firstTextBaseline, spacing: 10) {
            Button { if let sec { onSeekPlay(Double(sec)) } } label: {
                Text(n.ts).font(.footnote.monospacedDigit()).foregroundStyle(playerAvailable ? Vox.accent : Vox.ink3).frame(minWidth: 44, minHeight: 36, alignment: .leading)
            }.buttonStyle(.plain).disabled(sec == nil || !playerAvailable).accessibilityLabel(L("cd_play_from", n.ts))
            Text(refs(n.text)).font(.subheadline).foregroundStyle(Vox.ink).frame(maxWidth: .infinity, alignment: .leading)
            if ["DECISION", "ACTION", "NUMBER"].contains(k), let sec, playerAvailable || citable {
                Button { (onVerify ?? onSeekPlay)(Double(sec)) } label: { Text(L("agent_verify")).font(Vox.fontPill).voxFore(Vox.warning).padding(.horizontal, 7).padding(.vertical, 3)
                    .background(Vox.warning.color.opacity(0.12), in: Capsule()).tapHeight() }.buttonStyle(.plain)
            }
        }.padding(.vertical, 6)
    }
}

/// Copy and Edit, shared by a card's overflow menu and its long-press context menu.
struct CardActionItems: View {
    let onCopy: () -> Void
    let onEdit: () -> Void
    var body: some View {
        Button { onCopy() } label: { Label(L("copy"), systemImage: "doc.on.doc") }
        Button { onEdit() } label: { Label(L("cd_edit"), systemImage: "pencil") }
    }
}

/// A card's overflow menu (ellipsis.circle): Copy, Edit.
struct CardActionsMenu: View {
    let copyLabel: String
    let onCopy: () -> Void
    let onEdit: () -> Void
    /// After a copy the glyph turns into a checkmark for a beat (the haptic comes with the copy itself).
    @State private var copied = false
    var body: some View {
        Menu { CardActionItems(onCopy: copy, onEdit: onEdit) } label: { Image(systemName: copied ? "checkmark" : "ellipsis.circle").contentTransition(.symbolEffect(.replace)).tapTarget() }
            .accessibilityLabel(L("cd_more_options")).accessibilityHint(copyLabel)
            .task(id: copied) { if copied { try? await Task.sleep(nanoseconds: 1_500_000_000); withAnimation { copied = false } } }
    }
    private func copy() { onCopy(); withAnimation { copied = true } }
}

/// The grouped-list footer under a card: a secondary footnote, or an orange warning with its triangle.
struct CardFooter: View {
    let text: String
    var warning = false
    var body: some View {
        Group {
            if warning { Label(text, systemImage: "exclamationmark.triangle").voxFore(Vox.warning) }
            else { Text(text).foregroundStyle(.secondary) }
        }.font(.footnote).padding(.horizontal, Vox.inset).frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// SessionView's card container, shared by the extracted summary views.
@ViewBuilder func SessionCard<C: View>(@ViewBuilder _ c: () -> C) -> some View {
    VStack(alignment: .leading, spacing: 8) { c() }.padding(Vox.inset).frame(maxWidth: .infinity, alignment: .leading)
        .voxCard()
}

/// Talk-time shares per speaker, sorted loudest first. Pure value computation
/// factored out of SpeakerStats so the bar view below stays a tiny expression.
enum SpeakerStatsModel {
    static func shares(_ lines: [Utterance]) -> [(spk: Int, pct: Double)] {
        var d = [Int: Double]()
        for l in lines { d[max(0, l.speaker), default: 0] += max(0, l.end - l.start) }
        let total = d.values.reduce(0, +)
        return total > 0 ? d.map { ($0.key, $0.value / total * 100) }.sorted { $0.1 > $1.1 } : []
    }
}

/// The stacked talk-time bar: one segment per speaker in its colour.
struct SpeakerStatsBar: View {
    let shares: [(spk: Int, pct: Double)]
    let palette: [Color]
    var body: some View {
        GeometryReader { g in
            HStack(spacing: 0) { ForEach(shares, id: \.spk) { x in SpeakerStatsSegment(spk: x.spk, pct: x.pct, palette: palette, width: g.size.width) } }
                .clipShape(Capsule())
        }.frame(height: 8)
    }
}

/// One segment of the stacked talk-time bar.
struct SpeakerStatsSegment: View {
    let spk: Int
    let pct: Double
    let palette: [Color]
    let width: CGFloat
    var body: some View {
        palette[spk % palette.count].frame(width: width * pct / 100)
    }
}

/// The per-speaker legend under the talk-time bar.
struct SpeakerStatsLegend: View {
    let shares: [(spk: Int, pct: Double)]
    let names: [String: String]?
    let palette: [Color]
    var body: some View {
        HStack(spacing: 14) {
            ForEach(shares, id: \.spk) { x in
                SpeakerStatsLegendRow(spk: x.spk, pct: x.pct, names: names, palette: palette)
            }
        }
    }
}

/// One legend row: colour chip plus "name · pct%".
struct SpeakerStatsLegendRow: View {
    let spk: Int
    let pct: Double
    let names: [String: String]?
    let palette: [Color]
    var body: some View {
        HStack(spacing: 6) {
            RoundedRectangle(cornerRadius: Vox.radiusXS).fill(palette[spk % palette.count]).frame(width: 8, height: 8)
            Vox.meta("\(SessionView.nameOf(spk, names)) · \(Int(pct.rounded()))%")
        }
    }
}
