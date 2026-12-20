import SwiftUI

/// UI language (Android `AppLanguage`): "system" follows the device; the others force it.
/// The Han script of everything generated follows the UI language, as on Android.
enum AppLanguage: String, CaseIterable, Identifiable {
    case system, en, zhHant = "zh-Hant", zhHans = "zh-Hans"
    var id: String { rawValue }
    var autonym: String { switch self { case .system: return L("lang_system"); case .en: return "English"; case .zhHant: return "繁體中文"; case .zhHans: return "简体中文" } }

    static var current: AppLanguage {
        get {
            if let l = Dev.env["VOX_UILANG"], let a = AppLanguage(rawValue: l) { return a }   // DEV: README shots per language
            return AppLanguage(rawValue: UserDefaults.standard.string(forKey: "language") ?? "") ?? .system
        }
        set { UserDefaults.standard.set(newValue.rawValue, forKey: "language") }
    }
    /// The concrete interface language (never .system).
    var resolved: AppLanguage {
        guard self == .system else { return self }
        let l = Locale.preferredLanguages.first ?? "en"
        if l.hasPrefix("zh") { return (l.contains("Hans") || l.hasSuffix("-CN") || l.hasSuffix("-SG")) ? .zhHans : .zhHant }
        return .en
    }
    /// Locale for dates shown in the interface language (Android: dates follow the UI language).
    var locale: Locale { switch resolved { case .en: return Locale(identifier: "en_US"); case .zhHans: return Locale(identifier: "zh_Hans_CN"); default: return Locale(identifier: "zh_Hant_TW") } }
    /// Script of generated Chinese text: Simplified for a Simplified UI, Traditional otherwise.
    var script: ChineseScript { resolved == .zhHans ? .simplified : .traditional }
    var bundle: Bundle {
        let dir = resolved == .en ? "en" : resolved.rawValue
        return Bundle.main.path(forResource: dir, ofType: "lproj").flatMap(Bundle.init(path:)) ?? .main
    }
}

/// Localised string (String, for statuses too), in the language chosen in Settings.
func L(_ key: String, _ args: CVarArg...) -> String {
    let f = AppLanguage.current.bundle.localizedString(forKey: key, value: key, table: nil)
    return args.isEmpty ? f : String(format: f, arguments: args)
}

