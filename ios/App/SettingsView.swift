import SwiftUI

/// A recording or job is running: the engine settings it reads stay put until it ends (Android `enabled = !s.running`).
@MainActor private func locked(_ m: Model) -> Bool { m.runner.activeJob != nil || m.capture.recording }

private struct LockedNotice: View {
    @ObservedObject var m: Model
    var body: some View {
        if locked(m) { Section { Label(L("settings_locked_running"), systemImage: "lock").foregroundStyle(.secondary) } }
    }
}

/// Four pages, grouped as on Android: general, AI models and storage, recording and alerts, advanced and about.
struct SettingsView: View {
    @ObservedObject var m: Model
    @Binding var language: String
    @Binding var theme: String
    @Environment(\.dismiss) private var dismiss
    /// Opens a meeting at a time (the People screen's meeting rows).
    var openMeeting: (Session, Double) -> Void = { _, _ in }
    @State private var showPeople = Dev.env["VOX_PEOPLE"] != nil
    /// DEV (guide shot 03b): VOX_SETSCROLL opens the models page on the AI notes model picker.
    @State private var showModels = Dev.env["VOX_SETSCROLL"] != nil
    var body: some View {
        NavigationStack {
            Form {
                ModelDownloadSection(downloads: m.downloads)   // the first-use download in progress, with Cancel
                LockedNotice(m: m)
                Section {
                    page("settings_page_general", "gearshape", id: "general") { SettingsGeneralPage(m: m, language: $language, theme: $theme, openMeeting: openMeeting) }
                    page("settings_page_models", "cpu", id: "models") { SettingsModelsPage(m: m) }
                    page("settings_page_recording", "mic", id: "recording") { SettingsRecordingPage() }
                    page("settings_page_advanced", "slider.horizontal.3", id: "advanced") { SettingsAdvancedPage(m: m) }
                }
            }
            .voxPage()
            .navigationDestination(isPresented: $showPeople) { PeopleScreen(library: m.library, openMeeting: openMeeting) }
            .navigationDestination(isPresented: $showModels) { SettingsModelsPage(m: m) }
            .navigationTitle(L("settings"))
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(L("done")) { dismiss() } } }
        }
    }
    private func page<P: View>(_ title: String, _ icon: String, id: String, @ViewBuilder _ destination: @escaping () -> P) -> some View {
        NavigationLink { destination() } label: { Label(L(title), systemImage: icon).frame(minHeight: 44) }
            .accessibilityIdentifier("settings-page-" + id)
    }
}

private struct SettingsGeneralPage: View {
    @ObservedObject var m: Model
    @Binding var language: String
    @Binding var theme: String
    let openMeeting: (Session, Double) -> Void
    @AppStorage("textSize") private var textSize = 0
    @ObservedObject private var people = PeopleStore.shared
    var body: some View {
        Form {
            Section {
                Picker(L("language"), selection: $language) { ForEach(AppLanguage.allCases) { Text($0.autonym).tag($0.rawValue) } }
            } header: { Text(L("settings_language")) } footer: { Text(L("settings_language_hint")) }
            Section { Picker(L("theme"), selection: $theme) { ForEach(Theme.allCases) { Text($0.label).tag($0.rawValue) } }.pickerStyle(.segmented) }
                header: { Text(L("settings_appearance")) }
            Section {
                Picker(L("text_size"), selection: $textSize) { ForEach(0..<Prefs.textSizeLabels.count, id: \.self) { Text(L(Prefs.textSizeLabels[$0])).tag($0) } }
            } header: { Text(L("text_size")) } footer: { Text(L("settings_font_size_hint")) }
            // The people directory (names shared by all meetings; voice recognition will live there too).
            Section(L("people_title")) {
                NavigationLink { PeopleScreen(library: m.library, openMeeting: openMeeting) } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(L("people_settings_open", people.doc.people.count))
                        Vox.meta(L("people_settings_desc"))
                    }
                }
            }
        }
        .voxPage().navigationTitle(L("settings_page_general")).navigationBarTitleDisplayMode(.inline)
    }
}

