import SwiftUI
import AVFoundation

/// Plays a session's recording and publishes the position (Android MediaPlayer + seek bar).
@MainActor final class Player: ObservableObject {
    @Published var time = 0.0
    @Published var playing = false
    /// True once the user played or seeked: the line under the cursor is highlighted and followed (also at 0:00 and when paused).
    @Published var engaged = false
    private(set) var duration = 0.0
    private var p: AVAudioPlayer?
    private var timer: Timer?
    var available: Bool { p != nil }
    /// 跳過靜音: remembered across meetings; `gaps` come from the utterance times.
    @Published var skipSilence = UserDefaults.standard.bool(forKey: "skipSilence") { didSet { UserDefaults.standard.set(skipSilence, forKey: "skipSilence") } }
    var gaps: [ClosedRange<Double>] = []
    /// The speaker picked out on the lane (nil: everyone).
    @Published var focus: Int?

    init(file: String?) { load(file) }
    /// (Re)opens the file: a job's audio can appear after its view opened (a download landing). False when unreadable.
    @discardableResult func load(_ file: String?) -> Bool {
        guard p == nil, let file, let pl = try? AVAudioPlayer(contentsOf: JobQueue.audioDir.appendingPathComponent(file)) else { return p != nil }
        pl.enableRate = true; pl.rate = rate; pl.prepareToPlay(); p = pl; duration = pl.duration; objectWillChange.send(); return true
    }
    func toggle() {
        guard let p else { return }
        abandonPreview()
        if p.isPlaying { p.pause(); playing = false; timer?.invalidate(); return }
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .default); try? AVAudioSession.sharedInstance().setActive(true)   // the recorder left .measurement, which plays very quietly
        p.play(); playing = true; engaged = true
        timer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { [weak self] _ in
            Task { @MainActor in
                guard let self, let p = self.p else { return }
                if self.skipSilence, self.beforePreview == nil, p.isPlaying, let to = SkipSilence.jump(at: p.currentTime, in: self.gaps) { p.currentTime = to }
                self.time = p.currentTime
                if !p.isPlaying { self.playing = false; self.timer?.invalidate() }
            }
        }
    }
    /// Android volume popup: mute toggle + level, applied to this player only.
    @Published var volume: Float = 1 { didSet { p?.volume = muted ? 0 : volume } }
    @Published var muted = false { didSet { p?.volume = muted ? 0 : volume } }
    /// Playback speed (the compact bar's 1× button cycles 1 → 1.25 → 1.5 → 2 → 0.75).
    @Published var rate: Float = Float(Dev.env["VOX_RATE"] ?? "") ?? 1 { didSet { p?.rate = rate } }
    func cycleRate() { let r: [Float] = [1, 1.25, 1.5, 2, 0.75]; rate = r[((r.firstIndex(of: rate) ?? 0) + 1) % r.count] }
    func seek(_ t: Double) { abandonPreview(); p?.currentTime = max(0, min(t, duration)); time = p?.currentTime ?? 0; engaged = true }
    /// A tap on a line or the end of a slider drag: the cursor moves there and playback starts from it.
    func seekPlay(_ t: Double) { seek(t); if !playing { toggle() } }
    func stop() { abandonPreview(); p?.stop(); timer?.invalidate(); playing = false }
    func pause() { abandonPreview(); guard let p, p.isPlaying else { return }; p.pause(); playing = false; timer?.invalidate() }
    /// Speaker preview (voice sample, boundary editor): play [from, to] once at 1×, then give back the listening
    /// position, the speed and whether it was playing. Any use of the player meanwhile keeps what the user chose.
    private var previewStop: Task<Void, Never>?
    private var beforePreview: (time: Double, playing: Bool, engaged: Bool)?
    func preview(from a: Double, to b: Double) {
        guard let p else { return }
        let before = beforePreview ?? (p.currentTime, p.isPlaying, engaged)   // a second sample keeps the first position
        seek(a); if !p.isPlaying { toggle() }
        p.rate = 1; beforePreview = before
        previewStop = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(max(0.3, b - a) * 1_000_000_000))
            if !Task.isCancelled { self?.endPreview() }
        }
    }
    /// The sample is over, or its sheet closed (it must not run on into the meeting).
    func endPreview() {
        guard let before = beforePreview else { return }
        pause()   // also ends the preview
        seek(before.time); engaged = before.engaged
        if before.playing { toggle() }
    }
    private func abandonPreview() {
        guard beforePreview != nil else { return }
        previewStop?.cancel(); previewStop = nil; beforePreview = nil; p?.rate = rate
    }
}

/// One finished meeting: player, summary (timestamps seek), notes, searchable transcript, rename, share.
struct SessionView: View {
    // The meeting on screen. `Session ==` compares ids only (the navigation path relies on that), and iOS 18 skips a
    // @State write whose new value equals the old one: held directly, every edit after the first would be lost.
    // The counter makes each write a new value.
    private struct Held { var session: Session; var writes = 0 }
    @State private var held: Held
    var s: Session {
        get { held.session }
        nonmutating set { held = Held(session: newValue, writes: held.writes &+ 1) }
    }
    let save: (Session) -> Void
    let rerun: (Session, Bool) -> Void
    /// Like Android: a run (re-summarize, re-transcribe) works on this meeting: no transcript edits, undo or "re-summarize?" until it ends.
    let busy: Bool
    @StateObject private var player: Player
    @State private var query = ""
    /// When the user last scrolled the page by hand: following the playing line holds off for a few seconds after it
    /// (Android: only while playing, 4 s after a manual scroll), so scrolling back to re-read is not snapped away.
    @State private var userScrolledAt = Date.distantPast
    @State private var renamingTitle = false
    @Environment(\.verticalSizeClass) private var vSize
    @State private var draft = ""
    @State private var renamingSpeaker: Int?
    @State private var editingLine: UUID?
    @State private var moveLine: UUID?
    /// (from, into) awaiting confirmation: a merge rewrites every line of a speaker, one tap away in a menu.
    @State private var merging: (Int, Int)?
    @State private var transcriptDirty = false
    /// An error: shown as a system alert (copies and edits confirm with a haptic instead).
    @State private var alertText: String?
    @State private var editingSummary = false
    /// A re-run waiting for the user's yes: true = re-transcribe, false = re-summarize (UserEdits).
    @State private var confirmRerun: Bool? = nil
    @State private var editingActions = false
    @State private var summaryStale = false
    @State private var undoable: Session?
    /// The last speaker move or merge, undoable for a few seconds (Android OfferSpeakerUndo snackbar).
    @State private var speakerUndo: SpeakerUndo?
    struct SpeakerUndo: Equatable { let id = UUID(); let message: String; let lines: [Utterance]; let names: [String: String]?; var people: [String: String]? = nil; let after: [Int]; let earlierEdit: Bool
        /// A name only (the people picker): the transcript is unchanged, no "re-summarize?" afterwards.
        var nameOnly = false
        /// A "find and replace": the step its Undo takes back.
        var step: UUID? = nil
        static func == (a: Self, b: Self) -> Bool { a.id == b.id } }
    /// Speaker-boundary editor: the seam (index of the line that starts the new speaker) or the line to split.
    @State private var seamAt: Int?
    @State private var splitAt: Int?
    /// Transcript hand-edits (speaker moves and merges, boundary moves, splits, text, names), newest last:
    /// Undo / Redo in the toolbar while the meeting is open (Android SessionState.editUndo / editRedo).
    struct Step { let before: [Utterance]; let beforeNames: [String: String]?; let beforePeople: [String: String]?; let after: [Utterance]; let afterNames: [String: String]?; let afterPeople: [String: String]?
        let id = UUID()
        /// "Find and replace" also changes the title, summary and action items: the same step restores them.
        var texts: (before: SessionTexts, after: SessionTexts)? = nil }
    @State private var undoSteps: [Step] = []
    @State private var redoSteps: [Step] = []
    /// Share v2: the one Share sheet (what, then where). DEV: VOX_SHARE=1 opens it.
    @State private var sharing: ShareTarget?
    @ObservedObject private var peopleStore = PeopleStore.shared

    /// "Find and replace": the text it opens on ("" = empty); nil = closed. DEV: VOX_REPLACE="佩" opens it, VOX_REPLACE_WITH fills it.
    @State private var replaceFrom: String? = Dev.env["VOX_REPLACE"]