/// Persisted tuning (Android ConfigStore subset). Threads: 0 = Auto, else the slider value (2…cores).
enum Prefs {
    /// Experimental, off by default (Android showActionItems).
    static var showActions: Bool { UserDefaults.standard.bool(forKey: "showActions") }
    /// Ask: on by default (a new key — the old "askEnabled" was the off-by-default experiment). The Ask
    /// button shows once its models are downloaded (AskEngine.available).
    static var askEnabled: Bool { UserDefaults.standard.object(forKey: "askOn") as? Bool ?? true }
    static var cores: Int { ProcessInfo.processInfo.activeProcessorCount }
    static var threads: Int {
        get { UserDefaults.standard.integer(forKey: "threads") }
        set { UserDefaults.standard.set(newValue, forKey: "threads") }
    }
    /// Auto: the benchmark's pick for this phone + app version (Android HwInfo), else the topology heuristic.
    static var effectiveThreads: Int {
        if threads > 0 { return min(max(2, threads), cores) }
        let base = benchThreads ?? min(4, max(2, cores - 2))
        return capped ? min(base, 2) : base
    }
    /// A reading failed with more threads: Auto stays at 2 on this phone until the next benchmark (Android reportReadFailure).
    static var capped: Bool { UserDefaults.standard.string(forKey: "benchKey") == benchKey && UserDefaults.standard.bool(forKey: "capped") }
    static func reportReadFailure() {
        guard threads == 0, effectiveThreads > 2 else { return }
        UserDefaults.standard.set(benchKey, forKey: "benchKey"); UserDefaults.standard.set(true, forKey: "capped")
    }
    private static var benchKey: String { "\(cores)|" + (Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "") }
    static var benchThreads: Int? {
        let d = UserDefaults.standard
        guard d.string(forKey: "benchKey") == benchKey else { return nil }
        let n = d.integer(forKey: "benchThreads"); return n > 0 ? min(max(2, n), cores) : nil
    }
    /// Runs ThreadBench on every count 2…cores and stores the pick (Settings → Recommended).
    static func runBench() async -> Int? {
        let scores = await Task.detached(priority: .userInitiated) { ThreadBench.run(Array(2...max(2, cores))) }.value
        guard let n = ThreadBench.pick(scores) else { return nil }
        UserDefaults.standard.set(benchKey, forKey: "benchKey"); UserDefaults.standard.set(n, forKey: "benchThreads"); UserDefaults.standard.set(false, forKey: "capped")
        return n
    }
    /// Live speaker delay (Android speakerDelaySec): how long a line waits before the live view freezes it with its speaker.
    static var speakerDelay: Int {
        get { let v = UserDefaults.standard.integer(forKey: "speakerDelay"); return v == 0 ? 15 : min(30, max(5, v)) }
        set { UserDefaults.standard.set(newValue, forKey: "speakerDelay") }
    }
    /// Speech recognizer chunk (Android TranscriptionConfig.asrLatencyMs): 160 / 480 / 960 / 1920 ms, default 1920.
    static var asrLatency: Int {
        get { AsrRegistry.byLatency(UserDefaults.standard.object(forKey: "asrLatencyMs") as? Int ?? AsrRegistry.defaultMs).latencyMs }
        set { UserDefaults.standard.set(newValue, forKey: "asrLatencyMs") }
    }
    /// The chosen recognizer (what is downloaded).
    static var asrTarget: ReaderModel { .asr(AsrRegistry.byLatency(asrLatency)) }
    /// The variant that transcribes now: the chosen one once installed, else the closest installed one; nil = only the
    /// pre-variant model (or nothing) is there.
    static var asrRunnable: AsrVariant? { AsrRegistry.runnable(asrLatency) { Storage.ready(.asr($0)) } }
    static var legacyAsrReady: Bool {
        ReaderModel.legacyXasrSizes.allSatisfy { (try? FileManager.default.attributesOfItem(atPath: Storage.modelsRoot.appendingPathComponent("nemo/\($0.key)").path)[.size] as? Int64) == $0.value }
    }
    /// Text size: 0 follows the system, else a fixed Dynamic Type step.
    static let textSizeLabels = ["text_size_system", "text_size_small", "text_size_normal", "text_size_large", "text_size_xlarge"]
    /// Steps added to the system Dynamic Type size (Android multiplies its scale by the system's
    /// the same way): a fixed size threw away a larger system setting. nil = follow the system.
    static func typeSizeSteps(_ i: Int) -> Int? { [nil, -2, 0, 2, 4][min(max(i, 0), 4)] }
    /// E4B is offered from the 6 GB class of phone up (the registry's `minPhysicalBytes`).
    static var e4bAllowed: Bool { ReaderGate.offered(physical: ProcessInfo.processInfo.physicalMemory, minPhysical: ReaderModel.e4bV2.minPhysicalBytes) }
    /// The Settings choices this phone has (ReaderModel.offered: pinned, RAM class).
    static var readerChoices: [(id: String, model: ReaderModel)] { ReaderModel.offered(physical: ProcessInfo.processInfo.physicalMemory) }
    static var readerId: String {
        get {
            let v = Dev.env["VOX_READER_ID"] ?? UserDefaults.standard.string(forKey: "reader") ?? ReaderModel.rc2Id
            return ReaderChoiceGate.resolve(v, offered: readerChoices.map(\.id))
        }
        set { UserDefaults.standard.set(newValue, forKey: "reader") }
    }
    /// The model the choice stands for today (E4B = mobile-v2, Android `LlmRegistry.current`): what is downloaded.
    /// Ask runs on the Gemma meeting agent by default until Prime8; Prime6 Ask is behind `askOnV6`.
    static var askOnV6: Bool {
        get { UserDefaults.standard.bool(forKey: "askOnV6") }
        set { UserDefaults.standard.set(newValue, forKey: "askOnV6") }
    }
    static var askModel: ReaderModel {
        ReaderModel.askSpec(reader: reader, askOnV6: askOnV6, installed: { Storage.ready($0) })
    }
    static var readerTarget: ReaderModel { .byId(ReaderChoice.current(readerId, replacedBy: ReaderModel.replacements)) }
    /// The model that reads (Android `LlmRegistry.runnable`): the target when installed, else an installed model it
    /// replaced (a phone being migrated from E4B mobile-v1 keeps reading), else the target.
    static var reader: ReaderModel {
        // RC2 is the only summarizer (owner decision 2026-12-20): a replaced Prime6 never stands in while it downloads.
        if readerTarget.id == ReaderModel.rc2Id { return .rc2 }
        return .byId(ReaderChoice.runnable(readerId, replacedBy: ReaderModel.replacements, ready: { Storage.ready(.byId($0)) }))
    }
    /// Whether this phone runs a summarizer at all: RC2 from the 6 GB class (no fallback below it). DEV builds:
    /// VOX_NO_SUMMARIZER=1 simulates a smaller phone, =0 forces RC2 on a 4 GB test phone.
    static var summarizerSupported: Bool {
        if let f = Dev.env["VOX_NO_SUMMARIZER"] { return f != "1" }
        return ReaderModel.summarizerSupported(physical: ProcessInfo.processInfo.physicalMemory)
    }
    /// The model to load now (a reading or Ask): `reader`, or its fallback when too little memory is left for it
    /// this time (ReaderGate.forLoad); logged, never fatal.
    static func readerForLoad() -> ReaderModel {
        let m = reader, avail = UInt64(os_proc_available_memory())
        let id = ReaderGate.forLoad(chosen: m.id, available: avail, minAvailable: m.minAvailableBytes, fallback: m.fallback, fallbackReady: m.fallback.map { Storage.ready(.byId($0)) } ?? false)
        if id != m.id { StatusLog.add("trace reader \(m.id) needs \(m.minAvailableBytes / 1_048_576) MB free, \(avail / 1_048_576) MB left: \(id) reads this time") }
        else if m.minAvailableBytes > 0 { StatusLog.add("trace reader \(m.id) loads, \(avail / 1_048_576) MB free, phys \(ProcessInfo.processInfo.physicalMemory / 1_048_576) MB") }
        return .byId(id)
    }
}

