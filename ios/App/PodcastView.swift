import SwiftUI

struct PodcastView: View {
    /// The episode picked, with its channel (the series it was listed under) and the feed id it belongs to.
    let pick: (Episode, Imports.Channel, String) -> Void
    var openShow: (String) -> Void = { _ in }
    @ObservedObject private var subs = SubscriptionStore.shared
    @State private var pasting = false
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var series: [PodcastSeries] = []
    @State private var episodes: [Episode] = []
    @State private var current: PodcastSeries?
    @State private var busy = false
    @State private var busyLabel = "dl_searching"
    @State private var error: String?
    @State private var subscribedId: String?
    @State private var subscribedNotice: String?
    @State private var searched = ""   // the query whose results are shown, for the no-result state
    var body: some View {
        NavigationStack {
            List {
                if let error { Text(error).voxFore(Vox.danger) }
                if current == nil {
                    ForEach(series) { s in
                        Button { open(s) } label: {
                            VStack(alignment: .leading) { Text(ScreenScript.gen(s.title)).font(.headline); Text(ScreenScript.gen(s.artist)).font(.caption).foregroundStyle(.secondary) }
                        }
                    }
                } else if let cur = current {
                    // Subscribe (the feed is read once, then saved offline; "Transcribe" below is unchanged).
                    let sid = subscribedId ?? SubscriptionLogic.idOf(cur.feedUrl)
                    if let subscribedNotice, subs.byId(sid) != nil {
                        HStack(alignment: .top, spacing: 8) {
                            Image(systemName: "checkmark.circle.fill").foregroundStyle(Vox.accent).accessibilityHidden(true)
                            Text(subscribedNotice).font(.footnote).foregroundStyle(Vox.ink)
                        }
                        .padding(.vertical, 4)
                        .listRowBackground(Vox.accentTint)
                        .accessibilityIdentifier("sub-subscribed-banner")
                    }
                    if subs.byId(sid) != nil {
                        Button { openShow(sid) } label: {
                            HStack(spacing: 8) {
                                Image(systemName: "checkmark.circle.fill").foregroundStyle(Vox.accent).accessibilityHidden(true)
                                Text(L("sub_subscribed_view")).font(.body.weight(.semibold)).foregroundStyle(Vox.accent)
                                Spacer()
                                Image(systemName: "chevron.right").font(.footnote.weight(.semibold)).foregroundStyle(Vox.ink3).accessibilityHidden(true)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityIdentifier("sub-subscribed")
                    } else {
                        VStack(alignment: .leading, spacing: 4) {
                            Button { subscribe(cur) } label: { Label(L("sub_subscribe"), systemImage: "plus.circle") }
                                .disabled(busy)
                                .accessibilityIdentifier("sub-subscribe")
                            Text(L("sub_subscribe_note")).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    ForEach(episodes) { e in
                        Button { pick(e, .init(title: cur.title, artist: cur.artist, artworkUrl: cur.artworkUrl, feedUrl: cur.feedUrl), SubscriptionLogic.idOf(cur.feedUrl)); dismiss() } label: {
                            VStack(alignment: .leading) {
                                Text(ScreenScript.gen(e.title))
                                Text(L("podcast_transcribe")).font(.caption2.weight(.semibold)).foregroundStyle(.blue)
                                Text([e.duration, FeedParser.parseDate(e.published) > 0 ? Date(timeIntervalSince1970: TimeInterval(FeedParser.parseDate(e.published))).formatted(.dateTime.month().day().locale(AppLanguage.current.locale)) : String(e.published.prefix(16))].filter { !$0.isEmpty }.joined(separator: " · ")).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
                if busy { HStack(spacing: 8) { ProgressView(); Text(L(busyLabel)).font(.footnote).foregroundStyle(.secondary) } }
            }
            .overlay {
                if !busy && error == nil {
                    if current == nil && series.isEmpty {
                        if searched.isEmpty {
                            ContentUnavailableView(L("podcast"), systemImage: "antenna.radiowaves.left.and.right", description: Text(L("podcast_empty_hint")))
                        } else { ContentUnavailableView(L("podcast_no_results"), systemImage: "magnifyingglass", description: Text(L("podcast_no_results_hint", searched))) }
                    } else if current != nil && episodes.isEmpty {
                        ContentUnavailableView(L("podcast_no_episodes"), systemImage: "list.bullet")
                    }
                }
            }
            .navigationTitle(current.map { ScreenScript.gen($0.title) } ?? L("podcast"))
            .searchable(text: $query, prompt: L("podcast_search"))
            .onSubmit(of: .search) { search() }
            .toolbar {
                if current != nil { ToolbarItem(placement: .navigation) { Button(L("back")) { current = nil; episodes = []; subscribedId = nil; subscribedNotice = nil } } }
                ToolbarItem { Button(L("done")) { dismiss() } }
                if current == nil { ToolbarItem(placement: .bottomBar) { Button(L("sub_paste"), systemImage: "link") { pasting = true }.labelStyle(.titleAndIcon).accessibilityIdentifier("sub-paste") } }
            }
            .sheet(isPresented: $pasting) { PasteFeedView { id in pasting = false; openShow(id) } }
        }
    }
    private func subscribe(_ s: PodcastSeries) {
        busy = true; busyLabel = "sub_checking"; error = nil; subscribedId = nil; subscribedNotice = nil
        Task {
            let result = await subs.subscribe(feedUrl: s.feedUrl, title: s.title, artist: s.artist)
            guard current?.feedUrl == s.feedUrl else { return }
            busy = false
            switch result {
            case .success(let sub):
                Haptics.success()
                subscribedId = sub.id
                subscribedNotice = L("sub_subscribed_banner", ScreenScript.gen(sub.title.isEmpty ? s.title : sub.title))
            case .failure(let f):
                error = L(f.error.key)
            }
        }
    }
    private func search() {
        busy = true; busyLabel = "dl_searching"; error = nil; subscribedId = nil; subscribedNotice = nil; current = nil
        Task { defer { busy = false }; do { series = try await Podcast.search(query); searched = query } catch { self.error = L("status_error", error.localizedDescription) } }
    }
    private func open(_ s: PodcastSeries) {
        busy = true; busyLabel = "dl_loading_episodes"; error = nil; subscribedId = nil; subscribedNotice = nil; current = s
        Task { defer { busy = false }; do { episodes = try await Podcast.episodes(s.feedUrl) } catch { self.error = L("status_error", error.localizedDescription) } }
    }
}
