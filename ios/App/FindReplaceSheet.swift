import SwiftUI

/// "Find and replace" in the open meeting (Android FindReplaceSheet): the wrong text, the right one, then every
/// occurrence with its line, ticked, before anything changes. One button replaces the ticked ones in one step.
struct FindReplaceSheet: View {
    /// The meeting as shown (converted to the screen's Chinese script): what is searched is what is read.
    let shown: Session
    /// The generated texts' speaker marks (S1) as names, like the rest of the screen.
    let refs: (String) -> String
    let tint: (Int) -> Color
    let onApply: ([FindReplace.Match], String) -> Void
    let onCancel: () -> Void
    @State private var find: String
    @State private var replacement: String
    @State private var insideWords = false
    @State private var sources: [FindReplace.Source] = []
    @State private var found = FindReplace.Found()
    @State private var unticked = Set<FindReplace.Match>()
    @FocusState private var focus: Int?
    private let prefilled: Bool

    init(shown: Session, find: String, replacement: String = "", refs: @escaping (String) -> String, tint: @escaping (Int) -> Color,
         onApply: @escaping ([FindReplace.Match], String) -> Void, onCancel: @escaping () -> Void) {
        self.shown = shown; self.refs = refs; self.tint = tint; self.onApply = onApply; self.onCancel = onCancel
        _find = State(initialValue: find); _replacement = State(initialValue: replacement); prefilled = !FindReplace.blank(find)
    }

    /// Texts that would be left with nothing keep what they have: said on their rows, not counted.
    private var kept: Set<FindReplace.Key> {
        guard FindReplace.blank(replacement) else { return [] }
        let by = Dictionary(grouping: found.matches.filter { !unticked.contains($0) }, by: \.key)
        return Set(sources.filter { s in by[s.key].map { FindReplace.blank(FindReplace.replace(s.text, $0, replacement)) } ?? false }.map(\.key))
    }