/// Appearance (Android theme: Auto / Light / Dark; no e-ink on iOS).
enum Theme: String, CaseIterable, Identifiable {
    case auto, light, dark, eink
    var id: String { rawValue }
    var label: String { L("theme_" + rawValue) }
    var scheme: ColorScheme? { switch self { case .auto: return nil; case .light, .eink: return .light; case .dark: return .dark } }
}

/// Android EinkColors: a manual, flat, high-contrast light theme — black accent, bold legibility, no animation.
struct ThemeStyle: ViewModifier {
    let theme: Theme
    func body(content: Content) -> some View {
        if theme == .eink {
            content.tint(.black).environment(\.legibilityWeight, .bold).transaction { $0.disablesAnimations = true; $0.animation = nil }
        } else { content.tint(Vox.accent) }   // P2: the one action colour app-wide (toggles, links, buttons)
    }
}

/// What the app keeps on disk (Android Storage section): each model folder with its size, deletable.
enum Storage {
    struct Item: Identifiable { let url: URL; let bytes: Int64; var id: String { url.path }; var name: String { url.lastPathComponent }
        /// Android prettyModelName: the reader's chip name, the speech pair's model names, caches as "(compile cache)".
        var label: String {
            if let r = name.range(of: ".xnnpack_cache") { return L("storage_compile_cache", String(name[..<r.lowerBound])) }
            switch name { case "nemo": return "X-ASR + Nemotron-3"; case "E2B": return L("reader_model_e2b"); case "E4B": return L("reader_model_e4b_v1"); case ReaderModel.rc2Id: return L("reader_model_rc2"); case ReaderModel.prime6Id: return L("reader_model_prime6"); case ReaderModel.prime6SmallId: return L("reader_model_prime6_small"); case ReaderModel.e4bV2Id: return L("reader_model_e4b"); case ReaderModel.embedId: return "EmbeddingGemma 2 270M"; default: return name }
        }
        /// The XNNPACK weight cache inside a reader folder (rebuilt on next load when deleted with it).
        var cacheBytes: Int64 { (try? FileManager.default.attributesOfItem(atPath: url.appendingPathComponent(ModelStore.weightCache).path)[.size] as? Int64) ?? 0 }
        var kind: String { let n = name.lowercased(); if n == ReaderModel.embedId { return "model_kind_embed" }; return n.contains("asr") || n.contains("diariz") || n.contains("nemotron") ? "model_kind_asr" : (n.contains("gemma") || n.contains("prime6") || n.contains("mfa") || n.contains("litert") || n.contains("reader") || n.hasSuffix(".litertlm") ? "model_kind_llm" : "model_kind_other") } }
    static var modelsRoot: URL { FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("models") }
    static func size(_ u: URL) -> Int64 {
        guard let e = FileManager.default.enumerator(at: u, includingPropertiesForKeys: [.fileSizeKey]) else { return 0 }
        return e.compactMap { ($0 as? URL).flatMap { try? $0.resourceValues(forKeys: [.fileSizeKey]).fileSize } }.reduce(0) { $0 + Int64($1) }
    }
    static func models() -> [Item] {
        let d = (try? FileManager.default.contentsOfDirectory(at: modelsRoot, includingPropertiesForKeys: nil)) ?? []
        return d.map { Item(url: $0, bytes: size($0)) }.sorted { $0.name < $1.name }
    }
    static func delete(_ i: Item) { try? FileManager.default.removeItem(at: i.url) }
    /// Replaced notes models (E4B mobile-v1), deleted once their successor is installed AND has loaded once (its
    /// weight cache exists): until then the old one keeps reading (Android `ModelManager.reclaimReplacedLlm`).
    static func reclaimReplaced() {
        let gone = ReaderChoice.reclaimable(replacedBy: ReaderModel.replacements) { id in
            ready(.byId(id)) && FileManager.default.fileExists(atPath: modelsRoot.appendingPathComponent(id).appendingPathComponent(ModelStore.weightCache).path)
        }
        for id in gone where FileManager.default.fileExists(atPath: modelsRoot.appendingPathComponent(id).path) {
            StatusLog.add("deleting replaced \(id)"); try? FileManager.default.removeItem(at: modelsRoot.appendingPathComponent(id))
        }
    }
    /// Once the chosen recognizer `running` has loaded: the other variants and the pre-variant pair (with its XNNPACK
    /// cache) are deleted (Android ModelManager.reclaimOtherAsr). Never called with a stand-in.
    static func reclaimOtherAsr(_ running: AsrVariant) {
        let fm = FileManager.default
        for v in AsrRegistry.all where v != running { let d = modelsRoot.appendingPathComponent(v.id); if fm.fileExists(atPath: d.path) { StatusLog.add("deleting \(v.id)"); try? fm.removeItem(at: d) } }
        for n in ReaderModel.legacyXasrSizes.keys.flatMap({ [$0, $0 + ".wcache"] }) {
            let p = modelsRoot.appendingPathComponent("nemo/\(n)"); if fm.fileExists(atPath: p.path) { StatusLog.add("deleting legacy \(n)"); try? fm.removeItem(at: p) }
        }
    }
    /// The f380 diarizer loaded: the f190 stand-in and its XNNPACK cache go (Android ModelManager.reclaimLoaded).
    static func reclaimStandInDiar() {
        let fm = FileManager.default
        for n in [ReaderModel.standInDiarTflite, ReaderModel.standInDiarTflite + ".wcache"] {
            let p = modelsRoot.appendingPathComponent("nemo/\(n)"); if fm.fileExists(atPath: p.path) { StatusLog.add("deleting stand-in \(n)"); try? fm.removeItem(at: p) }
        }
    }
    /// Bytes `m` still has to download: files not in its folder at their size and not lent by an installed model.
    static func downloadBytes(_ m: ReaderModel) -> Int64 {
        let fm = FileManager.default
        func has(_ o: ReaderModel, _ f: ModelFile) -> Bool { (try? fm.attributesOfItem(atPath: modelsRoot.appendingPathComponent(o.id).appendingPathComponent(f.name).path)[.size] as? Int64) == f.size }
        return m.files.filter { f in !has(m, f) && !ReaderModel.readers.contains { o in o.id != m.id && ready(o) && o.files.contains { $0.sha256 == f.sha256 && $0.size == f.size } } }.reduce(0) { $0 + $1.size }
    }
    /// The chosen reader's files are all there (synchronous twin of ModelStore.isComplete).
    static func ready(_ m: ReaderModel) -> Bool {
        m.pinned && m.files.allSatisfy { (try? FileManager.default.attributesOfItem(atPath: modelsRoot.appendingPathComponent(m.id).appendingPathComponent($0.name).path)[.size] as? Int64) == $0.size }
    }
}

