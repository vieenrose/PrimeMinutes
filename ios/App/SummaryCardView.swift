import SwiftUI
import CoreText

/// The finished summary, one paragraph at a time: a long press on one offers Copy, Edit and Share as image (#102).
struct SummaryParagraphs: View {
    let session: Session
    let refs: (String) -> String
    let names: [(String, Color)]
    let citable: Bool
    let onCopy: () -> Void
    let onEdit: () -> Void
    @State private var card: SummaryCard?
    /// A blank line of the summary, as tall as a line of its text.
    @ScaledMetric(relativeTo: .body) private var blankLine: CGFloat = 26
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ForEach(Array(SummaryCard.paragraphs(session.summary).enumerated()), id: \.offset) { _, p in
                CiteText(Markdown.render(refs(p.text), anchors: citable ? Vox.accent : nil, speakers: names))
                    .font(Vox.fontBody).lineSpacing(6).foregroundStyle(Vox.ink)
                    .frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                    .contextMenu { CardActionItems(onCopy: onCopy, onEdit: onEdit, wholeSummary: true, onShareCard: made(p.text).map { c in { card = c } }) }
                    .padding(.top, p.spaced ? blankLine : 0)
            }
        }
        .sheet(item: $card) { SummaryCardSheet(card: $0) { card = nil } }
    }
    private func made(_ p: String) -> SummaryCard? { SummaryCard(title: Export.refs(session.title, session), paragraph: Export.refs(p, session)) }
}

extension SummaryCardPages {
    /// Fixed light colours, whatever the app's appearance: the card leaves the phone. The text follows the user's size, within bounds.
    init(_ c: SummaryCard, size: DynamicTypeSize) {
        let traits = UITraitCollection(preferredContentSizeCategory: UIContentSizeCategory(min(max(size, .large), .accessibility2)))
        let language = AppLanguage.current.cjkLanguage
        func part(_ t: AttributedString, _ style: UIFont.TextStyle, _ ink: VoxPalette.Pair, bold: Bool = false, digits: Bool = false) -> NSAttributedString {
            let base = UIFont.preferredFont(forTextStyle: style, compatibleWith: traits), out = NSMutableAttributedString()
            for run in t.runs {
                let intent = run.inlinePresentationIntent ?? []
                var font = digits ? UIFont.monospacedDigitSystemFont(ofSize: base.pointSize, weight: .regular) : intent.contains(.code) ? .monospacedSystemFont(ofSize: base.pointSize, weight: .regular) : base
                var traits = font.fontDescriptor.symbolicTraits
                if bold || intent.contains(.stronglyEmphasized) { traits.insert(.traitBold) }
                if intent.contains(.emphasized) { traits.insert(.traitItalic) }
                if let d = font.fontDescriptor.withSymbolicTraits(traits) { font = UIFont(descriptor: d, size: 0) }
                // The language picks the glyphs a Han character has in Taiwan or in China.
                out.append(NSAttributedString(string: String(t[run.range].characters), attributes: [
                    .init(kCTFontAttributeName as String): font, .init(kCTLanguageAttributeName as String): language,
                    .init(kCTForegroundColorAttributeName as String): UIColor(rgb: ink.light).cgColor]))
            }
            return out
        }
        self.init(title: part(AttributedString(c.title), .title3, VoxPalette.ink, bold: true), text: part(Markdown.render(c.text), .body, VoxPalette.ink),
                  times: part(AttributedString(c.timesLine), .footnote, VoxPalette.ink2, digits: true), name: part(AttributedString(L("app_name")), .caption1, VoxPalette.ink3, bold: true),
                  notice: part(AttributedString(L("card_ai_notice")), .caption1, VoxPalette.ink3),
                  paper: UIColor(rgb: VoxPalette.bg.light).cgColor, rule: UIColor(rgb: VoxPalette.hairline.light).cgColor)
    }
    /// Off the main thread: a very long paragraph takes a moment to set.
    nonisolated static func laidOut(_ c: SummaryCard, size: DynamicTypeSize) async -> SummaryCardPages { SummaryCardPages(c, size: size) }
    nonisolated func preview(_ i: Int) async -> UIImage? { Task.isCancelled ? nil : image(i, scale: 2).map { UIImage(cgImage: $0) } }
}