    let openAt: Double?
    init(session: Session, save: @escaping (Session) -> Void, rerun: @escaping (Session, Bool) -> Void = { _, _ in }, openAt: Double? = nil, busy: Bool = false) {
        _held = State(initialValue: Held(session: session)); self.save = save; self.rerun = rerun; self.openAt = openAt; self.busy = busy
        // A run saved while watched (LiveJobView): the meeting opens on the tab the user was on, once.
        if let h = Self.handoffTab, h.id == session.id { _tab = State(initialValue: h.tab); Self.handoffTab = nil }
        if let t = Dev.env["VOX_TAB"].flatMap(Int.init) { _tab = State(initialValue: t) }
        if let q = Dev.env["VOX_QUERY"] { _query = State(initialValue: q); _searching = State(initialValue: true) }; if Dev.env["VOX_SEM"] != nil { _semantic = State(initialValue: true) }
        _player = StateObject(wrappedValue: Player(file: session.audio))
        switch Dev.env["VOX_DIALOG"] {   // README / guide screenshots: open one dialog without taps
        case "title": _draft = State(initialValue: session.title); _renamingTitle = State(initialValue: true)
        case "speaker": _draft = State(initialValue: ""); _renamingSpeaker = State(initialValue: Dev.env["VOX_SPEAKER"].flatMap(Int.init) ?? session.lines.first?.speaker)
        case "line": _draft = State(initialValue: session.lines.first?.text ?? ""); _editingLine = State(initialValue: session.lines.first?.id)
        case "summary": _editingSummary = State(initialValue: true)
        default: break
        }
    }
    /// The meeting as shown: Chinese text in the app's script (ScreenScript; cached). `s` stays the stored text that
    /// every edit changes and saves.
    private var v: Session { ScreenScript.shown(s) }
    /// The search query in the shown script, so either script finds the shown lines.
    private var sq: String { ScreenScript.of(AppLanguage.current.script).query(query) }
    private var shown: [Utterance] { v.lines }
    private var current: UUID? {
        guard player.engaged else { return nil }
        return s.lines.last(where: { (l: Utterance) -> Bool in l.start <= player.time })?.id
    }