private struct SettingsModelsPage: View {
    @ObservedObject var m: Model
    @State private var models = Storage.models()
    @State private var toDelete: Storage.Item?
    @State private var reader = Prefs.readerId
    @AppStorage("askOn") private var askEnabled = true
    @ObservedObject private var indexer = LibraryIndexer.shared
    var body: some View {
        ScrollViewReader { proxy in
            Form {
                ModelDownloadSection(downloads: m.downloads)
                LockedNotice(m: m)
                Section {
                    Picker(L("notes_model"), selection: $reader) {
                        // Every model this phone may pick (pinned, RAM class), with its generation badge and download size.
                        ForEach(Prefs.readerChoices, id: \.id) { c in
                            Text(ReaderChoiceLabel.text(c.model) + " · " + c.model.generation + " · " + SizeFormat.bytes(c.model.totalBytes)).tag(c.id)
                        }
                    }.pickerStyle(.inline).labelsHidden()
                    .onChange(of: reader) { Prefs.readerId = reader }
                    .disabled(locked(m))
                    .id("readerModel")
                } header: { Text(L("settings_reader_model")) } footer: {
                    // Prime6 v2 only, from the 6 GB class; below it no summarizer at all (no fallback).
                    Text(L(Prefs.summarizerSupported ? "reader_model_rc2_hint" : "reader_model_unsupported"))
                }
                Section {
                    if !EmbedHost.ready {
                        if let p = m.downloads.embedProgress { Text(L("search_semantic_downloading", p)).foregroundStyle(.secondary) }
                        else { Button(L("settings_search_model_get", SizeFormat.bytes(DownloadPlan.searchPackBytes(embedReady: false, embedBytes: ReaderModel.embed.totalBytes)))) { m.downloads.downloadEmbed() } }
                    } else {
                        let stale = LibraryIndexer.stale(m.library.sessions).count
                        if indexer.pending > 0 || !indexer.indexing.isEmpty { Text(L(indexer.pending + indexer.indexing.count == 1 ? "settings_index_pending_one" : "settings_index_pending", indexer.pending + indexer.indexing.count)).foregroundStyle(.secondary) }
                        else if stale == 0 { Text(L("settings_index_all_done")).foregroundStyle(.secondary) }
                        else { Button(L("settings_index_old") + " (\(stale))") { indexer.catchUp(m.library.sessions) } }
                    }
                } header: { Text(L("model_kind_embed")) } footer: { Text(L("settings_search_hint")) }
                Section {
                    Toggle(L("settings_ask"), isOn: $askEnabled)
                } header: { Text(L("ask_title")) } footer: { Text(L("settings_ask_hint")) }
                Section {
                    if !Storage.ready(Prefs.readerTarget) { Vox.fine(L("storage_model_pending", SizeFormat.bytes(Prefs.readerTarget.totalBytes))) }
                    if models.isEmpty { Text(L("storage_none")).foregroundStyle(.secondary) }
                    ForEach(models) { i in
                        HStack { VStack(alignment: .leading) { Text(i.label); Vox.micro(L(i.kind))
                            if i.cacheBytes > 0 { Vox.micro(L("storage_compile_cache", SizeFormat.bytes(i.cacheBytes))) } }; Spacer(); Text(SizeFormat.bytes(i.bytes)).foregroundStyle(.secondary) }
                            .swipeActions { if !locked(m) { Button(L("storage_delete"), role: .destructive) { toDelete = i }.tint(.red) } }   // not under a run: its models are mmaped
                    }
                } header: { Text(L("settings_storage")) } footer: { if !models.isEmpty { Text(L("storage_total", SizeFormat.bytes(models.reduce(0) { $0 + $1.bytes }))) } }
            }
            .voxPage()
            .onAppear { models = Storage.models(); if Dev.env["VOX_SETSCROLL"] != nil { DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { proxy.scrollTo("readerModel", anchor: .center) } } }
        }
        .confirmationDialog(L("storage_delete_title"), isPresented: Binding(get: { toDelete != nil }, set: { if !$0 { toDelete = nil } }), titleVisibility: .visible) {
            Button(L("storage_delete"), role: .destructive) { if let i = toDelete { Storage.delete(i); models = Storage.models() } }
        } message: { if let i = toDelete { Text(L("storage_delete_body", i.label, SizeFormat.bytes(i.bytes))) } }
        .navigationTitle(L("settings_page_models")).navigationBarTitleDisplayMode(.inline)
    }
}

private struct SettingsRecordingPage: View {
    @State private var delay = Prefs.speakerDelay
    @AppStorage(BackgroundCheck.enabledKey) private var bgCheck = false
    var body: some View {
        Form {
            Section {
                Stepper(value: $delay, in: 5...30, step: 5) { HStack { Text(L("settings_speaker_delay")); Spacer(); Text(L("settings_seconds", delay)).foregroundStyle(.secondary) } }
                    .onChange(of: delay) { Prefs.speakerDelay = delay }
            } header: { Text(L("settings_recording")) } footer: { Text(L("settings_speaker_delay_hint")) }
            KeywordAlertsSection()   // name and keyword alerts while recording (#53): editable while recording
            // M4: podcast subscriptions checked in the background (asks for notifications here, in front).
            Section {
                Toggle(L("settings_sub_bg_check"), isOn: $bgCheck).accessibilityIdentifier("settings-sub-bg-check")
                    .onChange(of: bgCheck) { if bgCheck { Notifier.requestPermission() }; BackgroundWork.scheduleRefresh() }
            } header: { Text(L("sub_source")) } footer: { Text(L("settings_sub_bg_check_hint")) }
        }
        .voxPage().navigationTitle(L("settings_page_recording")).navigationBarTitleDisplayMode(.inline)
    }
}

