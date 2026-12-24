import Foundation
import UniformTypeIdentifiers

/// The app's in-app language choice, mirrored into the App Group so the widgets and the Share Extension follow it
/// instead of the phone's language.
enum SharedLanguage {
    static let key = "language"
    static var group: UserDefaults? { UserDefaults(suiteName: ShareInbox.appGroup) }
    static func mirror(_ code: String, to d: UserDefaults? = group) { d?.set(code, forKey: key) }
    /// `main`'s table of the chosen language; `main` itself (the phone's language) for "system" or nothing mirrored.
    static func bundle(in main: Bundle = .main, defaults d: UserDefaults? = group) -> Bundle {
        guard let code = d?.string(forKey: key), let path = main.path(forResource: code, ofType: "lproj"), let b = Bundle(path: path) else { return main }
        return b
    }
    static func text(_ k: String) -> String { bundle().localizedString(forKey: k, value: nil, table: nil) }
}

/// PM-18: the hand-over between the share extension and the app, through the App Group container. The extension
/// copies the shared files into a batch folder and writes the manifest last; the app claims complete batches by
/// moving them into its own folder, then imports them like opened files. Compiled into both.
enum ShareInbox {
    static let appGroup = "group.tw.com.pesi.primeminutes"
    static let importURL = URL(string: "primeminutes://import")!
    static let manifestName = "manifest.json"
    static let sessionTypeId = "tw.com.pesi.primeminutes.session"
    struct Manifest: Codable, Equatable { var created: Date; var files: [String] }