    /// Below the RAM gate there is no summary to open on: the transcript.
    @State private var tab = Prefs.summarizerSupported ? 0 : 1
    @State private var titleVisible = true
    @State private var adjustingSeams = false
    /// The live view's tab at the save handoff, for the meeting replacing it (consumed by init).
    nonisolated(unsafe) static var handoffTab: (id: UUID, tab: Int)?   // main thread only
    @State private var deletingMeeting = false
    @State private var agentOpen = Dev.env["VOX_PROCESS"] != nil
    /// The saved reading as the Agent panel draws it (done, its notes).
    private var savedAgent: AgentUi {
        let a = AgentUi()
        if !v.summary.isEmpty {
            a.state = .done
            a.phase = .done
        }
        a.notes = v.notes
        a.notesSoFar = v.notes.count
        return a
    }
    @Environment(\.dismiss) private var dismissMeeting
    @State private var searching = false
    @State private var match = 0
    @FocusState private var searchFocus: Bool
    private static let palette = speakerPalette
    private var names: [(String, Color)] { let v = v; return Array(Set(v.lines.map(\.speaker))).sorted().map { (SpeakerRefs.unbreakable(v.name($0)), tint($0)) } }
    /// Model text as shown: its S1, S2 become the transcript's speaker names (Android refs(screen = true)).
    private func refs(_ t: String, screen: Bool = true) -> String {
        let v = v
        return SpeakerRefs.resolveNeutral(t, named: { id in v.speakerNames?[String(id)].flatMap { $0.isEmpty ? nil : $0 } }, known: Set(v.lines.map(\.speaker)), wrap: screen ? SpeakerRefs.unbreakable : { $0 })
    }
    private func tint(_ spk: Int) -> Color { Self.palette[max(0, spk) % Self.palette.count] }
    /// Lexical matches, plus (≈ on) the utterances of the semantic chunks the index ranks for the query, in transcript order.
    private var hits: [Utterance] {
        if query.isEmpty { return [] }
        let lines = v.lines, q = sq
        let lex = lines.filter { $0.text.localizedCaseInsensitiveContains(q) }
        guard semantic, !semIds.isEmpty else { return lex }
        let ids = Set(lex.map(\.id)).union(semIds)
        return lines.filter { ids.contains($0.id) }
    }
    @State private var semantic = false
    @State private var semIds = Set<UUID>()
    /// In-meeting search (docs/design/in-session-search-ask.md): this meeting's passages found by meaning (notes and
    /// chunks), whether the results list under the bar is unfolded, the line a result tap scrolls to.
    @State private var semPassages: [MeetingSearch.Dense] = []
    @State private var resultsOpen = true
    @State private var jumpTo: UUID?
    /// In-meeting Ask: the question ("" = open on the field); nil = closed. DEV: VOX_ASK_MEETING="…" opens it.
    @State private var askMeeting: String? = Dev.env["VOX_ASK_MEETING"]
    /// Needs Prime6 v2 on supported iPhones (without the search model it uses keywords); unsupported phones open the RAM notice.
    private var askMeetingReady: Bool { AskEngine.enabled && (!Prefs.summarizerSupported || Storage.ready(.rc2)) && !s.lines.isEmpty }
    /// The search model's cold load was most of an in-meeting Ask's retrieval (Note10+: ~4–6 s of it, the passes
    /// 40 ms): load it while the user types.
    static func preloadEmbedder() { guard EmbedHost.ready else { return }; Task.detached(priority: .utility) { _ = EmbedHost.use(threads: 2) { _ in 0 } } }
    private var meetingResults: [MeetingSearch.Result] {
        guard searching else { return [] }
        let v = v
        return MeetingSearch.results(sq, lines: v.lines.map { MeetingSearch.Line(start: $0.start, text: $0.text, speaker: $0.speaker) },
                                     notes: v.notes.map { MeetingSearch.NoteIn(ts: $0.ts, text: $0.text) }, dense: semantic ? semPassages : [])
    }
    /// A result tapped: the list folds and the citation preview opens on that line (as a summary pill).
    private func pick(_ r: MeetingSearch.Result) {
        resultsOpen = false; searchFocus = false
        guard s.lines.indices.contains(r.line) else { return }
        let l = s.lines[r.line]
        if let i = hits.firstIndex(where: { $0.id == l.id }) { match = i }
        // Same as a summary pill: the citation preview at the line's start (a note's whole-second time is before its
        // line); 「在逐字稿中查看」 then scrolls the transcript there.
        openCite(l.start)
    }
    private var resultsList: some View { sessionResultsList }
    private func resultsHeader(_ t: String, _ n: Int) -> some View {
        sessionResultsHeader(t, n)
    }
    private func resultRow(_ r: MeetingSearch.Result) -> some View {
        sessionResultRow(r)
    }
    @State private var semTask: Task<Void, Never>?
    /// ≈ is on but this meeting has no index yet (Android TranscriptSearch `indexing`): say so instead of "no matches",
    /// ask for the build once, and search again when it lands.
    @State private var semIndexing = false
    @State private var indexAsked = false
    private var hasIndex: Bool { FileManager.default.fileExists(atPath: SessionIndex.url(s.id).path) }
    private func semSearch() {
        semTask?.cancel(); semIds = []; semPassages = []; semIndexing = false
        let q = query.trimmingCharacters(in: .whitespaces); guard semantic, q.count >= 2, EmbedHost.ready else { return }
        if !hasIndex {
            semIndexing = true
            // While a run works on this meeting the index is asked for when it saves the result.
            if !indexAsked, !busy { indexAsked = true; LibraryIndexer.shared.request(s) }
            return
        }
        let s = self.s
        semTask = Task {
            try? await Task.sleep(nanoseconds: 250_000_000); if Task.isCancelled { return }
            let (ids, ps) = await Task.detached(priority: .userInitiated) { () -> (Set<UUID>, [MeetingSearch.Dense]) in
                guard let qv = EmbedHost.use(threads: 2, { $0.embed(EmbedPrompts.query(q)) }) ?? nil else { return ([], []) }
                var out = Set<UUID>(), ps: [MeetingSearch.Dense] = []
                for h in LibrarySearch.dense([s], qv: qv, maxPassages: MeetingSearch.densePassages, snippetChars: 300) {
                    for p in h.passages where p.kind != .meeting {
                        ps.append(MeetingSearch.Dense(note: p.kind == .note, uttIndex: p.uttIndex, uttEnd: p.uttEnd, timeSec: p.timeSec, snippet: p.snippet))
                        // The stepper keeps walking the 5 best chunks' lines, as before.
                        if p.kind == .chunk, out.count < 64, ps.filter({ !$0.note }).count <= 5 { for i in p.uttIndex...p.uttEnd where s.lines.indices.contains(i) { out.insert(s.lines[i].id) } }
                    }
                }
                return (out, ps)
            }.value
            if !Task.isCancelled { semIds = ids; semPassages = ps; match = 0 }
        }
    }
    @State private var showProcess = Dev.env["VOX_PROCESS"] != nil
    /// The citation preview open above the player (CitePreviewPanel); `citeGen` counts opens so a tap that both hits a
    /// pill and the summary around it does not close the panel it just opened.
    @State private var cite: CiteTarget?
    @State private var citeGen = 0
    /// A cite can open the preview without audio as long as there is a transcript to show.
    private var citable: Bool { player.available || !v.lines.isEmpty }
    /// A citation tapped (summary pill, 核對, in-meeting Ask): stay here, play from the cited second, show its lines.
    private func openCite(_ t: Double) {
        citeGen += 1
        if let i = CiteWindow.turn(t, starts: v.lines.map(\.start)) { withAnimation(.snappy) { cite = CiteTarget(sec: t, turn: i) } }
        if player.available { player.seekPlay(t) }
    }
    private func closeCite() { if cite != nil { withAnimation(.snappy) { cite = nil } } }
    /// A tap on the summary outside a pill closes the preview (deferred: a pill tap's open lands after this gesture).
    private func summaryTapped() {
        guard cite != nil else { return }
        let g = citeGen
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) { if citeGen == g { closeCite() } }
    }
    /// 「在逐字稿中查看」: the 逐字稿 segment scrolled to the cited line; the player keeps going.
    private func citeFull(_ id: UUID) {
        closeCite(); tab = 1; jumpTo = nil
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { jumpTo = id }
    }
    @ViewBuilder private var citePreview: some View {
        if let c = cite {
            CitePreviewPanel(player: player, cite: c, lines: v.lines, tint: { tint($0) }, name: { [v] in v.name($0) },
                onFull: { citeFull($0) }, onClose: { closeCite() })
                .transition(.move(edge: .bottom).combined(with: .opacity))
        }
    }

    private func card<C: View>(@ViewBuilder _ c: () -> C) -> some View {
        SessionCard(c)
    }
    private var playerBar: some View { PlayerBar(player: player, lanes: v.lines.map { ($0.start, $0.end, tint($0.speaker), $0.speaker) }, speakerName: { [v] in v.name($0) }, speakerTint: { tint($0) }) }
    private var summaryTab: some View {
        SessionSummaryTab(
            session: v,
            busy: busy,
            showProcess: showProcess,
            palette: Self.palette,
            names: names,
            refs: { refs($0) },
            playerAvailable: citable,
            onSeekPlay: { openCite($0) },
            onCopySummary: { UIPasteboard.general.string = ShareCore.withNotice(refs(v.summary, screen: false), L("export_ai_notice")); Haptics.success(); announce(L("summary_copied")) },
            onEditSummary: { draft = v.summary; editingSummary = true },
            onCopyActions: { if let a = v.actionItems { UIPasteboard.general.string = ShareCore.withNotice(refs(a, screen: false), L("export_ai_notice")); Haptics.success(); announce(L("action_items_copied")) } },
            onEditActions: { if let a = v.actionItems { draft = a; editingActions = true } },
            onToggleProcess: { agentOpen = true },   // redesign: 看過程 opens the Agent panel
            notesSection: { AnyView(notesSection($0, $1)) },
            running: busy,
            agent: busy ? Model.shared.screen.agent : savedAgent,
            onRetrySummary: Prefs.summarizerSupported ? { askRerun(false) } : nil
        )
    }
    @ViewBuilder private func notesSection(_ header: String, _ items: [String]) -> some View {
        SessionNotesSection(
            header: header,
            items: items,
            names: names,
            refs: { refs($0) },
            playerAvailable: citable,
            onSeekPlay: { openCite($0) }
        )
    }
    @State private var onlyMarked = false
    private var filtering: Bool { onlyMarked && !searching && !(s.bookmarks ?? []).isEmpty }
    private var transcriptLines: [Utterance] {
        guard filtering else { return shown }
        let ids = SessionTranscriptLines.bookmarkedLines(s.bookmarks, in: shown)
        return shown.filter { ids.contains($0.id) }
    }
    private func jumpToMark(_ t: Double) {
        guard let i = Bookmarks.line(t, starts: shown.map(\.start)) else { return }
        let id = shown[i].id
        if player.available { player.seek(t) }
        jumpTo = nil
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) { jumpTo = id }
    }
    private var transcriptTab: some View {
        LazyVStack(alignment: .leading, spacing: 8) {
            if searching {
                SessionSearchBar(
                    query: $query,
                    match: $match,
                    resultsOpen: $resultsOpen,
                    semantic: $semantic,
                    searchFocus: $searchFocus,
                    semIndexing: semIndexing,
                    hasResults: !meetingResults.isEmpty,
                    askMeetingReady: askMeetingReady,
                    onQueryChange: { match = 0; resultsOpen = true; semSearch() },
                    onToggleSemantic: { semantic.toggle(); semSearch() },
                    onStep: { stepMatch($0) },
                    onToggleResults: { resultsOpen.toggle() },
                    onAskMeeting: { askMeeting = query.trimmingCharacters(in: .whitespaces) },
                    onClose: { searching = false; query = "" },
                    matchText: hits.isEmpty ? L(semantic && semIndexing ? "studio_indexing" : "search_no_matches") : L("search_match_count", match + 1, hits.count),
                    resultsView: AnyView(resultsList),
                    onReplace: busy || s.lines.isEmpty ? nil : { searchFocus = false; replaceFrom = query.trimmingCharacters(in: .whitespaces) }
                )
            }
            if !(s.bookmarks ?? []).isEmpty && !searching {
                SessionBookmarkBar(marks: s.bookmarks ?? [], onlyMarked: $onlyMarked, jump: { jumpToMark($0) })
            }
            SessionTranscriptLines(
                lines: transcriptLines,
                noSpeech: s.noSpeech,
                busy: busy,
                currentId: current,
                query: sq,
                matchId: hits.indices.contains(match) ? hits[match].id : nil,
                tint: { tint($0) },
                name: { [v] in v.name($0) },
                marked: { Self.marked($0, $1) },
                onSeekPlay: { if player.available { player.seekPlay($0) } },
                onRenameSpeaker: { renamingSpeaker = $0 },
                onEditLine: { editingLine = $0; draft = $1 },
                onMoveLine: { moveLine = $0 },
                onSeam: { seamAt = $0 },
                lineMenu: { AnyView(lineMenu($0)) }
            , showSeams: adjustingSeams && !filtering, bookmarked: SessionTranscriptLines.bookmarkedLines(s.bookmarks, in: shown))
        }.padding(.horizontal, Vox.gutter)
    }

    /// 目前播放 (redesign): while playing on the transcript, after a manual scroll, a floating jump back to the line.
    @ViewBuilder private func nowPlayingJump(_ proxy: ScrollViewProxy) -> some View {
        if tab == 1, player.playing, let c = current, Date().timeIntervalSince(userScrolledAt) < 4 {
            Button { userScrolledAt = .distantPast; withAnimation { proxy.scrollTo(c, anchor: .center) } } label: {
                Label(L("now_playing_jump"), systemImage: "waveform").font(.footnote.weight(.semibold))
            }
            .buttonStyle(.voxProminent).buttonBorderShape(.capsule).controlSize(.small)
            .shadow(color: .black.opacity(0.15), radius: 4, y: 2)
            .padding(.bottom, 76)
        }
    }
    /// onAppear work, out of the body chain so the solver sees one call, not three closures.
    private func appear(_ proxy: ScrollViewProxy) {
        if searching, semantic, !query.isEmpty { semSearch() }
        if let t = Dev.env["VOX_PLAYAT"].flatMap(Double.init) { DispatchQueue.main.asyncAfter(deadline: .now() + 1) { player.seek(t); if !player.playing { player.toggle() } } }
        if Dev.env["VOX_SCROLL"] != nil { DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { proxy.scrollTo("stats", anchor: .top) } }
        if let t = openAt { openAtSeek(t, proxy) }
        if let sc = Dev.env["VOX_CITE_SCRIPT"] { devScript(sc) }
    }
    /// DEV (device checks without UI Automation): VOX_CITE_SCRIPT="2=cite:22;5=close;…" runs the same calls a tap does,
    /// at those seconds after the meeting opens — cite:S, verify:S, ask:S, outside, close, full, tab:N, pause,
    /// title:X / titledone, sum:X / sumdone, line:I:X / linedone, move:I:K, mergeask:A:B / merge, rename:K, delete, dismiss.
    private func devScript(_ sc: String) {
        for step in sc.split(separator: ";") {
            let kv = step.split(separator: "=", maxSplits: 1).map(String.init); guard kv.count == 2, let at = Double(kv[0]) else { continue }
            let a = kv[1].split(separator: ":", maxSplits: 2).map(String.init), arg = { (i: Int) in a.count > i ? a[i] : "" }
            DispatchQueue.main.asyncAfter(deadline: .now() + at) {
                switch a[0] {
                case "cite", "verify": openCite(Double(arg(1)) ?? 0)
                case "ask": askCitation(Double(arg(1)) ?? 0)
                case "outside": summaryTapped()
                case "close": closeCite()
                case "full": if let c = cite, v.lines.indices.contains(c.turn) { citeFull(v.lines[c.turn].id) }
                case "tab": tab = Int(arg(1)) ?? 0
                case "pause": player.pause()
                case "title": draft = v.title + arg(1); renamingTitle = true
                case "titledone": renamingTitle = false; commitTitle()
                case "sum": draft = v.summary + arg(1); editingSummary = true
                case "sumdone": saveSummaryEdit()
                case "line": if let i = Int(arg(1)), v.lines.indices.contains(i) { editingLine = v.lines[i].id; draft = v.lines[i].text + arg(2) }
                case "linedone": saveLineEdit()
                case "move": if let i = Int(arg(1)), let k = Int(arg(2)), s.lines.indices.contains(i) { reassign(s.lines[i].id, k) }
                case "mergeask": if let f = Int(arg(1)), let t = Int(arg(2)) { merging = (f, t) }
                case "merge": if let (f, t) = merging { merge(f, t) }; merging = nil
                case "rename": renamingSpeaker = Int(arg(1))
                case "delete": player.stop(); Model.shared.library.remove(s); dismissMeeting()
                default: renamingSpeaker = nil; editingLine = nil; editingSummary = false; renamingTitle = false
                }
            }
        }
    }
    /// Open the transcript search (magnifier): transcript tab, field focused, embedder preloading.
    private func openSearch() { tab = 1; searching = true; searchFocus = true; Self.preloadEmbedder() }
    /// An Ask citation tapped: the sheet closes onto the same tab and the citation preview opens there (as a summary pill).
    private func askCitation(_ t: Double) {
        askMeeting = nil
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { openCite(t) }
    }
    /// Undo the resummary: restore the pre-run summary/title/notes/actions/reader.
    private func undoResummary() {
        guard let old = undoable else { return }
        s.summary = old.summary; s.title = old.title; s.titleUserSet = old.titleUserSet; s.notes = old.notes; s.actionsEdited = old.actionsEdited; s.summaryUserSet = old.summaryUserSet; s.reader = old.reader; save(s)
        withAnimation { undoable = nil }
    }
    /// The speaker-undo banner timed out: clear it, and ask "re-summarize?" if the edit changed what was said.
    private func expireSpeakerUndo(_ u: SpeakerUndo) {
        guard speakerUndo == u else { return }
        withAnimation { speakerUndo = nil }
        if (!s.summary.isEmpty || s.actionItems != nil) && !u.nameOnly { transcriptDirty = true }
    }
    private var undoToasts: SessionUndoToasts {
        let u = speakerUndo
        return SessionUndoToasts(resummary: undoable != nil, speaker: u.map { ($0.id, $0.message) }, busy: busy,
            undoResummary: { undoResummary() }, expireResummary: { undoable = nil },
            undoSpeaker: { if let u { undoSpeakerEdit(u) } }, expireSpeaker: { if let u { expireSpeakerUndo(u) } })
    }
    /// VoiceOver hears what sighted users see change (a copy, a moved boundary): no toast on screen.
    private func announce(_ t: String) { UIAccessibility.post(notification: .announcement, argument: t) }
    // A run started on this meeting: the "re-summarize?" question is moot (the run re-reads the meeting).
    private func busyChanged(_ b: Bool) { if b { transcriptDirty = false } }
    // The index this search was waiting for is written: run the ≈ pass again (Android: indexingIds re-runs it).
    private func indexingLanded(_ ids: Set<UUID>) {
        if semIndexing, !ids.contains(s.id), hasIndex { semSearch() }
    }
    /// Re-transcribe (true) / re-summarize (false), asking first when it would replace the user's own edits.
    private func askRerun(_ transcribe: Bool) {
        if UserEdits.needsConfirm(summaryEdited: s.summaryUserSet, linesEdited: s.linesUserEdited, transcribe: transcribe) { confirmRerun = transcribe }
        else { rerun(s, transcribe) }
    }
    /// Whether the summary-edit Done button is enabled (non-blank draft).
    private var summaryEditDoneEnabled: Bool { !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    /// Save the summary edit.
    private func saveSummaryEdit() {
        let t = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        editingSummary = false
        // Saved unchanged: the stored text stays (not the converted copy the sheet opened on).
        if ScreenScript.typed(t, shown: v.summary.trimmingCharacters(in: .whitespacesAndNewlines)) != nil, t != s.summary { s.summary = t; s.summaryUserSet = true; save(s) }
    }
    /// Whether the actions-edit Done button is enabled (non-blank draft).
    private var actionsEditDoneEnabled: Bool { !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    /// Save the action-items edit (empty means cleared: stored as "-").
    private func saveActionsEdit() {
        let t = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        editingActions = false
        if ScreenScript.typed(t, shown: (v.actionItems ?? "").trimmingCharacters(in: .whitespacesAndNewlines)) != nil, t != s.actionItems { s.actionsEdited = t.isEmpty ? "-" : t; s.summaryUserSet = true; save(s) }
    }
    // DEV: VOX_RESUM re-runs the summary on appear (README-animation harness).
    private func devResumTask() { if Dev.env["VOX_RESUM"] != nil { rerun(s, false) } }
    // DEV: VOX_USEREDIT=summary|line makes a real hand-edit through the sheets' Done; VOX_ASKRERUN=resum|retx then
    // asks for that re-run (the confirm alert shows when the meeting holds hand-edits, also after a relaunch).
    private func devUserEditTask() async {
        guard Dev.on, Dev.env["VOX_USEREDIT"] != nil || Dev.env["VOX_ASKRERUN"] != nil else { return }
        try? await Task.sleep(nanoseconds: 2_000_000_000)
        switch Dev.env["VOX_USEREDIT"] {
        case "summary": draft = "✎ " + s.summary; saveSummaryEdit()
        case "line": if let l = s.lines.first { tab = 1; editingLine = l.id; draft = "✎ " + l.text; saveLineEdit() }
        default: break
        }
        try? await Task.sleep(nanoseconds: 1_000_000_000)
        if let k = Dev.env["VOX_ASKRERUN"] { askRerun(k == "retx") }
    }
    // DEV: VOX_BOUNDARY=N opens the editor on the N-th speaker change, VOX_SPLIT=N the split editor on line N.
    private func devBoundaryTask() async {
        guard Dev.on, Dev.env["VOX_BOUNDARY"] != nil || Dev.env["VOX_SPLIT"] != nil else { return }
        try? await Task.sleep(nanoseconds: 1_500_000_000)
        tab = 1
        if let n = Dev.env["VOX_SPLIT"].flatMap(Int.init) { splitAt = min(max(0, n), s.lines.count - 1) }
        else if let n = Dev.env["VOX_BOUNDARY"].flatMap(Int.init) { openDevSeam(n) }
    }
    /// DEV: open the N-th speaker-change seam in the boundary editor.
    private func openDevSeam(_ n: Int) {
        let seams = s.lines.indices.dropFirst().filter { s.lines[$0].speaker != s.lines[$0 - 1].speaker }
        if seams.indices.contains(n) { seamAt = seams[n] }
    }
    // DEV: VOX_MERGE=confirm asks to merge the first speaker into the second; =apply merges, then undoes after 5 s.
    private func devMergeTask() async {
        guard let mode = Dev.env["VOX_MERGE"] else { return }
        var ids: [Int] = []; for l in s.lines where !ids.contains(l.speaker) { ids.append(l.speaker) }
        guard ids.count >= 2 else { return }
        try? await Task.sleep(nanoseconds: 2_000_000_000)
        if mode == "apply" { merge(ids[0], ids[1]); try? await Task.sleep(nanoseconds: 5_000_000_000); if let u = speakerUndo { undoSpeakerEdit(u) } }
        else { merging = (ids[0], ids[1]) }
    }
    /// The reading model changed under this summary (settings): offer a re-summarize. Not for a received meeting's
    /// own summary: that is the sender's model, not a stale one (UserEdits.summaryStale).
    private func checkSummaryStale() {
        if UserEdits.summaryStale(reader: s.reader, current: Prefs.readerId, received: s.receivedReader, hasSummary: !s.summary.isEmpty, hasAudio: s.audio != nil) { summaryStale = true }
    }
    /// The rename alert's Done: the user's title (a blank one restores the automatic title).
    private func commitTitle() { guard ScreenScript.typed(draft, shown: v.title) != nil else { return }; let before = (s.title, s.titleUserSet); s.rename(draft); if (s.title, s.titleUserSet) != before { save(s) } }
    /// The session toolbar, out of the body chain so the solver sees one call.
    @ToolbarContentBuilder private func toolbar() -> some ToolbarContent {
        SessionToolbar(
            showUndo: !undoSteps.isEmpty || !redoSteps.isEmpty,
            canUndo: canUndo, canRedo: canRedo, busy: busy,
            hasLines: !s.lines.isEmpty, hasAudio: s.audio != nil, noSpeech: s.noSpeech,
            askMeetingReady: askMeetingReady, title: v.title, displayTitle: refs(v.title, screen: false),
            onUndo: { undoEdit() }, onRedo: { redoEdit() }, onSearch: { openSearch() },
            onRename: { draft = v.title; renamingTitle = true },
            onAsk: { askMeeting = "" }, onShare: { sharing = .of(s) },
            onRetranscribe: { askRerun(true) }, onResummarize: { askRerun(false) },
            hasSummary: !v.summary.isEmpty,
            onCopySummary: { UIPasteboard.general.string = ShareCore.withNotice(refs(v.summary, screen: false), L("export_ai_notice")); Haptics.success(); announce(L("summary_copied")) },
            onEditSummary: { draft = v.summary; editingSummary = true },
            onDelete: { deletingMeeting = true },
            adjustingSeams: adjustingSeams, onAdjustSeams: { toggleSeams() }, onReplace: { replaceFrom = searching ? query.trimmingCharacters(in: .whitespaces) : "" }, showTitle: vSize == .compact || !titleVisible)
    }
    private func toggleSeams() { withAnimation { adjustingSeams.toggle(); if adjustingSeams { tab = 1 } } }
    /// The scroll page, out of the body chain so the solver sees one call.
    private func scrollPage(_ proxy: ScrollViewProxy) -> some View {
        SessionScrollPage(proxy: proxy, tab: $tab, summary: AnyView(summaryTab.contentShape(Rectangle()).simultaneousGesture(TapGesture().onEnded { summaryTapped() })), transcript: AnyView(transcriptTab),
            appear: { appear(proxy) }, scrolled: { userScrolledAt = Date() },
            follow: followScroll(proxy), sessionId: s.id, busy: busy,
            playerAvailable: player.available, playerBar: AnyView(playerBar), meta: AnyView(metaLine),
            preview: adjustingSeams ? AnyView(seamDoneBar) : (cite == nil ? nil : AnyView(citePreview)),
            // Landscape: the title sits in the bar's empty middle, which gives its height back to the text.
            title: vSize == .compact ? AnyView(EmptyView()) : AnyView(SessionTitleHeader(title: refs(v.title, screen: false), busy: busy, visible: $titleVisible) { draft = v.title; renamingTitle = true }))
    }
    /// The way out of boundary adjusting, on screen while it is on (it was only in the ⋯ menu).
    private var seamDoneBar: some View {
        Button { toggleSeams() } label: { Text(L("seam_adjust_done")).frame(maxWidth: .infinity, minHeight: 32) }
            .buttonStyle(.voxProminent).padding(.horizontal, Vox.gutter).padding(.vertical, 8).background(Vox.raised)
            .accessibilityIdentifier("seam-done")
    }
    private var metaLine: some View {
        SessionMetaLine(meta: UiText.dateTime(v.meetingStart ?? v.date, locale: AppLanguage.current.locale) + " · " + Export.mmss(v.seconds),
            speakers: Array(Set(s.lines.map(\.speaker))).sorted(), tint: { tint($0) }, name: { [v] in v.name($0) })
    }
    /// Whether the line-edit Done button is enabled (non-blank draft).
    private var lineEditDoneEnabled: Bool { !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    /// Save the line-text edit (like Android: an emptied line is not a save).
    private func saveLineEdit() {
        let t = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        // Saved unchanged: the stored line stays (the sheet opened on the converted text).
        let shownText = v.lines.first(where: { $0.id == editingLine })?.text.trimmingCharacters(in: .whitespacesAndNewlines)
        if let id = editingLine, !t.isEmpty, shownText.map({ ScreenScript.typed(t, shown: $0) != nil }) ?? true,
           let i = s.lines.firstIndex(where: { $0.id == id }), s.lines[i].text != t {
            let before = (s.lines, s.speakerNames, s.speakerPeople); s.lines[i].text = t; s.linesUserEdited = true; record(before); edited() }
        editingLine = nil
    }
    private var replaceSheet: some View {
        FindReplaceSheet(shown: v, find: replaceFrom ?? "", replacement: Dev.env["VOX_REPLACE_WITH"] ?? "", refs: { refs($0) }, tint: { tint($0) },
            onApply: { replaceFrom = nil; replaceAll($0, $1) }, onCancel: { replaceFrom = nil })
    }
    /// The ticked matches replaced in one step, saved at once like a boundary edit, with an Undo banner; once it is gone
    /// and the transcript changed, the usual "re-summarize?" question.
    private func replaceAll(_ ms: [FindReplace.Match], _ replacement: String) {
        guard !busy, let r = FindReplace.apply(s, shown: v, ms, replacement, script: AppLanguage.current.script) else { return }
        let before = (s.lines, s.speakerNames, s.speakerPeople), texts = SessionTexts(s)
        s = r.session
        record(before, texts: (texts, SessionTexts(s))); save(s)
        let message = L("replace_done", r.count), earlier = speakerUndo != nil && !(speakerUndo?.nameOnly ?? false)
        withAnimation { speakerUndo = SpeakerUndo(message: message, lines: before.0, names: before.1, people: before.2, after: s.lines.map(\.speaker), earlierEdit: earlier, nameOnly: !(r.lines || earlier), step: undoSteps.last?.id) }
        announce(message)
        if searching { semSearch() }
    }
    /// A run saved this meeting (JobRunner posts voxSessionSaved): re-read it, drop a
    /// mid-run rename sheet, surface the resummary undo, DEV-dump the resum trace.
    private func sessionSaved(_ n: NotificationCenter.Publisher.Output) {
        guard let new = n.object as? Session, new.id == s.id else { return }
        if busy { renamingSpeaker = nil }   // a run re-reads the meeting: a mid-run name is moot, drop the sheet
        s = new
        if let old = n.userInfo?["undo"] as? Session, !old.summary.isEmpty { withAnimation { undoable = old } }
        if Dev.env["VOX_RESUM"] != nil { sessionSavedDump(n, new) }
    }
    /// DEV VOX_RESUM trace: what the run saved, for the README-animation harness.
    private func sessionSavedDump(_ n: NotificationCenter.Publisher.Output, _ new: Session) {
        if Dev.env["VOX_RESUM"] != nil { try? "undo=\(n.userInfo?["undo"] != nil) names=\(new.speakerNames ?? [:]) reader=\(new.reader ?? "-") summary=\(new.summary.prefix(80))".write(to: FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("resum.txt"), atomically: true, encoding: .utf8) }
    }
    /// Snapshot of the follow-scroll state for the SessionFollow modifier (one call in the chain, not four closures).
    private func followScroll(_ proxy: ScrollViewProxy) -> SessionFollowScroll {
        SessionFollowScroll(proxy: proxy, playing: player.playing, queryEmpty: query.isEmpty, tab: tab, userScrolledAt: userScrolledAt,
            current: current, match: match, matchId: hits.indices.contains(match) ? hits[match].id : nil, jumpTo: jumpTo,
            firstHitId: hits.first?.id, resultsOpen: resultsOpen, hasResults: !meetingResults.isEmpty,
            onFollow: { proxy.scrollTo($0, anchor: .center) })
    }
    /// openAt deep-link (a library search hit, a library Ask citation): the citation preview on the line at t, as a
    /// summary pill; 「在逐字稿中查看」 goes on to the transcript.
    private func openAtSeek(_ t: Double, _ proxy: ScrollViewProxy) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) {
            let i = MeetingSearch.lineAt(starts: s.lines.map(\.start), t)
            openCite(s.lines.indices.contains(i) ? s.lines[i].start : t)
        }
    }

    var body: some View {
        ScrollViewReader { proxy in
            scrollPage(proxy)
                .overlay(alignment: .bottom) { nowPlayingJump(proxy) }
        }
        .environment(\.speakerRefs, { [v] t in
            SpeakerRefs.resolveNeutral(t, named: { id in v.speakerNames?[String(id)].flatMap { $0.isEmpty ? nil : $0 } }, known: Set(v.lines.map(\.speaker)), wrap: SpeakerRefs.unbreakable)
        })
        .navigationTitle(refs(v.title, screen: false)).navigationBarTitleDisplayMode(.inline)
        .toolbar { toolbar() }
        .sheet(item: $sharing) { t in MeetingShareSheet(target: t) { sharing = nil } }
        // In-meeting Ask: this meeting's excerpts only; a citation moves the transcript and the player there.
        .sheet(isPresented: Binding(get: { askMeeting != nil }, set: { if !$0 { askMeeting = nil } })) {
            AskSheet(m: Model.shared, initial: askMeeting ?? "", open: { _, t in askCitation(t) }, meeting: s, searchTranscript: { askMeeting = nil; openSearch() })
        }
        .sheet(isPresented: $renamingTitle) {
            TitleRenameSheet(draft: $draft, onCancel: { renamingTitle = false }, onDone: { renamingTitle = false; commitTitle() })
        }
        // Naming a speaker: the people picker (docs/design/speaker-tags.md §2.1), not a free-text alert any more.
        .environment(\.renameSpeaker, busy ? nil : { renamingSpeaker = $0 })
        .sheet(isPresented: Binding(get: { renamingSpeaker != nil && !busy }, set: { if !$0 { renamingSpeaker = nil } }), onDismiss: { player.endPreview() }) {
            if let k = renamingSpeaker {
                SessionRenameSheet(session: s, speakerKey: k, sessions: Model.shared.library.sessions,
                    canPlaySample: player.available,
                    speaker: pickerSpeaker(k), speakers: pickerSpeakers,
                    onPlaySample: { playSample(k) },
                    onLink: { renamingSpeaker = nil; link(k, $0) },
                    onNew: { n in renamingSpeaker = nil; if let p = PeopleStore.shared.newPerson(n) { link(k, p) } else { link(k, n) } },
                    onClear: { renamingSpeaker = nil; clearName(k) },
                    onMerge: { renamingSpeaker = nil; merge(k, $0) },
                    onDismiss: { renamingSpeaker = nil })
            }
        }
        .modifier(VoiceOutlierPrompt())
        .modifier(NewPersonEmailPrompt())
        // A sheet, not an alert: an alert's field shows one line of a paragraph-long utterance.
        .sheet(isPresented: Binding(get: { editingLine != nil }, set: { if !$0 { editingLine = nil } })) {
            if editingLine != nil {
                SessionLineEditSheet(draft: $draft, doneEnabled: lineEditDoneEnabled, onCancel: { editingLine = nil }, onDone: { saveLineEdit() })
            }
        }
        .confirmationDialog(merging.map { L("speaker_merge_confirm", v.name($0.0), v.name($0.1)) } ?? "",
                            isPresented: Binding(get: { merging != nil }, set: { if !$0 { merging = nil } }), titleVisibility: .visible) {
            Button(L("speaker_merge")) { if let (f, t) = merging { merge(f, t) }; merging = nil }
            Button(L("cancel"), role: .cancel) { merging = nil }
        }
        // VoiceOver route for per-line re-attribution: one row per other speaker, same reassign as the menu.
        .sheet(isPresented: Binding(get: { moveLine != nil }, set: { if !$0 { moveLine = nil } })) {
            if let id = moveLine, let i = s.lines.firstIndex(where: { $0.id == id }) {
                SessionMoveLineSheet(lineId: id, lineSpeaker: s.lines[i].speaker,
                    speakers: Array(Set(s.lines.map(\.speaker))).sorted(),
                    tint: { tint($0) }, name: { [v] in v.name($0) },
                    onPick: { moveLine = nil; reassign(id, $0) },
                    onCancel: { moveLine = nil })
            }
        }
        .sheet(isPresented: Binding(get: { seamAt != nil }, set: { if !$0 { player.endPreview(); seamAt = nil } })) {
            if let k = seamAt, k >= 1, k < s.lines.count {
                SessionSeamSheet(seam: k, lines: s.lines,
                    tint: { tint($0) }, name: { [v] in v.name($0) },
                    canPlay: player.available,
                    onPreview: { player.preview(from: $0, to: $1) },
                    onApply: { player.endPreview(); seamAt = nil; moveBoundary(k, $0) },
                    onCancel: { player.endPreview(); seamAt = nil })
            }
        }
        .sheet(isPresented: Binding(get: { splitAt != nil }, set: { if !$0 { player.endPreview(); splitAt = nil } })) {
            if let li = splitAt, s.lines.indices.contains(li) {
                SessionSplitSheet(index: li, lines: s.lines,
                    tint: { tint($0) }, name: { [v] in v.name($0) },
                    canPlay: player.available,
                    onPreview: { player.preview(from: $0, to: $1) },
                    onApply: { player.endPreview(); splitAt = nil; splitLine(li, $0, $1) },
                    onCancel: { player.endPreview(); splitAt = nil })
            }
        }
        .task { await devBoundaryTask() }
        .alert(L("transcript_changed_resummarize"), isPresented: Binding(get: { transcriptDirty && !busy }, set: { transcriptDirty = $0 })) {
            if s.audio != nil && !s.noSpeech { Button(L("re_summarize")) { askRerun(false) } }
            Button(L("cancel"), role: .cancel) {}
        }
        // A re-run would replace what the user typed: ask first (Android RerunAsk).
        .confirmationDialog(L(confirmRerun == true ? "confirm_retranscribe_title" : "confirm_resummarize_title"), isPresented: Binding(get: { confirmRerun != nil }, set: { if !$0 { confirmRerun = nil } }), titleVisibility: .visible) {
            Button(L(confirmRerun == true ? "re_transcribe" : "re_summarize"), role: .destructive) { if let t = confirmRerun { confirmRerun = nil; rerun(s, t) } }
            Button(L("cancel"), role: .cancel) { confirmRerun = nil }
        } message: { Text(L(confirmRerun == true ? "confirm_retranscribe_body" : "confirm_resummarize_body")) }
        .sheet(isPresented: $agentOpen) {
            AgentPanel(agent: busy ? Model.shared.screen.agent : savedAgent)
        }
        .alert(L("delete_confirm", v.title), isPresented: $deletingMeeting) {
            Button(L("delete"), role: .destructive) { player.stop(); Model.shared.library.remove(s); Haptics.destructive(); dismissMeeting() }
            Button(L("cancel"), role: .cancel) {}
        }
        .alert(alertText ?? "", isPresented: Binding(get: { alertText != nil }, set: { if !$0 { alertText = nil } })) {
            Button(L("ok"), role: .cancel) {}
        }
        .sheet(isPresented: $editingSummary) {
            SessionTextEditSheet(draft: $draft, title: L("tab_summary"), doneEnabled: summaryEditDoneEnabled,
                onCancel: { editingSummary = false }, onDone: { saveSummaryEdit() })
        }
        .sheet(isPresented: $editingActions) {
            SessionTextEditSheet(draft: $draft, title: L("card_action_items"), doneEnabled: actionsEditDoneEnabled,
                onCancel: { editingActions = false }, onDone: { saveActionsEdit() })
        }
        .alert(L("summary_settings_changed"), isPresented: $summaryStale) {
            Button(L("re_summarize")) { askRerun(false) }
            Button(L("cancel"), role: .cancel) {}
        }
        .task { devResumTask() }
        .task { await devUserEditTask() }
        .task { await devMergeTask() }
        .task { checkSummaryStale() }
        .task { if Dev.env["VOX_SHARE"] != nil { try? await Task.sleep(nanoseconds: 1_500_000_000); sharing = .of(s) } }
        .onReceive(NotificationCenter.default.publisher(for: .voxSessionSaved)) { sessionSaved($0) }
        .modifier(undoToasts)
        .sheet(isPresented: Binding(get: { replaceFrom != nil && !busy }, set: { if !$0 { replaceFrom = nil } })) { replaceSheet }
        .onChange(of: busy) { _, b in busyChanged(b) }
        .onReceive(LibraryIndexer.shared.$indexing) { indexingLanded($0) }
        .onDisappear { player.stop() }
    }

    /// Android LineMenu: edit the text, move this line to another speaker, or merge this speaker into another.
    @ViewBuilder private func lineMenu(_ l: Utterance) -> some View {
        Button { editingLine = l.id; draft = l.text } label: { Label(L("cd_edit"), systemImage: "pencil") }
        if BoundaryEdits.tokenize(l.text).count > 1, let i = s.lines.firstIndex(where: { $0.id == l.id }) {
            Button { splitAt = i } label: { Label(L("line_split"), systemImage: "arrow.up.and.down") }
        }
        let others = Array(Set(s.lines.map(\.speaker))).sorted().filter { $0 != l.speaker }
        if !others.isEmpty {
            Section(L("speaker_move_line")) { ForEach(others, id: \.self) { k in Button(v.name(k)) { reassign(l.id, k) } } }
            Section(L("speaker_merge_into")) { ForEach(others, id: \.self) { k in Button(v.name(k)) { merging = (l.speaker, k) } } }
            Button { toggleSeams() } label: { Label(L(adjustingSeams ? "seam_adjust_done" : "seam_adjust"), systemImage: "arrow.up.and.down") }
        }
    }
    /// Android SpeakerEdits: plain relabels, ids kept (labels and colours stay put); a speaker left without lines loses its name.
    private func reassign(_ id: UUID, _ to: Int) {
        guard let i = s.lines.firstIndex(where: { $0.id == id }) else { return }
        let before = (s.lines, s.speakerNames, s.speakerPeople)
        let old = s.lines[i].speaker; s.lines[i].speaker = to
        if !s.lines.contains(where: { $0.speaker == old }) { dropName(old) }
        speakerEdited(L("speaker_line_moved"), before)
    }
    private func merge(_ from: Int, _ into: Int) {
        let before = (s.lines, s.speakerNames, s.speakerPeople)
        for i in s.lines.indices where s.lines[i].speaker == from { s.lines[i].speaker = into }
        dropName(from); speakerEdited(L("speaker_merged"), before)
    }
    /// Saved at once with an Undo banner; the "re-summarize?" question waits until the banner is gone.
    private func speakerEdited(_ message: String, _ before: ([Utterance], [String: String]?, [String: String]?), nameOnly: Bool = false) {
        record(before)
        save(s)
        withAnimation { speakerUndo = SpeakerUndo(message: message, lines: before.0, names: before.1, people: before.2, after: s.lines.map(\.speaker), earlierEdit: speakerUndo != nil && !(speakerUndo?.nameOnly ?? false), nameOnly: nameOnly) }
    }
    // MARK: people (docs/design/speaker-tags.md): the picker's choices, undoable like a merge
    private var pickerSpeakers: [PickerSpeaker] {
        let doc = PeopleStore.shared.doc
        return Array(Set(s.lines.map(\.speaker))).sorted().map { k in PickerSpeaker(id: k, label: v.name(k), person: s.speakerPeople?[String(k)].flatMap { doc.byId($0)?.id }) }
    }
    private func pickerSpeaker(_ k: Int) -> PickerSpeaker { pickerSpeakers.first { $0.id == k } ?? PickerSpeaker(id: k, label: v.name(k), person: nil) }
    /// `k` is `p` of the directory.
    private func link(_ k: Int, _ p: Person) {
        let before = (s.lines, s.speakerNames, s.speakerPeople)
        var l = PeopleStore.links(s); l[k] = SpeakerLink(name: p.name, person: p.id); PeopleStore.apply(l, to: &s)
        speakerEdited(L("people_linked"), before, nameOnly: true)
        PeopleStore.shared.touch(p.id)
        VoiceLinks.impl?.confirmed(session: s.id, speaker: k, person: p.id)
    }
    /// A plain name, no person (Contacts access denied: no person, e-mail or voice recognition).
    private func link(_ k: Int, _ name: String) {
        let before = (s.lines, s.speakerNames, s.speakerPeople)
        var l = PeopleStore.links(s); l[k] = SpeakerLink(name: name); PeopleStore.apply(l, to: &s)
        speakerEdited(L("people_linked"), before, nameOnly: true)
    }
    /// Back to "Speaker n": the person stays in the directory.
    private func clearName(_ k: Int) {
        let was = s.speakerPeople?[String(k)]
        let before = (s.lines, s.speakerNames, s.speakerPeople)
        var l = PeopleStore.links(s); l[k] = nil; PeopleStore.apply(l, to: &s)
        speakerEdited(L("people_linked"), before, nameOnly: true)
        if let was { VoiceLinks.impl?.unlinked(session: s.id, speaker: k, person: was) }
    }
    /// A short clip of the speaker: its longest clean line (CleanSpeech), 3 s.
    private func playSample(_ k: Int) {
        guard let t = CleanSpeech.sampleStart(s.lines, speaker: k) else { return }
        player.preview(from: t, to: t + 3)
    }
    private func undoSpeakerEdit(_ u: SpeakerUndo) {
        withAnimation { speakerUndo = nil }
        if let id = u.step {   // find and replace: only while it is still the newest step
            if undoSteps.last?.id == id { undoEdit() }
            if u.earlierEdit && (!s.summary.isEmpty || s.actionItems != nil) { transcriptDirty = true }
            return
        }
        guard s.lines.map(\.speaker) == u.after else { return }   // the transcript changed since: nothing safe to restore
        if canUndo, undoSteps.last?.before == u.lines { undoEdit() } else { s.lines = u.lines; s.speakerNames = u.names; s.speakerPeople = u.people; save(s) }
        if u.earlierEdit && (!s.summary.isEmpty || s.actionItems != nil) { transcriptDirty = true }
    }
    private func dropName(_ k: Int) {
        s.speakerNames?[String(k)] = nil; if s.speakerNames?.isEmpty == true { s.speakerNames = nil }
        s.speakerPeople?[String(k)] = nil; if s.speakerPeople?.isEmpty == true { s.speakerPeople = nil }
    }    /// Push the edit that just turned `before` into the current transcript; a new edit drops the redo branch.
    private func record(_ before: ([Utterance], [String: String]?, [String: String]?), texts: (before: SessionTexts, after: SessionTexts)? = nil) {
        // An older step that no longer matches (a re-summarize replaced the session) is dropped.
        if let last = undoSteps.last, last.after != before.0 || last.afterNames != before.1 || last.afterPeople != before.2 { undoSteps = [] }
        undoSteps = Array((undoSteps + [Step(before: before.0, beforeNames: before.1, beforePeople: before.2, after: s.lines, afterNames: s.speakerNames, afterPeople: s.speakerPeople, texts: texts)]).suffix(50))
        redoSteps = []
    }
    private var canUndo: Bool { undoSteps.last.map { $0.after == s.lines && $0.afterNames == s.speakerNames && $0.afterPeople == s.speakerPeople } ?? false }
    private var canRedo: Bool { redoSteps.last.map { $0.before == s.lines && $0.beforeNames == s.speakerNames && $0.beforePeople == s.speakerPeople } ?? false }
    private func undoEdit() {
        guard canUndo, !busy, let st = undoSteps.popLast() else { return }
        s.lines = st.before; s.speakerNames = st.beforeNames; s.speakerPeople = st.beforePeople
        if let t = st.texts { t.before.restore(&s, from: t.after) }
        redoSteps.append(st); save(s)
        withAnimation { speakerUndo = nil }
    }
    private func redoEdit() {
        guard canRedo, !busy, let st = redoSteps.popLast() else { return }
        s.lines = st.after; s.speakerNames = st.afterNames; s.speakerPeople = st.afterPeople
        if let t = st.texts { t.after.restore(&s, from: t.before) }
        undoSteps.append(st); save(s)
        withAnimation { speakerUndo = nil }
    }
    /// Boundary moves and splits: saved at once, undoable from the toolbar; no "re-summarize?" question (like a relabel,
    /// they change who said a few words, not what was said).
    private func moveBoundary(_ seam: Int, _ split: Int) {
        let before = (s.lines, s.speakerNames, s.speakerPeople)
        let out = BoundaryEdits.move(s.lines, seam: seam, split: split)
        guard out != s.lines else { return }
        s.lines = out; record(before); save(s); announce(L("boundary_moved"))
    }
    private func splitLine(_ index: Int, _ at: Int, _ speaker: Int) {
        let before = (s.lines, s.speakerNames, s.speakerPeople)
        let out = BoundaryEdits.split(s.lines, index: index, at: at, speaker: speaker)
        guard out != s.lines else { return }
        s.lines = out; record(before); save(s); announce(L("line_split_done"))
    }
    /// DEV (README animation): VOX_BOUNDARY_STEPS="-1,-1" moves the open editor's marker by these steps, then applies.
    static var devDemo: [Int]? { Dev.on ? Dev.env["VOX_BOUNDARY_STEPS"].map { $0.split(separator: ",").compactMap { Int($0) } } : nil }
    private func edited() { save(s); if !s.summary.isEmpty || s.actionItems != nil { transcriptDirty = true } }   // Android: summary or action items

    private func stepMatch(_ d: Int) {
        guard !hits.isEmpty else { return }
        match = (match + d + hits.count) % hits.count
        if player.available { player.seek(hits[match].start) }
    }
    static func marked(_ text: String, _ q: String) -> AttributedString {
        var a = AttributedString(text)
        guard !q.isEmpty else { return a }
        var from = a.startIndex
        while let r = a[from...].range(of: q, options: .caseInsensitive) { a[r][Attr.Background.self] = .yellow.opacity(0.5); from = r.upperBound }
        return a
    }
    private func highlight(_ id: UUID) -> Color? { id == current ? Color.accentColor.opacity(0.18) : nil }

    /// Speaker name for the extracted SpeakerStats legend (Session.name's static body, verbatim:
    /// Session.name resolves to the instance method from here, so the static is not callable by name).
    static func nameOf(_ spk: Int, _ names: [String: String]?) -> String { names?[String(spk)].flatMap { $0.isEmpty ? nil : $0 } ?? L("speaker_n", spk + 1) }

}