/// One picture of the preview: drawn at a reduced size when it scrolls into view, let go when it leaves.
private struct SummaryCardPage: View {
    let pages: SummaryCardPages, index: Int, title: String
    @State private var image: UIImage?
    var body: some View {
        Color(UIColor(rgb: VoxPalette.bg.light))
            .aspectRatio(SummaryCardPages.width / pages.pages[index].height, contentMode: .fit)
            .overlay { if let image { Image(uiImage: image).resizable() } }
            .overlay(Rectangle().stroke(Vox.hairline))   // square, as the picture is
            .frame(maxWidth: 560)
            .accessibilityElement().accessibilityAddTraits(.isImage)
            .accessibilityLabel(L("card_a11y", pages.spoken(index, title: title)))
            .accessibilityIdentifier("summary-card-\(index + 1)")
            .task(id: pages.id) { let i = await pages.preview(index); if !Task.isCancelled { image = i } }
            .onDisappear { image = nil }
    }
}

/// The card as it will leave the phone, seen before the system share sheet: a summary can be confidential.
struct SummaryCardSheet: View {
    let card: SummaryCard
    let onDone: () -> Void
    @Environment(\.dynamicTypeSize) private var size
    @State private var pages: SummaryCardPages?
    @State private var sharing: Task<Void, Never>?
    @State private var failed = false
    var body: some View {
        NavigationStack {
            ScrollView {
                LazyVStack(spacing: 14) {
                    Text(L("card_check")).font(Vox.fontMeta).foregroundStyle(Vox.ink2).frame(maxWidth: .infinity, alignment: .leading)
                    if let pages { ForEach(pages.pages.indices, id: \.self) { SummaryCardPage(pages: pages, index: $0, title: card.title) } }
                }.padding(Vox.gutter)
            }
            .background(Vox.bg)
            .safeAreaInset(edge: .bottom) {
                Button { share() } label: {
                    Label(L("share_go"), systemImage: "square.and.arrow.up").font(.headline).frame(maxWidth: .infinity, minHeight: 50)
                }
                .buttonStyle(.voxProminent).buttonBorderShape(.roundedRectangle(radius: Vox.radiusButton))
                .disabled(pages == nil || sharing != nil).accessibilityIdentifier("summary-card-share")
                .padding(.horizontal, Vox.gutter).padding(.top, 10).padding(.bottom, 8).background(Vox.bg)
            }
            .navigationTitle(L("card_share")).navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(L("cancel")) { sharing?.cancel(); onDone() } } }
            .alert(L("export_share_failed"), isPresented: $failed) { Button(L("ok")) {} }
        }
        .presentationDetents([.large]).presentationDragIndicator(.visible)
        .task(id: size) { let p = await SummaryCardPages.laidOut(card, size: size); if !Task.isCancelled { pages = p } }
        .onDisappear { sharing?.cancel(); SessionFile.clearShareDir() }
    }
    /// The files exist only while the system share sheet is open.
    private func share() {
        guard let pages, sharing == nil else { return }
        let sheet = ContactPicker.topController()
        sharing = Task {
            defer { sharing = nil }
            do {
                let files = try await pages.write(to: SessionFile.shareDir)
                guard !Task.isCancelled else { SessionFile.clearShareDir(); return }
                SharePresenter.present(.other, from: sheet, files: files, subject: card.title) { ok in
                    SessionFile.clearShareDir()
                    if ok { onDone() }
                }
            } catch where Task.isCancelled || error is CancellationError {   // closing the sheet empties the folder under the write
            } catch { StatusLog.add("share card: \(error.localizedDescription)"); failed = true }
        }
    }
}