    var body: some View {
        let kept = kept, chosen = found.matches.filter { !unticked.contains($0) && !kept.contains($0.key) }
        NavigationStack {
            List {
                Section {
                    field("replace_find", $find, 0, "replace-find")
                    field("replace_with", $replacement, 1, "replace-with")
                }
                Section {
                    counts(chosen.count)
                    if found.insideWords > 0 || insideWords {
                        tick(insideWords, { insideWords.toggle() }) { Text(L("replace_inside_words", found.insideWords)).font(.subheadline) }
                            .accessibilityIdentifier("replace-inside")
                    }
                    if !found.matches.isEmpty, replacement.isEmpty {
                        Text(L("replace_empty_note")).font(.footnote).foregroundStyle(Vox.ink2)
                    }
                }
                ForEach(FindReplace.Field.allCases, id: \.self) { group($0, kept) }
            }
            .listStyle(.insetGrouped).scrollDismissesKeyboard(.interactively)
            .accessibilityIdentifier("replace-list")
            .safeAreaInset(edge: .bottom) { apply(chosen) }
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(L("cancel")) { onCancel() } } }
            .navigationTitle(L("replace_title")).navigationBarTitleDisplayMode(.inline)
        }
        .presentationDetents([.large]).presentationDragIndicator(.visible)
        .onAppear { search(); if Dev.env["VOX_REPLACE"] == nil { focus = prefilled ? 1 : 0 } }
        .onChange(of: find) { _, t in if t.contains("\n") { find = t.replacingOccurrences(of: "\n", with: " ") }; search() }
        .onChange(of: replacement) { _, t in if t.contains("\n") { replacement = t.replacingOccurrences(of: "\n", with: " ") } }
        .onChange(of: insideWords) { _, _ in search() }
        // A run saved the meeting under the open sheet: the list is of what it holds now.
        .onChange(of: FindReplace.sources(shown)) { _, _ in search() }
    }

    private func search() {
        sources = FindReplace.sources(shown); unticked = []
        found = FindReplace.findShown(sources, find, insideWords: insideWords) { ScreenScript.now.query($0) }
    }

    private func field(_ label: String, _ text: Binding<String>, _ n: Int, _ id: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(L(label)).font(.caption).foregroundStyle(Vox.ink2).accessibilityHidden(true)
            TextField("", text: text).focused($focus, equals: n).autocorrectionDisabled().textInputAutocapitalization(.never)
                .submitLabel(n == 0 ? .next : .done).onSubmit { focus = n == 0 ? 1 : nil }
                .accessibilityLabel(L(label)).accessibilityIdentifier(id)
        }.contentShape(Rectangle()).onTapGesture { focus = n }
    }

    /// "14 matches · 12 selected", with Select all / none beside it (under it at the large text sizes).
    private func counts(_ chosen: Int) -> some View {
        let n = found.matches.count
        let note = FindReplace.blank(find) ? L("replace_intro") : n == 0 ? L("search_no_matches") : L(n == 1 ? "replace_matches_one" : "replace_matches", n, chosen)
        let text = Text(note).font(.subheadline).foregroundStyle(Vox.ink2).accessibilityIdentifier("replace-count")
        let all = Button(L(unticked.isEmpty ? "replace_select_none" : "select_all")) { unticked = unticked.isEmpty ? Set(found.matches) : [] }
            .buttonStyle(.borderless).font(.subheadline).accessibilityIdentifier("replace-all-none")
        return Group {
            if n == 0 { text } else {
                ViewThatFits(in: .horizontal) {
                    HStack { text.lineLimit(1); Spacer(minLength: 12); all }
                    VStack(alignment: .leading, spacing: 8) { text; all }
                }
            }
        }
        .onChange(of: note) { _, t in UIAccessibility.post(notification: .announcement, argument: t) }
    }

    @ViewBuilder private func group(_ f: FindReplace.Field, _ kept: Set<FindReplace.Key>) -> some View {
        let ms = found.matches.filter { $0.key.field == f }
        if !ms.isEmpty {
            Section(header: Text(L(Self.label(f)) + " · \(ms.count)").textCase(nil)) {
                ForEach(ms, id: \.self) { m in
                    tick(!unticked.contains(m), { if unticked.remove(m) == nil { unticked.insert(m) } }) { row(m, kept) }
                }
            }
        }
    }
    private static func label(_ f: FindReplace.Field) -> String {
        switch f { case .transcript: "search_results_transcript"; case .title: "replace_group_title"; case .summary: "tab_summary"; case .actions: "export_heading_actions" }
    }

    /// One match on its line: who and when (transcript), then the words around it.
    @ViewBuilder private func row(_ m: FindReplace.Match, _ kept: Set<FindReplace.Key>) -> some View {
        let said = m.key.field == .transcript
        // The transcript's sources come first, one per line.
        let text = said ? (sources.indices.contains(m.key.line) ? sources[m.key.line].text : "") : (sources.first { $0.key == m.key }?.text ?? "")
        let c = FindReplace.context(text, m)
        VStack(alignment: .leading, spacing: 2) {
            if said, shown.lines.indices.contains(m.key.line) {
                let l = shown.lines[m.key.line]
                HStack(spacing: TranscriptStyle.headerSpacing) {
                    Text(shown.name(l.speaker)).transcriptSpeaker(tint(l.speaker))
                    Text(Export.mmss(l.start)).transcriptTime()
                }
            }
            Text(Self.marked(said ? c.before : refs(c.before), c.hit, said ? c.after : refs(c.after))).font(.subheadline).lineLimit(4)
            if kept.contains(m.key), !unticked.contains(m) { Text(L("replace_kept_blank")).font(.caption).foregroundStyle(Vox.ink2) }
        }
    }
    private static func marked(_ b: String, _ hit: String, _ a: String) -> AttributedString {
        var h = AttributedString(hit); h.backgroundColor = Vox.highlight.opacity(0.5); h.inlinePresentationIntent = .stronglyEmphasized
        return AttributedString(b) + h + AttributedString(a)
    }

    /// A full-width row with a tick, one control for VoiceOver.
    private func tick<C: View>(_ on: Bool, _ toggle: @escaping () -> Void, @ViewBuilder _ content: () -> C) -> some View {
        Button(action: toggle) {
            HStack(alignment: .top, spacing: 12) {
                Image(systemName: on ? "checkmark.circle.fill" : "circle").font(.title3).foregroundStyle(on ? Color.accentColor : Color.secondary).accessibilityHidden(true)
                content().foregroundStyle(Color.primary).frame(maxWidth: .infinity, alignment: .leading)
            }.frame(minHeight: 32).contentShape(Rectangle())
        }
        .buttonStyle(.plain).accessibilityElement(children: .combine).accessibilityAddTraits(on ? [.isButton, .isSelected] : .isButton)
    }

    private func apply(_ chosen: [FindReplace.Match]) -> some View {
        Button { focus = nil; onApply(chosen, replacement) } label: {
            Text(chosen.isEmpty ? L("replace_apply_none") : L(chosen.count == 1 ? "replace_apply_one" : "replace_apply_n", chosen.count))
                .font(.headline).frame(maxWidth: .infinity)
        }
        .buttonStyle(.voxProminent).controlSize(.large).disabled(chosen.isEmpty).accessibilityIdentifier("replace-apply")
        .padding(.horizontal, Vox.gutter).padding(.vertical, 8).background(Vox.bg)
    }
}