extension SessionView {
    /// The unfolded search-results list under the transcript search bar.
    var sessionResultsList: some View {
        let q = sq, v = v
        return SessionResultsList(
            results: meetingResults,
            query: q,
            askMeetingReady: askMeetingReady,
            name: { v.name($0) },
            pick: { [self] in pick($0) },
            askMeeting: { [self] in askMeeting = query.trimmingCharacters(in: .whitespaces) }
        )
    }

    /// One header line over the notes / transcript result groups.
    func sessionResultsHeader(_ t: String, _ n: Int) -> some View {
        SessionResultsHeader(title: t, count: n)
    }

    /// One tappable result row (time pill, ≈ marker, speaker, marked snippet).
    func sessionResultRow(_ r: MeetingSearch.Result) -> some View {
        SessionResultRow(result: r, query: sq, name: { [v] in v.name($0) }, pick: { [self] in pick($0) })
    }
}

/// The run-status bar's pinned slot above the scrollable content (safeAreaInset top):
/// the inset's own tiny view, so the long SessionView body stays out of the solver's
/// way. Renders nothing while idle; the sticky-bar patch claims this slot.
struct SessionRunStatusTop: View {
    let id: UUID
    let busy: Bool
    var body: some View {
        if busy { RunStatusRow(id: id).padding(.horizontal, Vox.gutter) }
    }
}