    /// nil without the App Group entitlement (an ad-hoc build).
    static var root: URL? { FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroup)?.appendingPathComponent("ShareInbox", isDirectory: true) }
    static var claimed: URL { FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("SharedImports", isDirectory: true) }

    static func isImportURL(_ u: URL) -> Bool { u.scheme?.lowercased() == "primeminutes" && u.host?.lowercased() == "import" }
    static func isClaimed(_ u: URL, in dir: URL = claimed) -> Bool { u.standardizedFileURL.path.hasPrefix(dir.standardizedFileURL.path + "/") }

    /// The first registered type the app imports: audio, video or a Prime Minutes meeting.
    static func mediaType(_ identifiers: [String]) -> String? {
        identifiers.first { id in
            if id == sessionTypeId { return true }
            guard let t = UTType(id) else { return false }
            return t.conforms(to: .audio) || t.conforms(to: .movie)
        }
    }

    /// A file name safe to write: no path, not hidden, short enough for the filesystem, with an extension.
    static func safeName(_ name: String, fallbackExtension: String? = nil) -> String {
        var n = (name as NSString).lastPathComponent.replacingOccurrences(of: "/", with: "").replacingOccurrences(of: ":", with: "-")
        while n.hasPrefix(".") { n.removeFirst() }
        var ext = (n as NSString).pathExtension, stem = (n as NSString).deletingPathExtension
        if ext.isEmpty { ext = fallbackExtension ?? "" }
        if stem.isEmpty { stem = "shared" }
        stem = String(stem.prefix(60))
        return ext.isEmpty ? stem : stem + "." + ext
    }
    /// `name`, numbered until it is none of `taken`.
    static func unique(_ name: String, taken: [String]) -> String {
        let ext = (name as NSString).pathExtension, stem = (name as NSString).deletingPathExtension
        var out = name, i = 2
        while taken.contains(out) { out = ext.isEmpty ? "\(stem) \(i)" : "\(stem) \(i).\(ext)"; i += 1 }
        return out
    }

    /// Written last and atomically: a batch without it is still being copied.
    static func writeManifest(_ files: [String], in batch: URL, now: Date = Date()) throws {
        try JSONEncoder().encode(Manifest(created: now, files: files)).write(to: batch.appendingPathComponent(manifestName), options: .atomic)
    }

    /// "batch/name" of a claimed file.
    static func key(_ u: URL) -> String { u.deletingLastPathComponent().lastPathComponent + "/" + u.lastPathComponent }

    /// The claimed files not imported yet, oldest batch first: a file is deleted only once its job is queued or its
    /// meeting saved, so one left by a kill (or a "Later" at the model prompt) is offered again. `excluding`: the keys
    /// already being imported by this process.
    static func pending(in dir: URL = claimed, excluding: Set<String> = []) -> [URL] {
        let fm = FileManager.default
        var out: [(Date, [URL])] = []
        for b in (try? fm.contentsOfDirectory(atPath: dir.path)) ?? [] {
            let batch = dir.appendingPathComponent(b, isDirectory: true)
            guard let data = try? Data(contentsOf: batch.appendingPathComponent(manifestName)), let m = try? JSONDecoder().decode(Manifest.self, from: data) else { continue }
            out.append((m.created, m.files.map { batch.appendingPathComponent(($0 as NSString).lastPathComponent) }
                .filter { fm.fileExists(atPath: $0.path) && !excluding.contains(key($0)) }))
        }
        return out.sorted { $0.0 < $1.0 }.flatMap(\.1)
    }

    /// When a received file arrived here. A copy keeps the original's modification date (an old recording AirDropped or
    /// opened in) and that date may even be in the future, so its age is counted from when it was added to the folder,
    /// else from its last change of any kind.
    static func arrived(_ u: URL, now: Date = Date()) -> Date {
        let v = try? u.resourceValues(forKeys: [.addedToDirectoryDateKey, .attributeModificationDateKey, .contentModificationDateKey])
        return v?.addedToDirectoryDate ?? v?.attributeModificationDate ?? v?.contentModificationDate ?? now
    }
    /// Removes what has been in `dir` for more than `maxAge`.
    static func sweepReceived(_ dir: URL, now: Date = Date(), maxAge: TimeInterval = 3600) {
        let fm = FileManager.default
        for f in (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? [] where now.timeIntervalSince(arrived(f, now: now)) > maxAge {
            try? fm.removeItem(at: f)
        }
    }

    /// Claimed batches with nothing left to import, or claimed more than `maxAge` ago.
    static func sweep(_ dir: URL = claimed, now: Date = Date(), maxAge: TimeInterval = 7 * 86_400) {
        let fm = FileManager.default
        for b in (try? fm.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
            let empty = (try? fm.contentsOfDirectory(atPath: b.path))?.allSatisfy { $0 == manifestName } == true
            if empty || now.timeIntervalSince(arrived(b, now: now)) > maxAge { try? fm.removeItem(at: b) }
        }
    }

    /// Moves every complete batch into `into` and returns its files, oldest batch first. A batch left without a
    /// manifest (the extension was killed mid-copy) is removed once stale.
    @discardableResult static func claim(root: URL?, into: URL = claimed, now: Date = Date(), staleAfter: TimeInterval = 3600) -> [URL] {
        let fm = FileManager.default
        guard let root, let batches = try? fm.contentsOfDirectory(at: root, includingPropertiesForKeys: [.contentModificationDateKey]) else { return [] }
        var out: [(Date, [URL])] = []
        for b in batches {
            guard let data = try? Data(contentsOf: b.appendingPathComponent(manifestName)), let m = try? JSONDecoder().decode(Manifest.self, from: data) else {
                let changed = (try? b.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate ?? now
                if now.timeIntervalSince(changed) > staleAfter { try? fm.removeItem(at: b) }
                continue
            }
            let to = into.appendingPathComponent(b.lastPathComponent, isDirectory: true)
            try? fm.createDirectory(at: into, withIntermediateDirectories: true)
            guard (try? fm.moveItem(at: b, to: to)) != nil else { continue }
            out.append((m.created, m.files.map { to.appendingPathComponent(($0 as NSString).lastPathComponent) }.filter { fm.fileExists(atPath: $0.path) }))
        }
        return out.sorted { $0.0 < $1.0 }.flatMap(\.1)
    }
}

/// A received file is copied here first and moves into the library's audio folder only once it is wanted, so a kill
/// (say, at the duplicate prompt) leaves no unreferenced audio: the whole folder goes at the next launch.
enum ImportStaging {
    static var dir: URL { FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("ImportStaging", isDirectory: true) }
    static func url(_ name: String, in dir: URL = dir) -> URL { dir.appendingPathComponent(name) }
    static func prepare(_ dir: URL = dir) { try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true) }
    static func commit(_ name: String, from staging: URL = dir, to folder: URL) -> Bool {
        (try? FileManager.default.moveItem(at: url(name, in: staging), to: folder.appendingPathComponent(name))) != nil
    }
    static func discard(_ name: String, in dir: URL = dir) { try? FileManager.default.removeItem(at: url(name, in: dir)) }
    /// At launch, before any import starts.
    static func clear(_ dir: URL = dir) { try? FileManager.default.removeItem(at: dir) }

    /// The meeting a received one duplicates. `persisted` reads the disk: the UI's list is still empty when a cold
    /// launch imports.
    @MainActor static func existing<T: Identifiable>(_ id: T.ID, persisted: () async -> [T]) async -> T? { await persisted().first { $0.id == id } }

    /// Moves the staged audio into `folder` and saves what refers to it. A failure of either leaves no audio behind.
    @MainActor static func commit(_ name: String?, from staging: URL = dir, to folder: URL, save: () async throws -> Void) async -> Bool {
        if let name, !commit(name, from: staging, to: folder) { discard(name, in: staging); return false }
        do { try await save(); return true } catch {
            if let name { discard(name, in: folder) }
            return false
        }
    }
}

/// Runs imports' look-up-then-save steps one at a time: two copies of one meeting in a batch must not both find
/// nothing and save over each other.
@MainActor final class SerialImports {
    private var last: Task<Void, Never>?
    func run(_ body: @escaping @MainActor () async -> Void) async {
        let previous = last
        let next = Task { @MainActor in await previous?.value; await body() }
        last = next
        await next.value
    }
}
