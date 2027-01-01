import Foundation

/// The one way the app writes a download or storage size (Android `SizeFormat`): decimal units, a dot
/// and the same precision whatever the locale ("2.2 GB", "270 MB", "4 KB"). Sizes come from the model
/// registry (`ReaderModel.totalBytes`), never from figures written into the strings.
enum SizeFormat {
    static func bytes(_ n: Int64) -> String {
        let kb: Int64 = 1_000, mb: Int64 = 1_000_000, gb: Int64 = 1_000_000_000
        if n >= gb { return String(format: "%.1f GB", locale: Locale(identifier: "en_US_POSIX"), Double(n) / Double(gb)) }
        if n >= mb { return "\((n + mb / 2) / mb) MB" }
        if n > 0 { return "\(max(1, (n + kb / 2) / kb)) KB" }
        return "0 MB"
    }
}

/// Whether the first-use model downloads (speech engine, AI notes model) may start now (Android
/// `DownloadPlan`). The user sees the total size before any byte is fetched and chooses: now (any
/// network), only on Wi-Fi (an unmetered network), or later (asked again at the next recording or import).
enum DownloadPlan {
    enum Consent: String { case unset, anyNetwork, wifiOnly }
    enum Action { case proceed, ask }
    struct Pending: Equatable {
        let speechBytes: Int64, readerBytes: Int64
        /// The missing notes model replaces one that is installed and keeps working meanwhile (a model migration).
        var readerUpgrade = false
        var total: Int64 { speechBytes + readerBytes }
        var any: Bool { total > 0 }
        /// What a recording or an import has to wait for.
        /// The chosen recognizer is missing but another one is installed and transcribes meanwhile (Android speechUpgrade).
        var speechUpgrade = false
        var blocking: Int64 { (speechUpgrade ? 0 : speechBytes) + (readerUpgrade ? 0 : readerBytes) }
    }
    /// Progress of one model download over the files it has to fetch: `here[i]` files (already at their size, or
    /// lent by an installed model) count in neither number, wherever they sit in the list, so reused bytes can
    /// never hold the bar at 0 % or make it jump. `got` is what file `file` has so far (its `.part` included).
    static func progress(sizes: [Int64], here: [Bool], file: Int, got: Int64) -> (done: Int64, total: Int64) {
        var done: Int64 = 0, total: Int64 = 0
        for (i, size) in sizes.enumerated() where !here[i] {
            total += size
            if i < file { done += size } else if i == file { done += min(got, size) }
        }
        return (done, total)
    }
    /// Where one model stands in the `planned` bytes counted when the prefetch began. A run that resumed after a
    /// pause reports only what was still missing then (`done` of `remaining`): the rest is already there.
    static func withinRun(_ done: Int64, of remaining: Int64, planned: Int64) -> Int64 {
        guard remaining > 0, planned > 0 else { return 0 }
        // More than planned: a lent file failed its check and is fetched after all.
        if remaining > planned { return Int64(Double(min(done, remaining)) / Double(remaining) * Double(planned)) }
        return min(planned, planned - remaining + done)
    }
    /// One model's progress across the pauses of a prefetch. When a lent file failed its check, the runs have more to
    /// fetch than planned; `need` keeps that size, so a run resumed after the pause goes on from where the bar stood.
    struct RunProgress: Equatable {
        let planned: Int64
        private var need: Int64 = 0
        init(planned: Int64) { self.planned = planned }
        mutating func at(_ done: Int64, of remaining: Int64) -> Int64 {
            need = max(need, remaining, planned)
            return withinRun(withinRun(done, of: remaining, planned: need), of: need, planned: planned)
        }
    }
    static func pending(speechReady: Bool, speechBytes: Int64, readerReady: Bool, readerBytes: Int64, replacedReady: Bool = false,
                        speechStandIn: Bool = false) -> Pending {
        Pending(speechBytes: speechReady ? 0 : speechBytes, readerBytes: readerReady ? 0 : readerBytes, readerUpgrade: !readerReady && replacedReady,
                speechUpgrade: !speechReady && speechStandIn)
    }
    /// Optional Search / Ask pack bytes: only `EmbedHost` (0 extra LLM bytes, since Ask runs on `ReaderModel.rc2`).
    static func searchPackBytes(embedReady: Bool, embedBytes: Int64) -> Int64 {
        embedReady ? 0 : embedBytes
    }
    /// First-launch optional Search / Ask toggle localization key: on transcription-only phones (< 6 GB) where
    /// Ask is unavailable, offer offline Search only.
    static func searchPackLabelKey(summarizerSupported: Bool) -> String {
        summarizerSupported ? "dl_consent_search_pack" : "dl_consent_search_only"
    }
    /// Before a recording or an import: ask only for what it cannot run without.
    static func decide(_ c: Consent, unmetered: Bool?, _ p: Pending) -> Action {
        if p.blocking <= 0 || allows(c, unmetered: unmetered) { return .proceed }
        return .ask
    }
    /// A background prefetch may run: consent given for the current network. A model upgrade alone (the old
    /// model still works) waits for Wi-Fi whatever the consent.
    static func mayPrefetch(_ c: Consent, unmetered: Bool?, _ p: Pending) -> Bool {
        p.any && allows(c, unmetered: unmetered) && (unmetered == true || p.blocking > 0)
    }
    /// The network the user agreed to. `unmetered` nil: not known yet, so "Wi-Fi only" waits.
    static func allows(_ c: Consent, unmetered: Bool?) -> Bool { c == .anyNetwork || (c == .wifiOnly && unmetered == true) }