/// A run (re-summarize, re-transcribe) on the open meeting: its status line and progress, as the live view's header
/// shows them (LiveJobView); until now nothing on this screen said anything was happening until the summary changed.
/// Its own view, so the model's changes redraw this row only.
private struct RunStatusRow: View {
    @ObservedObject private var m = Model.shared
    let id: UUID
    @Environment(\.dynamicTypeSize) private var typeSize
    var body: some View {
        let active = m.runner.activeJob == id
        let job = m.runner.waiting.first(where: { $0.id == id })
        if active || job != nil {
            VStack(alignment: .leading, spacing: 8) {
                // At AX sizes the engine load goes under the status instead of squeezing it.
                (typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8)) : AnyLayout(HStackLayout(spacing: 8))) {
                    // Decoration for the status text next to it (an SF Symbol would read its own name).
                    if active { ProgressView().controlSize(.small).accessibilityHidden(true) } else { Image(systemName: "clock").voxFore(Vox.warning).accessibilityHidden(true) }
                    Vox.hint(job.map(m.jobStatus) ?? m.screen.status).lineLimit(3)
                    Spacer(minLength: 0)
                    if active { HwStatusLine() }
                }
                if active { ProgressView(value: min(max(m.runner.jobProgress, 0), 1)) }
            }
            .padding(Vox.inset).frame(maxWidth: .infinity, alignment: .leading)
            .voxRow()
            .accessibilityIdentifier("session-run-status")
        }
    }
}

