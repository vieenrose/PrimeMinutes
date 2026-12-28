// macOS host test (Mac Catalyst, for ModelStore's UIKit): Prime6 v2 is downloaded from its own repo now. A phone that has
// it, or part of it, from the first address must not download it again, lose its weight cache or lose its partial file.
import Foundation
import CryptoKit

// What ModelStore and BackgroundDownload name from the app's other files; none of it runs here.
func L(_ key: String, _ args: CVarArg...) -> String { key }
enum StatusLog { static func add(_ s: String) {} }
enum Dev { static let env: [String: String] = [:] }
@MainActor final class Model { static let shared = Model(); struct Downloads { func start() {} }; let downloads = Downloads() }
@MainActor final class KeywordAlerts { static let shared = KeywordAlerts(); nonisolated static let runKey = ""; func fromNotification(_ i: [AnyHashable: Any]) -> Bool { false } }
enum BackgroundCheck { static let channelKey = "" }
@MainActor final class NotificationRoute { static let shared = NotificationRoute(); var channel: String? }

final class Requests: @unchecked Sendable {
    private let lock = NSLock(); private var list: [String] = []
    func add(_ s: String) { lock.lock(); list.append(s); lock.unlock() }
    var all: [String] { lock.lock(); defer { lock.unlock() }; return list }
}

@main struct PrimeSourceMoveTests {
    static func main() async throws {
        var failures = 0
        func check<T: Equatable>(_ a: T, _ b: T, _ what: String) { if a != b { failures += 1; print("FAIL \(what)\n  want: \(b)\n  got:  \(a)") } }
        // What app versions up to 0.62.0 wrote on the phone: literals, so the registry cannot change them unnoticed.
        let oldRev = "69436ad573f2ac386afe648ab8ee1032c179c588"
        let oldFiles: [(String, Int64, String)] = [
            ("tokenizer.spiece", 4_689_013, "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"),
            ("embedder_quantized.tflite", 348_137_600, "ea2311b93a48e405e1fc1f130bfb48f86cc86af11816339da7e7d0271dc33f64"),
            ("per_layer_embedder_quantized.tflite", 1_421_880_640, "22d61d92b9f8dd2e7a2340130bdf06390bc6d477d79205b284fa1d4cee521ccd"),
            ("optC_phaseB_opd80_main.tflite", 1_896_874_508, "e2e6ae621017bc0e452fbbd1468087eeeb2b681de213f758e230d5c810b9d739"),
            ("optC_phaseB_opd80_main.tflite.ids", 126_944, "e8c6a7998b85b5224a38760459ef9cb23edab64297df9fdbb0803c28e0c5b340"),
            ("auxiliary.tflite", 2_792_660, "a38e79f2ccf8ce4bea6488192e83ac51ef03f3b30c7d7d8b3ad1346bb26f20c2"),
        ]
        let fm = FileManager.default, rc2 = ReaderModel.rc2, commit = ReaderModel.rc2SourceCommit

        // Red until the new repo is published and its commit is in the registry: this must not be merged before.
        check(commit.range(of: "^[0-9a-f]{40}$", options: .regularExpression) != nil, true, "fill in ReaderModel.rc2SourceCommit")

        // Only the address moved.
        check(rc2.id, "prime6-v2-rc2", "folder"); check(rc2.rev, oldRev, "stamp")
        check(rc2.files.map { "\($0.name) \($0.size) \($0.sha256 ?? "")" }, oldFiles.map { "\($0.0) \($0.1) \($0.2)" }, "files")
        check(rc2.files.map { rc2.url($0).absoluteString },
              oldFiles.map { "https://huggingface.co/Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT/resolve/\(commit)/\($0.0)" }, "addresses")
        for m in [ReaderModel.prime6, .prime6Small] {
            check(m.files.map { m.url($0).absoluteString }, m.files.map { "https://huggingface.co/\(m.repo)/resolve/\(m.rev)/\($0.name)" }, "\(m.id) addresses unchanged")
        }

        let root = fm.temporaryDirectory.appendingPathComponent("p6move-\(UUID().uuidString)")
        defer { try? fm.removeItem(at: root) }
        let none = Requests()

        // The real registry entry on a phone where 0.62.0 installed the model (sparse files of the real sizes).
        do {
            let store = ModelStore(root: root.appendingPathComponent("installed")) { r, _, _, _ in none.add(r.url!.absoluteString); throw CancellationError() }
            let d = await store.dir(rc2); try fm.createDirectory(at: d, withIntermediateDirectories: true)
            for f in oldFiles {
                fm.createFile(atPath: d.appendingPathComponent(f.0).path, contents: nil)
                let h = try FileHandle(forWritingTo: d.appendingPathComponent(f.0)); try h.truncate(atOffset: UInt64(f.1)); try h.close()
            }
            try oldRev.write(to: d.appendingPathComponent(".revision"), atomically: true, encoding: .utf8)
            let cache = d.appendingPathComponent("weights.xnnpack_cache"); try "packed".write(to: cache, atomically: true, encoding: .utf8)
            check(await store.isComplete(rc2), true, "an installed model stays installed")
            do { try await store.download(rc2) { _, _ in } } catch { check("\(error)", "", "an ensure on an installed model") }
            check(none.all, [], "nothing is requested")
            check(try? String(contentsOf: cache, encoding: .utf8), "packed", "weight cache kept")
            check(await store.isComplete(rc2), true, "still installed after an ensure")
        }

        // A download the old version left half done goes on from the new address, byte for byte where it stopped.
        do {
            let main = Data((0..<300_000).map { UInt8($0 % 251) }), tok = Data("tokenizer".utf8)
            func file(_ n: String, _ b: Data) -> ModelFile {
                ModelFile(name: n, remote: n, size: Int64(b.count), sha256: SHA256.hash(data: b).map { String(format: "%02x", $0) }.joined())
            }
            var m = ReaderModel(id: rc2.id, repo: rc2.repo, rev: rc2.rev, files: [file("tokenizer.spiece", tok), file("main.tflite", main)])
            m.sourceRev = rc2.sourceRev
            let seen = Requests()
            let store = ModelStore(root: root.appendingPathComponent("partial")) { r, part, from, progress in
                seen.add("\(r.url!.absoluteString) from \(from)")
                let tmp = part.appendingPathExtension("tmp"); try main.suffix(from: Int(from)).write(to: tmp)
                try PartPlan.merge(tmp, into: part, status: from > 0 ? 206 : 200)
                progress(Int64(main.count))
            }
            let d = await store.dir(m); try fm.createDirectory(at: d, withIntermediateDirectories: true)
            try tok.write(to: d.appendingPathComponent("tokenizer.spiece"))
            try main.prefix(100_000).write(to: d.appendingPathComponent("main.tflite.part"))
            check(await store.isComplete(m), false, "a partial download is not a model")
            try await store.download(m) { _, _ in }
            check(seen.all, ["https://huggingface.co/Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT/resolve/\(commit)/main.tflite from 100000"], "only the rest of the unfinished file")
            check(try Data(contentsOf: d.appendingPathComponent("main.tflite")) == main, true, "whole file")
            check(try Data(contentsOf: d.appendingPathComponent("tokenizer.spiece")) == tok, true, "finished file kept")
            check(try String(contentsOf: d.appendingPathComponent(".revision"), encoding: .utf8), oldRev, "stamp of the first release")
            check(await store.isComplete(m), true, "installed")
        }

        print(failures == 0 ? "prime-source-move tests PASS" : "\(failures) FAILED"); exit(failures == 0 ? 0 : 1)
    }
}