    /// The network as the system last described it: nothing until its first answer, a moment after launch.
    struct Network {
        /// On Wi-Fi (or wired): neither expensive (cellular, hotspot) nor in Low Data Mode. nil before the first answer.
        private(set) var unmetered: Bool?
        private var held: [() -> Void] = []
        /// What needs the answer (the size prompt shows the network): kept until `update` hands it back.
        mutating func hold(_ action: @escaping () -> Void) { held.append(action) }
        mutating func update(_ un: Bool) -> [() -> Void] { unmetered = un; defer { held = [] }; return held }
    }

    /// The size prompt's memory for one app run. "Later" (or dismissing the prompt any other way) holds every
    /// prompt nobody asked for (first launch, a network change, a re-render racing the dismissal) until the app
    /// restarts or the user acts: a recording or an import still asks, and any answer lifts the hold.
    struct PromptGate: Equatable {
        private(set) var later = false
        private(set) var showing = false
        /// A prompt no user action asked for: only with nothing answered yet and no "Later" this run.
        mutating func mayAutoPrompt(_ c: Consent, _ p: Pending) -> Bool {
            guard p.any, c == .unset, !later, !showing else { return false }
            showing = true; return true
        }
        /// A recording or an import that needs the models: always asks (it is the user's own action).
        mutating func explicitPrompt() { showing = true }
        /// "Later", a swipe-down, an alert torn down by a re-render: no prompt of its own accord this run.
        mutating func dismissed() { showing = false; later = true }
        /// Download now / Wi-Fi only.
        mutating func answered() { showing = false; later = false }
    }
}

/// Which notes model runs for the user's choice (Android `LlmRegistry.current / runnable / reclaimable`), over
/// model ids and their `replacedBy` links: a replaced model (E4B mobile-v1) is not offered any more, keeps
/// reading on a phone that has it until its successor is installed, then its files go.
enum ReaderChoice {
    /// The model a choice stands for today: `id`, or what replaced it (followed to the end).
    static func current(_ id: String, replacedBy: [String: String]) -> String {
        var c = id, n = 0
        while let r = replacedBy[c], n < 8 { c = r; n += 1 }
        return c
    }
    /// The current model when installed; else an installed model it replaced; else the current one (to download).
    static func runnable(_ id: String, replacedBy: [String: String], ready: (String) -> Bool) -> String {
        let want = current(id, replacedBy: replacedBy)
        if ready(want) { return want }
        return replacedBy.keys.sorted().first { $0 != want && current($0, replacedBy: replacedBy) == want && ready($0) } ?? want
    }
    /// Replaced models whose successor passes `installed`: their files can go.
    static func reclaimable(replacedBy: [String: String], installed: (String) -> Bool) -> [String] {
        replacedBy.keys.sorted().filter { let c = current($0, replacedBy: replacedBy); return c != $0 && installed(c) }
    }
    /// Retired Gemma-4 model folder ids (`models/E2B`, `models/E4B`, `models/E4B-v2`): no longer downloadable or
    /// runnable, and nothing borrows files from them. Deleted unconditionally at startup (including nested
    /// `weights.xnnpack_cache` and any stray top-level `<id>*.xnnpack_cache` files) so 4 GB phones (where Prime6 v2 is
    /// never offered) and tight-storage 6 GB phones free 2.2–5.5 GB immediately before downloading Prime6 v2.
    static let retiredGemmaIds = ["E2B", "E4B", "E4B-v2"]
    /// Deletes retired Gemma folders (`models/E2B`, `models/E4B`, `models/E4B-v2`, including their nested
    /// `weights.xnnpack_cache` and any stray top-level `<id>*.xnnpack_cache` files) unconditionally.
    /// Returns the names removed.
    @discardableResult
    static func reclaimRetired(in root: URL, retired: [String] = retiredGemmaIds, log: (String) -> Void = { _ in }) -> [String] {
        let fm = FileManager.default
        var removed: [String] = []
        for id in retired {
            let dir = root.appendingPathComponent(id)
            if fm.fileExists(atPath: dir.path) {
                log("deleting retired \(id)")
                if (try? fm.removeItem(at: dir)) != nil { removed.append(id) }
            }
            if let items = try? fm.contentsOfDirectory(atPath: root.path) {
                for name in items where name.hasPrefix(id) && name.contains(".xnnpack_cache") {
                    let p = root.appendingPathComponent(name)
                    log("deleting retired cache \(name)")
                    if (try? fm.removeItem(at: p)) != nil { removed.append(name) }
                }
            }
        }
        return removed
    }
}

/// Whether a finished transcript holds any speech (Android `SpeechCheck`): a silent or near-silent
/// recording comes back with no lines, or only fillers and noise tags ("嗯", "[noise]"). Such a meeting
/// is not "Done": it gets its own status and no AI notes.
enum SpeechCheck {
    /// A saved meeting that was processed and holds no speech. No lines and no summary: not transcribed yet (#143).
    static func noSpeech(_ texts: [String], summary: String) -> Bool { !(texts.isEmpty && summary.isEmpty) && !hasSpeech(texts) }
    static func hasSpeech(_ texts: [String]) -> Bool {
        texts.contains { ReaderProtocol.cleanText($0).contains { $0.isLetter || $0.isNumber } }
    }
}