/// Calls `changed` while the user scrolls a scroll view by hand (a programmatic scrollTo does not count). iOS 18 reads
/// the scroll phase; iOS 17 has no phase, so a drag recognized alongside the scroll stands in (on iOS 18 such a gesture
/// can hold up the scroll itself, hence not used there).
struct UserScrollWatch: ViewModifier {
    let changed: () -> Void
    @ViewBuilder func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content.onScrollPhaseChange { old, new in
                func byHand(_ p: ScrollPhase) -> Bool { p == .interacting || p == .decelerating }
                if byHand(old) || byHand(new) { changed() }   // on the way out too: the hold-off counts from the end of a fling
            }
        } else {
            content.simultaneousGesture(DragGesture(minimumDistance: 10).onChanged { _ in changed() })
        }
    }
}

/// Android SpeakerStatsPanel: speaker count beside one stacked talk-time bar in the speakers' colours; tap for the per-speaker legend.
/// Takes the lines and names, not the Session: Session's == compares ids only, so SwiftUI kept the old bar after a merge.
struct SpeakerStats: View {
    let lines: [Utterance]
    let names: [String: String]?
    let palette: [Color]
    @State private var legend = false
    private var shares: [(spk: Int, pct: Double)] {
        SpeakerStatsModel.shares(lines)
    }
    var body: some View {
        let sh = shares
        if !sh.isEmpty {
            VStack(alignment: .leading, spacing: 8) {
            Button { withAnimation { legend.toggle() } } label: {
                HStack(spacing: 12) {
                    Text(sh.count == 1 ? L("speakers_one") : L("speaker_count", sh.count)).font(.subheadline.weight(.semibold)).foregroundStyle(.secondary)
                    SpeakerStatsBar(shares: sh, palette: palette)
                    // SF Symbols ship their own VoiceOver names; inside this tap target the chevron is
                    // decoration and only added "Chevron Up" noise after the speaker count.
                    Image(systemName: legend ? "chevron.up" : "chevron.down").font(.caption).foregroundStyle(.secondary).accessibilityHidden(true)
                }
                .frame(minHeight: 32).contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            // A Button (button trait, press highlight); the value names what the tap does (the chevron's job for sighted users).
            .accessibilityValue(L(legend ? "show_less" : "show_more"))
            if legend { SpeakerStatsLegend(shares: sh, names: names, palette: palette) }
            }
            .padding(.horizontal, 4)
        }
    }
}

/// The iOS disclosure affordance: an accent borderless button, a label and a chevron that points where the
/// content goes. Shared by Show more / Show less and Show process / Hide process.
struct ChevronToggle: View {
    let title: String
    let expanded: Bool
    let action: () -> Void
    var body: some View {
        Button(action: action) { Label(title, systemImage: expanded ? "chevron.up" : "chevron.down").labelStyle(TrailingIconLabel()).tapHeight() }
            .buttonStyle(.borderless).font(.subheadline)
    }
}

/// Title then icon, the order iOS uses for disclosure links.
struct TrailingIconLabel: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 4) { configuration.title; configuration.icon.imageScale(.small) }
    }
}