private struct SettingsAdvancedPage: View {
    @ObservedObject var m: Model
    @AppStorage("hwMonitor") private var hwMonitor = true
    var body: some View {
        Form {
            Section { NavigationLink(L("settings_advanced_inference")) { SettingsInferencePage(m: m) }.accessibilityIdentifier("settings-page-inference") }
            Section { Toggle(L("settings_hw_monitor"), isOn: $hwMonitor) } footer: { Text(L("settings_hw_monitor_hint")) }
            Section(L("settings_about")) {
                HStack { Text("Prime Minutes"); Spacer(); Text(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "").foregroundStyle(.secondary) }
                Text(L("about_license"))
                NavigationLink { LicensesView() } label: { VStack(alignment: .leading) { Text(L("about_licenses")); Vox.micro(L("about_licenses_desc")) } }
            }
        }
        .voxPage().navigationTitle(L("settings_page_advanced")).navigationBarTitleDisplayMode(.inline)
    }
}

/// The knobs that are rarely worth touching: recognizer latency, CPU threads, the benchmark.
private struct SettingsInferencePage: View {
    @ObservedObject var m: Model
    @State private var threads = Prefs.threads
    @State private var benchTick = 0
    @State private var asrIndex = Double(AsrRegistry.latencies.firstIndex(of: Prefs.asrLatency) ?? 3)
    private var inferenceFooter: String {
        let capped: String = Prefs.capped ? "\n" + L("settings_inference_capped") : ""
        let failed: String = m.benchFailed ? "\n" + L("settings_inference_failed") : ""
        return L("threads_note", Prefs.effectiveThreads, Prefs.cores) + capped + failed + "\n" + L("settings_inference_hint")
    }
    var body: some View {
        Form {
            LockedNotice(m: m)
            // Recognizer latency (Android AsrLatencySlider): 4 stops, a new choice is fetched in the background.
            Section {
                VStack(alignment: .leading) {
                    let ms = AsrRegistry.latencies[Int(asrIndex)]
                    HStack { Text(L("settings_asr_latency")); Spacer()
                        Text(L("settings_asr_latency_value", String(format: "%g", Double(ms) / 1000), L(["settings_asr_latency_fastest", "settings_asr_latency_fast", "settings_asr_latency_balanced", "settings_asr_latency_accurate"][Int(asrIndex)])))
                            .foregroundStyle(.secondary) }
                    Slider(value: $asrIndex, in: 0...Double(AsrRegistry.latencies.count - 1), step: 1) { editing in
                        guard !editing else { return }
                        Prefs.asrLatency = AsrRegistry.latencies[Int(asrIndex)]; m.downloads.maybePrefetchSpeech()
                    }.accessibilityIdentifier("settings-asr-latency").disabled(locked(m))
                    // A disabled Slider keeps most of its tint; grey it so the lock is obvious.
                    .opacity(locked(m) ? 0.4 : 1)
                    // VoiceOver read the raw stop index ("0", "1"...); name the slider and speak the chosen stop.
                    .accessibilityLabel(L("settings_asr_latency"))
                    .accessibilityValue(L(["settings_asr_latency_fastest", "settings_asr_latency_fast", "settings_asr_latency_balanced", "settings_asr_latency_accurate"][Int(asrIndex)]))
                }
            } footer: { Text(L("settings_asr_latency_hint")) }
            Section {
                Group {
                Toggle(L("threads_auto"), isOn: Binding(get: { threads == 0 }, set: { threads = $0 ? 0 : Prefs.effectiveThreads; Prefs.threads = threads }))
                if threads > 0 {
                    Stepper(L("threads_n", threads), value: Binding(get: { threads }, set: { threads = $0; Prefs.threads = $0 }), in: 2...max(2, Prefs.cores))
                }
                }.disabled(locked(m))
                Button(L(m.benching ? "settings_inference_running" : "settings_inference_run")) {
                    let previous = threads
                    m.benching = true; m.benchFailed = false; threads = 0; Prefs.threads = 0
                    Task { @MainActor [m] in
                        // No pick (benchmark failed): keep the user's previous choice and say so instead of silently going Auto.
                        if await Prefs.runBench() == nil { Prefs.threads = previous; m.benchFailed = true }
                        m.benching = false
                    }
                }.disabled(m.benching || locked(m))
            } header: { Text(L("settings_inference")) } footer: { Text(inferenceFooter).id(benchTick) }
        }
        .onChange(of: m.benching) { threads = Prefs.threads; benchTick += 1 }
        .voxPage().navigationTitle(L("settings_advanced_inference")).navigationBarTitleDisplayMode(.inline)
    }
}

/// A reader model's name in the Settings picker.
enum ReaderChoiceLabel {
    static func text(_ m: ReaderModel) -> String {
        switch m.id {
        case ReaderModel.rc2Id: return L("reader_model_rc2")
        case ReaderModel.prime6Id: return L("reader_model_prime6")
        case ReaderModel.prime6SmallId: return L("reader_model_prime6_small")
        default: return m.id
        }
    }
}