/// Android ThreadBench: ~1 s of how well this phone scales across threads. Each worker streams its slice
/// of a buffer larger than the caches with a multiply-add (the engines' memory-bound mat-vec shape).
/// Scores are elements per ms, best of REPS interleaved rounds.
enum ThreadBench {
    private static let elements = 1 << 22, passes = 6, reps = 4

    static func run(_ candidates: [Int]) -> [Int: Double] {
        let a = UnsafeMutablePointer<Float>.allocate(capacity: elements), b = UnsafeMutablePointer<Float>.allocate(capacity: elements)
        defer { a.deallocate(); b.deallocate() }
        for i in 0..<elements { a[i] = Float(i & 1023) * 1e-3; b[i] = 1 - Float(i & 511) * 1e-3 }
        _ = measure(1, a, b)
        var best = Dictionary(uniqueKeysWithValues: candidates.map { ($0, 0.0) })
        for _ in 0..<reps { for n in candidates { best[n] = max(best[n]!, measure(n, a, b)) } }
        return best
    }

    /// The fewest threads within `slack` of the best throughput.
    static func pick(_ scores: [Int: Double], slack: Double = 0.05) -> Int? {
        guard let top = scores.values.max() else { return nil }
        return scores.filter { $0.value >= top * (1 - slack) }.keys.min()
    }

    private static func measure(_ n: Int, _ a: UnsafeMutablePointer<Float>, _ b: UnsafeMutablePointer<Float>) -> Double {
        let sinks = UnsafeMutablePointer<Float>.allocate(capacity: n); defer { sinks.deallocate() }
        let group = DispatchGroup(), t0 = DispatchTime.now().uptimeNanoseconds
        // Shared with the worker threads: they only read a and b, each writes its own sinks slot, and group.wait()
        // ends every access before the buffers are freed.
        nonisolated(unsafe) let pa = a, pb = b, out = sinks
        for w in 0..<n {
            group.enter()
            let th = Thread {
                let from = elements * w / n, to = elements * (w + 1) / n
                var acc: Float = 0
                for _ in 0..<passes { for i in from..<to { acc += pa[i] * pb[i] } }
                out[w] = acc; group.leave()
            }
            th.qualityOfService = .userInitiated; th.start()
        }
        group.wait()
        let ms = Double(DispatchTime.now().uptimeNanoseconds - t0) / 1e6
        return Double(elements * passes) / max(ms, 0.001)
    }
}