/// The player bar under a meeting (redesign): a compact 56 pt bar — play, the speaker-lane scrubber, time and speed;
/// the chevron expands it to −5 s / +5 s and volume. The saved meeting and the live view of a job share it.
struct PlayerBar: View {
    @ObservedObject var player: Player
    /// Who speaks when: (start, end, colour) per line, drawn as the scrubber's lane (empty: a plain track).
    var lanes: [(Double, Double, Color, Int)] = []
    var speakerName: (Int) -> String = { _ in "" }
    var speakerTint: (Int) -> Color = { _ in .clear }
    @State private var expanded = false
    @Environment(\.verticalSizeClass) private var vSize
    @ScaledMetric(relativeTo: .title2) private var side: CGFloat = 44
    private var target: CGFloat { min(max(side, 44), 60) }
    private var speed: String { player.rate == 1 ? "1×" : String(format: "%g×", player.rate) }
    var body: some View {
        VStack(spacing: 4) {
            HStack(spacing: 10) {
                Button { player.toggle() } label: {
                    Image(systemName: player.playing ? "pause.fill" : "play.fill").font(.body.weight(.semibold)).foregroundStyle(Vox.onAccent)
                        .contentTransition(.symbolEffect(.replace))
                        .frame(width: 40, height: 40).background(Vox.accent, in: Circle()).frame(width: 44, height: 44).contentShape(Circle())
                }.buttonStyle(.plain).accessibilityLabel(L(player.playing ? "pause" : "play")).dynamicTypeSize(...DynamicTypeSize.accessibility1)
                PlayerLaneScrubber(player: player, lanes: lanes)
                Text(Export.mmss(player.time) + " / " + Export.mmss(player.duration)).font(.caption.monospacedDigit()).foregroundStyle(Vox.ink2)
                    .lineLimit(1).fixedSize().accessibilityHidden(true).dynamicTypeSize(...DynamicTypeSize.accessibility1)
                Button { player.cycleRate() } label: {
                    Text(speed).font(.caption.weight(.semibold).monospacedDigit()).foregroundStyle(Vox.ink).lineLimit(1).fixedSize().frame(minWidth: 36, minHeight: 44)
                }.buttonStyle(.plain).accessibilityLabel(L("cd_speed")).accessibilityValue(speed).dynamicTypeSize(...DynamicTypeSize.accessibility1)
                Button { withAnimation(.snappy) { expanded.toggle() } } label: {
                    Image(systemName: "chevron.up").rotationEffect(.degrees(expanded ? 180 : 0)).font(.footnote.weight(.semibold)).foregroundStyle(Vox.ink3)
                        .frame(width: 32, height: 44).contentShape(Rectangle())
                }.buttonStyle(.plain).accessibilityLabel(L(expanded ? "cd_player_less" : "cd_player_more"))
            }
            .frame(minHeight: vSize == .compact ? 44 : 56)
            if expanded {
                HStack(spacing: 24) {
                    PlayerSkipBack(player: player, side: target)
                    PlayerSkipForward(player: player, side: target)
                    PlayerVolumeMenu(player: player).frame(width: target, height: target)
                }.dynamicTypeSize(...DynamicTypeSize.accessibility3).transition(.opacity)
                if !lanes.isEmpty { PlayerLaneFilters(player: player, speakers: Set(lanes.map(\.3)).sorted(), name: speakerName, tint: speakerTint).transition(.opacity) }
            }
        }
        .padding(.horizontal, Vox.gutter).padding(.vertical, 2)
        .frame(maxWidth: .infinity)
        .background(Vox.raised)
        .task(id: lanes.count) { player.gaps = SkipSilence.gaps(lanes.map { ($0.0, $0.1) }) }
        // A focus nothing shows or nothing matches would dim the whole timeline with no way back.
        .onChange(of: Set(lanes.map(\.3))) { _, ids in if let f = player.focus, !ids.contains(f) { player.focus = nil } }
        .onChange(of: expanded) { _, on in if !on { player.focus = nil } }
        .overlay(alignment: .top) { Vox.hairline.frame(height: 1) }
    }
}

