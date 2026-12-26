import SwiftUI
import UniformTypeIdentifiers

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
                    .contextMenu { CardActionItems(onCopy: onCopy, onEdit: onEdit, onShareCard: made(p.text).map { c in { card = c } }) }
                    .padding(.top, p.spaced ? blankLine : 0)
            }
        }
        .sheet(item: $card) { SummaryCardSheet(card: $0) { card = nil } }
    }
    private func made(_ p: String) -> SummaryCard? { SummaryCard(title: Export.refs(session.title, session), paragraph: Export.refs(p, session)) }
}

/// The card itself. Always light, whatever the app's appearance: fixed colours, since it leaves the phone.
struct SummaryCardView: View {
    static let width: CGFloat = 360
    let card: SummaryCard
    private static func ink(_ p: VoxPalette.Pair) -> Color { Color(UIColor(rgb: p.light)) }
    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            if !card.title.isEmpty { Text(verbatim: card.title).font(.title3.weight(.bold)).foregroundStyle(Self.ink(VoxPalette.ink)) }
            Text(Markdown.render(card.text)).font(.body).lineSpacing(6).foregroundStyle(Self.ink(VoxPalette.ink))
            if !card.times.isEmpty { Text(verbatim: card.timesLine).font(.footnote.monospacedDigit()).foregroundStyle(Self.ink(VoxPalette.ink2)) }
            Rectangle().fill(Self.ink(VoxPalette.hairline)).frame(height: 1)
            Text(L("app_name")).font(.caption.weight(.semibold)).foregroundStyle(Self.ink(VoxPalette.ink3))
        }
        .multilineTextAlignment(.leading)
        .fixedSize(horizontal: false, vertical: true)   // as tall as its text: nothing is cut
        .padding(24).frame(width: Self.width, alignment: .leading)
        .background(Self.ink(VoxPalette.bg))
    }

    /// What VoiceOver reads for the picture: all that is on it.
    static func spoken(_ c: SummaryCard) -> String {
        [c.title, String(Markdown.render(c.text).characters), c.timesLine, L("app_name")].filter { !$0.isEmpty }.joined(separator: "\n")
    }

    /// Drawn into a bitmap of our own: `uiImage` goes through a texture, whose size limit would lose a very long card.
    @MainActor static func image(_ c: SummaryCard, size: DynamicTypeSize) -> UIImage? {
        let r = ImageRenderer(content: SummaryCardView(card: c)
            .environment(\.colorScheme, .light).environment(\.locale, AppLanguage.current.locale)
            .dynamicTypeSize(min(max(size, .large), .accessibility2)))
        r.proposedSize = ProposedViewSize(width: width, height: nil)
        var out: UIImage?
        r.render { s, draw in
            let k = SummaryCard.scale(height: s.height)
            guard let ctx = CGContext(data: nil, width: Int((s.width * k).rounded(.up)), height: Int((s.height * k).rounded(.up)), bitsPerComponent: 8, bytesPerRow: 0,
                                      space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return }
            ctx.setFillColor(UIColor(rgb: VoxPalette.bg.light).cgColor)
            ctx.fill(CGRect(x: 0, y: 0, width: ctx.width, height: ctx.height))   // the rounded-up last row too
            ctx.scaleBy(x: k, y: k)
            draw(ctx)
            out = ctx.makeImage().map { UIImage(cgImage: $0, scale: k, orientation: .up) }
        }
        return out
    }
}

/// The card as it will leave the phone, seen before the system share sheet: a summary can be confidential.
struct SummaryCardSheet: View {
    let card: SummaryCard
    let onDone: () -> Void
    @Environment(\.dynamicTypeSize) private var size
    @State private var image: UIImage?
    @State private var failed = false
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 14) {
                    Text(L("card_check")).font(Vox.fontMeta).foregroundStyle(Vox.ink2).frame(maxWidth: .infinity, alignment: .leading)
                    if let image {
                        Image(uiImage: image).resizable().scaledToFit().frame(maxWidth: 560)
                            .clipShape(RoundedRectangle(cornerRadius: Vox.radiusMD))
                            .overlay(RoundedRectangle(cornerRadius: Vox.radiusMD).stroke(Vox.hairline))
                            .accessibilityLabel(L("card_a11y", SummaryCardView.spoken(card)))
                            .accessibilityIdentifier("summary-card")
                    }
                }.padding(Vox.gutter)
            }
            .background(Vox.bg)
            .safeAreaInset(edge: .bottom) {
                Button { share() } label: {
                    Label(L("share_go"), systemImage: "square.and.arrow.up").font(.headline).frame(maxWidth: .infinity, minHeight: 50)
                }
                .buttonStyle(.voxProminent).buttonBorderShape(.roundedRectangle(radius: Vox.radiusButton))
                .disabled(image == nil).accessibilityIdentifier("summary-card-share")
                .padding(.horizontal, Vox.gutter).padding(.top, 10).padding(.bottom, 8).background(Vox.bg)
            }
            .navigationTitle(L("card_share")).navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(L("cancel")) { onDone() } } }
            .alert(L("export_share_failed"), isPresented: $failed) { Button(L("ok")) {} }
        }
        .presentationDetents([.large]).presentationDragIndicator(.visible)
        .onAppear { SessionFile.clearShareDir(); draw() }
        .onChange(of: size) { draw() }
        .onDisappear { SessionFile.clearShareDir() }
    }
    private func draw() { image = SummaryCardView.image(card, size: size); if image == nil { failed = true } }
    /// The file exists only while the system share sheet is open. Its name says nothing of the meeting.
    private func share() {
        SessionFile.clearShareDir()
        let url = SessionFile.shareDir.appendingPathComponent("Prime Minutes.png")
        do {
            guard let png = image?.pngData() else { failed = true; return }
            try FileManager.default.createDirectory(at: SessionFile.shareDir, withIntermediateDirectories: true)
            try png.write(to: url, options: [.atomic, .completeFileProtection])
        } catch { StatusLog.add("share card: \(error.localizedDescription)"); failed = true; return }
        SharePresenter.present(.other, files: [url], subject: card.title) { ok in
            SessionFile.clearShareDir()
            if ok { onDone() }
        }
    }
}