/// The compact bar's scrubber: the speaker lane (each line in its speaker's tint) under the played part, a thumb, drag
/// to seek (the end of a drag plays). VoiceOver: an adjustable "1:48 / 7:38" (±5 s per swipe).
struct PlayerLaneScrubber: View {
    @ObservedObject var player: Player
    let lanes: [(Double, Double, Color, Int)]
    @State private var dragging = false
    var body: some View {
        GeometryReader { g in
            let w = max(1, g.size.width), d = max(1, player.duration), x = CGFloat(min(1, player.time / d)) * w
            ZStack(alignment: .leading) {
                Capsule().fill(Vox.fill).frame(height: 6)
                ForEach(Array(lanes.enumerated()), id: \.offset) { _, l in
                    Rectangle().fill(l.2.opacity(player.focus == nil ? 0.55 : (player.focus == l.3 ? 0.95 : 0.2))).frame(width: max(1, CGFloat((l.1 - l.0) / d) * w), height: 6).offset(x: CGFloat(l.0 / d) * w)
                }
                Capsule().fill(Vox.ink.opacity(0.25)).frame(width: x, height: 6)
                Circle().fill(Vox.accent).frame(width: dragging ? 18 : 14, height: dragging ? 18 : 14).offset(x: x - (dragging ? 9 : 7))
            }
            .frame(height: g.size.height)
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: 0)
                .onChanged { v in dragging = true; player.seek(Double(min(max(0, v.location.x / w), 1)) * d) }
                .onEnded { _ in dragging = false; if !player.playing { player.toggle() } })
        }
        .frame(height: 44)
        .accessibilityElement()
        .accessibilityLabel(L("cd_seek")).accessibilityValue(L("cd_seek_value", Export.mmss(player.time), Export.mmss(player.duration)))
        .accessibilityAdjustableAction { dir in
            switch dir { case .increment: player.seek(player.time + 5); case .decrement: player.seek(player.time - 5); @unknown default: break }
        }
    }
}

/// The expanded player's second row: 跳過靜音, and a chip per speaker (tap: the others' timeline bars dim; tap again: all).
struct PlayerLaneFilters: View {
    @ObservedObject var player: Player
    let speakers: [Int]
    let name: (Int) -> String
    let tint: (Int) -> Color
    var body: some View {
        HStack(spacing: 8) {
            Toggle(L("player_skip_silence"), isOn: $player.skipSilence).toggleStyle(.button).font(.footnote.weight(.semibold))
                .frame(minHeight: 44).accessibilityIdentifier("skipSilence")
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    ForEach(speakers, id: \.self) { k in
                        Button { player.focus = player.focus == k ? nil : k } label: {
                            VoxSpeakerChip(name: name(k), color: tint(k), selected: player.focus == k)
                                .frame(minHeight: 44).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain).accessibilityAddTraits(player.focus == k ? .isSelected : [])
                    }
                }
            }
        }
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
    }
}
