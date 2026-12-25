import Foundation
import CryptoKit
import Network
import UIKit

/// Reader model files on the device (port of Android LlmRegistry + ModelManager download path):
/// Hugging Face, revision-pinned, size + sha256 checked, resumable via HTTP Range.
struct ModelFile { let name: String, remote: String, size: Int64, sha256: String? }

struct ReaderModel {
    let id: String, repo: String, rev: String
    let files: [ModelFile]
    /// The GPU's prefill/decode graph (ML Drift), fetched only when the user tests the GPU; E2B only.
    var gpu: ModelFile? = nil
    /// How to drive these weights (model_cards/<name>.json): chat template, sampler, budgets, the
    /// reader protocol and the title/prose/Ask prompts.
    var card: ModelCard = .default
    /// The model that replaces this one (Android `LlmSpec.replacedBy`): not offered any more; it reads on a
    /// phone that has it until its successor is installed, then its files are deleted.
    var replacedBy: String? = nil
    /// RAM a phone must report (`physicalMemory`) for the model to be offered; 0 = every phone.
    var minPhysicalBytes: UInt64 = 0
    /// Offered only below this much RAM (0 = no upper bound): the smaller v6 model where the larger one does not fit.
    var maxPhysicalBytes: UInt64 = 0
    /// Memory the app must still be allowed (`os_proc_available_memory`) when the model loads, else `fallback`
    /// reads that run (ReaderGate.forLoad); 0 = no check.
    var minAvailableBytes: UInt64 = 0
    var fallback: String? = nil
    /// The model generation shown next to its name in Settings (`v4` = the Gemma-4 meeting agents, `v6` = Prime6).
    var generation = "v4"
    /// False while the registry entry still holds placeholder artifacts (revision, sizes, sha256 not yet published):
    /// such a model is never offered, downloaded or loaded (a nil or made-up hash would install unchecked bytes).
    var pinned = true
    /// The graph the engine loads as its main model, and the SentencePiece file (Android `LlmSpec.mainFile`): the Gemma-4
    /// mobile names unless the export names them otherwise (Prime6: `prime6_3p5gb_main.tflite`, `tokenizer.spiece`).
    var mainFile = "prefill_decode_fused.tflite", tokenizerFile = "Section1_SP_Tokenizer.spiece"
    /// Below this much RAM the summarizer runs after the transcription instead of beside ASR + diarizer (on top of
    /// ReaderGate.readAfterTranscriptionBelow); 0 = the general gate only.
    var liveMinPhysicalBytes: UInt64 = 0
    var template: ChatTemplate { card.template }
    var maxCtx: Int { card.onePass?.context ?? (card.mode == .brief ? 32768 : 4096) }
    /// Bytes to download for the whole model (the registry's sizes; the GPU graph is not part of it).
    var totalBytes: Int64 { files.reduce(0) { $0 + $1.size } }
    func url(_ f: ModelFile) -> URL { URL(string: f.remote.hasPrefix("https://") ? f.remote : "https://huggingface.co/\(repo)/resolve/\(rev)/\(f.remote)")! }

    /// Speech engine, diarizer part (Android `ModelManager.DIAR_HOST` + `DIAR_GRAPH`), in models/nemo; CPU only. The
    /// recognizer is one of the `asr(_:)` variants (the Settings latency). Installs from before the variants also hold the
    /// 480 ms non-punct pair in models/nemo (`legacyXasr*`): it transcribes until the chosen variant is installed, then it
    /// is deleted. Likewise installs from before the f380 diarizer graph hold the f190 one (`standInDiarTflite`).
    static let speech: ReaderModel = {
        let host = "37d2f9c8056f3427af324d0c1fc7910c70b65375"
        return ReaderModel(id: "nemo", repo: "", rev: "", files: [
            ModelFile(name: "diar_host.bin", remote: "https://huggingface.co/Luigi/primeminutes-nemo-litert/resolve/\(host)/diar_host.bin",
                      size: 133_648, sha256: "5286c71593db47460a51d319605432d3103eaf1c4e99fbdebf53d5bf60e62c36"),
            // LiteRT CPU graph of the diarizer, 380-frame window: the checkpoint's trained 264-frame speaker cache + 50-frame
            // chunk + 12 right context fit (DiarHost derives the cache from the graph). Same weights as the f190 graph.
            ModelFile(name: diarTflite, remote: "https://huggingface.co/Luigi/primeminutes-nemo-litert/resolve/693b752bd7a9e5128e174df09830aab5fceb8c22/\(diarTflite)",
                      size: 101_324_560, sha256: "9aa577325f7258345e7f7ff407ebdb105d365f8e0383aa2da2d833a5d255a52f"),
        ])
    }()
    static let diarTflite = "sortformer_int8_f380.tflite"
    /// The 190-frame graph (speaker cache 128) of earlier installs: no longer downloaded, it diarizes until the f380 graph
    /// has loaded once (`Storage.reclaimStandInDiar`).
    static let standInDiarTflite = "sortformer_int8_f190.tflite", standInDiarBytes: Int64 = 101_279_632

    static let legacyXasrHost = "xasr_host.bin", legacyXasrTflite = "xasr_stream_q8_octav.tflite"
    static let legacyXasrSizes: [String: Int64] = [legacyXasrHost: 16_497_008, legacyXasrTflite: 152_653_712]
    /// One recognizer variant (AsrRegistry): the shared host weights + its graph, in models/xasr-punct-<ms>ms.
    static func asr(_ v: AsrVariant) -> ReaderModel {
        ReaderModel(id: v.id, repo: "", rev: v.tfliteSha, files: [
            ModelFile(name: AsrRegistry.hostFile, remote: "\(AsrRegistry.repo)/\(AsrRegistry.rev)/\(AsrRegistry.hostFile)", size: AsrRegistry.hostBytes, sha256: AsrRegistry.hostSha),
            ModelFile(name: v.tfliteFile, remote: "\(AsrRegistry.repo)/\(AsrRegistry.rev)/\(v.tfliteFile)", size: v.tfliteBytes, sha256: v.tfliteSha),
        ])
    }

    private static let tokSha = "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"
    private static let promptSha = "406040c70270b5b9d47a4222138fcf2177f361dcbfb79fba164ca2559e0ffbf3"
    private static let promptShaV2 = "044150e8e18c05f807c88ca88358953f81fcc74fe85959184d66c65d81fd4843"
    private static func make(_ id: String, _ repo: String, _ rev: String, dir: String, prompt: String, promptSha: String = promptSha, _ g: [(Int64, String)]) -> ReaderModel {
        ReaderModel(id: id, repo: repo, rev: rev, files: [
            ModelFile(name: "Section1_SP_Tokenizer.spiece", remote: dir + "/Section1_SP_Tokenizer.spiece", size: 4_689_013, sha256: tokSha),
            ModelFile(name: "Section2_TFLiteModel_tf_lite_embedder.tflite", remote: dir + "/Section2_TFLiteModel_tf_lite_embedder.tflite", size: g[0].0, sha256: g[0].1),
            ModelFile(name: "Section3_TFLiteModel_tf_lite_per_layer_embedder.tflite", remote: dir + "/Section3_TFLiteModel_tf_lite_per_layer_embedder.tflite", size: g[1].0, sha256: g[1].1),
            ModelFile(name: "prefill_decode_fused.tflite", remote: dir + "/prefill_decode_fused.tflite", size: g[2].0, sha256: g[2].1),
            ModelFile(name: "system_prompt.txt", remote: prompt, size: 1_686, sha256: promptSha),
        ])
    }
    static let e2b: ReaderModel = {
        var m = make("E2B", "Luigi/gemma-4-E2B-meeting-agent-zh-GGUF", "f47086170552f9b8e8719e9884af9fb9b56156d1",
            dir: "mobile-v1/mfa", prompt: "mobile-v1/system_prompt.txt", [
            (103_811_720, "280327ee5720663acd2268c2e5d42caad33f70ba7931eef8c8b3018b4e2a4980"),
            (1_284_518_392, "dca1e5553b4159558b17073c94fcc7ff16646e99a56a0614728435ac4b571720"),
            (818_394_320, "6a7555ccc349be490fca4ed63ebf7fdafd8e4a4510012f3ae9c38f8009b5fcae")])
        m.card = .load("gemma4-meeting-agent-zh")
        m.gpu = ModelFile(name: "prefill_decode_fused.gpu.tflite",
            remote: "https://huggingface.co/Luigi/gemma-4-E2B-meeting-agent-zh-GGUF/resolve/0b682ba385e1d635cae685a60a07e8f9e6accbac/mobile-v1/mfa-gpu/prefill_decode_fused.tflite",
            size: 798_240_440, sha256: "a3504d11e97a346ec81b1db4d47aff55d1acf74bb2cd2129fb016e523b36c4ae")
        return m
    }()
    /// E4B mobile-v1: replaced by `e4bV2` (2026-10-18), kept only to migrate phones that have it.
    static let e4b: ReaderModel = {
        var m = make("E4B", "Luigi/gemma-4-E4B-meeting-agent-zh-LiteRT", "70e095dc5db8d4edac901578a6e0f04d994ad95e",
            dir: "mfa", prompt: "system_prompt.txt", [
            (170_920_584, "94cf45ffd3d0dd7040d27b22e70845cf1054db90613bf31d8ffc1623d23d4a40"),
            (836_778_512, "d35fe41db89fa0128f5da9530886a12581cee715369e1b9ed9a3644e43d16a6a"),
            (2_260_210_576, "34858194f4f596fae132470a2e0f2f0f276e540c7af8502e4ef7cca99e871424")])
        m.card = .load("gemma4-meeting-agent-zh")
        m.replacedBy = e4bV2Id
        m.minPhysicalBytes = e4bMinPhysical; m.minAvailableBytes = e4bMinAvailable; m.fallback = "E2B"
        return m
    }()
    static let e4bV2Id = "E4B-v2"
    /// E4B on the 6 GB class of iPhone and up (a 6 GB 14 Pro Max reports 5637 MB, 4 GB phones about 3.6 GiB: 5 GiB keeps a margin).
    /// Measured 2026-10-18 on a 14 Pro Max 6 GB, E4B mobile-v2: peak footprint 1.14 GB, at least 3.3 GB still
    /// available with the increased-memory-limit entitlement; below 2.5 GB available the run reads with E2B.
    static let e4bMinPhysical: UInt64 = 5 << 30, e4bMinAvailable: UInt64 = 2_500_000_000
    /// E4B mobile-v2 (Android `gemma4-e4b-meeting-agent-zh-mobile-v2`): a new main graph and system prompt; the
    /// embedders and tokenizer are byte-identical to mobile-v1 E4B (reused, not downloaded again). Its card sets
    /// its note cap and prose budget (docs/model-eval-mobile-v2.md). CPU only (no GPU graph).
    static let e4bV2: ReaderModel = {
        var m = make(e4bV2Id, "Luigi/gemma-4-E4B-meeting-agent-zh-LiteRT", "389bc2f944f1c5a4d74bc30348e32e13e931d987",
            dir: "mobile-v2/mfa", prompt: "mobile-v2/system_prompt.txt", promptSha: promptShaV2, [
            (170_920_584, "94cf45ffd3d0dd7040d27b22e70845cf1054db90613bf31d8ffc1623d23d4a40"),
            (836_778_512, "d35fe41db89fa0128f5da9530886a12581cee715369e1b9ed9a3644e43d16a6a"),
            (2_260_210_576, "2d346d0e5f4c1a91ae3ab9df7cea2e29992f4d60a7c661ccbc886e964fe618d0")])
        m.card = .load("gemma4-meeting-agent-zh-v2")
        m.minPhysicalBytes = e4bMinPhysical; m.minAvailableBytes = e4bMinAvailable; m.fallback = "E2B"
        return m
    }()
    /// Prime6-3.5GB (Nemotron-3.5-Bolt-E4B D2_S12), the first v6 model: a one-pass 32k summarizer (card `prime6-3.5gb-v6`,
    /// mode one_pass), not a note reader. Split-cache layout: tokenizer, two quantized embedders, main graph +
    /// reduced-vocab .ids and auxiliary.tflite (RoPE, masks, cache update); KV quantized per token by the engine.
    ///
    /// Artifacts pinned from the published release (NEEDS DEVICE VALIDATION: memory gate, speed, output).
    static let prime6Id = "prime6-3.5gb"
    static let prime6Artifacts = Prime6Artifacts(
        repo: "Luigi/Prime6-3.5GB-meeting-summarizer-zh-LiteRT", rev: "33c5483035b754c3b7f8548462ff4244b6aeaf72", dir: "",
        files: [   // from the maintainer's release manifest (reports/v6_release_manifest.md), split-cache layout
            ("tokenizer.spiece", 4_689_013, "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"),
            ("embedder_quantized.tflite", 348_137_600, "ea2311b93a48e405e1fc1f130bfb48f86cc86af11816339da7e7d0271dc33f64"),
            ("per_layer_embedder_quantized.tflite", 1_421_880_640, "22d61d92b9f8dd2e7a2340130bdf06390bc6d477d79205b284fa1d4cee521ccd"),
            ("prime6_3p5gb_main.tflite", 2_661_100_416, "8f3576ea4683a767769feb666bef322e1754b13b2a2ac2dec2f2b07e4f186b51"),
            ("prime6_3p5gb_main.tflite.ids", 126_944, "44e862a85803c46681396f9646f4aa0a6a6602347eb178f5407522a429ac281e"),
            ("auxiliary.tflite", 2_792_660, "a38e79f2ccf8ce4bea6488192e83ac51ef03f3b30c7d7d8b3ad1346bb26f20c2"),
        ],
        // The split-cache graph runs on the maintainer's engine (@280605e5, ported into ios/native/mfa with split_attn).
        engineReady: true)
    struct Prime6Artifacts {
        let repo: String, rev: String, dir: String
        let files: [(String, Int64, String?)]
        var engineReady = true
        /// Every artifact has a revision, a size and a sha256, and the iOS engine can load the layout.
        var complete: Bool { engineReady && !rev.isEmpty && !files.isEmpty && files.allSatisfy { $0.1 > 0 && ($0.2?.count ?? 0) == 64 } }
        var modelFiles: [ModelFile] {
            files.map { ModelFile(name: $0.0, remote: dir.isEmpty ? $0.0 : dir + "/" + $0.0, size: $0.1, sha256: $0.2) }
        }
        /// The graph the engine loads as the main model (the largest .tflite).
        var tokenizer: String { files.first { $0.0.hasSuffix(".spiece") }?.0 ?? "Section1_SP_Tokenizer.spiece" }
        var main: String { files.filter { $0.0.hasSuffix(".tflite") }.max { $0.1 < $1.1 }?.0 ?? "prefill_decode_fused.tflite" }
    }
    /// Prime6 on the 8 GB class of iPhone only (a 6 GB 14 Pro Max reports 5637 MB; 8 GB phones about 7.5 GiB). Estimated, NOT
    /// measured: host RSS of the split graph is 3.39-3.41 GB; the int8 KV cache at 32k adds ~0.8 GB (24 layers x 2 x 2 KV
    /// heads x 32768 x 256 B), attention scratch ~0.25 GB: ~4.5 GB for the summarizer, beside ~0.4 GB of ASR + diarizer
    /// (the same estimate as Android PRIME6_MIN_RAM). A 6 GB phone leaves the app about 3.3 GB (increased-memory-limit
    /// entitlement, measured with E4B): too little. NEEDS DEVICE VALIDATION (mobile-layout footprint at 32k on an 8 GB
    /// iPhone; clean mmap'd weight pages do not count against the limit, so the real need may be lower) before it ships;
    /// below `prime6MinAvailable` free the run reads with E4B.
    static let prime6MinPhysical: UInt64 = 7 << 30, prime6MinAvailable: UInt64 = 4_500_000_000
    static let prime6: ReaderModel = {
        let a = prime6Artifacts
        var m = ReaderModel(id: prime6Id, repo: a.repo, rev: a.rev, files: a.modelFiles)
        m.card = .load("prime6-3.5gb-v6")
        m.replacedBy = rc2Id
        m.mainFile = a.main; m.tokenizerFile = a.tokenizer
        m.generation = "v6"; m.pinned = a.complete
        m.minPhysicalBytes = prime6MinPhysical; m.minAvailableBytes = prime6MinAvailable; m.fallback = prime6SmallId
        m.liveMinPhysicalBytes = prime6MinPhysical
        return m
    }()
    /// Prime6-2GB, the second v6 model (card `prime6-2gb-v6`: same one-pass contract as Prime6-3.5GB until told otherwise),
    /// for the phones under Prime6-3.5GB's gate. PLACEHOLDER ARTIFACTS, unpinned like `prime6Artifacts`.
    ///
    /// Gates (estimated, NEEDS DEVICE VALIDATION): offered from the 4 GB class (`ReaderGate.readAfterTranscriptionBelow`,
    /// 3.2e9 — the iPhones supported today) up to Prime6-3.5GB's 7 GiB. Memory: ~2 GB of weights (mmap'd, mostly clean
    /// pages iOS can drop), plus a 32k int8 KV cache whose size depends on the 2GB export's layers/KV heads (~0.4-0.8 GB
    /// dirty if it keeps E4B-like attention) and ~0.25 GB scratch. A 4 GB iPhone leaves the app ~1.9 GB beside ASR +
    /// diarizer (iPhone 13, E2B live): too tight for 32k live, so below 5 GiB it summarizes after the transcription
    /// (`liveMinPhysicalBytes`); a 6 GB phone (~3.3 GB available) runs it live. maxCtx stays 32768 (the card's): a part is
    /// cut at that size. The engine allocates the whole cache at load (length = context), so if the 4 GB device test
    /// fails, the first lever is a smaller `context` in this card (16384, more parts), not the gate.
    static let prime6SmallId = "prime6-2gb"
    static let prime6SmallArtifacts = Prime6Artifacts(
        repo: "Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT",
        rev: "c740721fddc6dfc27e44af031b9f7e4c3ab9f11e",
        dir: "",
        files: [
            ("tokenizer.spiece", 4_689_013, "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"),
            ("embedder_quantized.tflite", 348_137_600, "ea2311b93a48e405e1fc1f130bfb48f86cc86af11816339da7e7d0271dc33f64"),
            ("per_layer_embedder_quantized.tflite", 1_421_880_640, "22d61d92b9f8dd2e7a2340130bdf06390bc6d477d79205b284fa1d4cee521ccd"),
            ("prime6_2gb_main.tflite", 1_649_148_428, "11fe237a62835233398ae481b8d57a34e1268bb92548e76099a0b7bdbd182072"),
            ("prime6_2gb_main.tflite.ids", 126_944, "e8c6a7998b85b5224a38760459ef9cb23edab64297df9fdbb0803c28e0c5b340"),
            ("auxiliary.tflite", 2_792_660, "a38e79f2ccf8ce4bea6488192e83ac51ef03f3b30c7d7d8b3ad1346bb26f20c2"),
        ],
        engineReady: true)
    static let prime6SmallMinAvailable: UInt64 = 1_500_000_000, prime6SmallLiveMinPhysical: UInt64 = 5 << 30
    static let prime6Small: ReaderModel = {
        let a = prime6SmallArtifacts
        var m = ReaderModel(id: prime6SmallId, repo: a.repo, rev: a.rev, files: a.modelFiles)
        m.card = .load("prime6-2gb-v6")
        m.replacedBy = rc2Id
        m.mainFile = a.main; m.tokenizerFile = a.tokenizer
        m.generation = "v6"; m.pinned = a.complete
        m.minPhysicalBytes = ReaderGate.readAfterTranscriptionBelow; m.maxPhysicalBytes = prime6MinPhysical
        m.minAvailableBytes = prime6SmallMinAvailable; m.liveMinPhysicalBytes = prime6SmallLiveMinPhysical
        return m
    }()
    /// Prime6 v2 RC2 (Option C, `optC_phaseB_opd80`, SamplerProfile v2.1; package `optC_phaseB_opd80.litertlm` sha256
    /// 34f4607e…c2c10, not downloaded: the app runs the split files): the ONLY current summarizer (owner GO 2026-12-20,
    /// item 164), published in the `v2-rc2/` folder of the Prime6-2GB repo @ 69436ad5. Same layout, engine, embedders,
    /// RoPE/mask model and tokenizer as Prime6 (byte-identical); its own main graph, `.ids` = Prime6-2GB's.
    /// Offered on the 6 GB class of iPhone and up (a 6 GB 14 Pro Max reports 5637 MB: 5 GiB keeps the margin); the 4 GB
    /// iPhones (iPhone 13 measured 0.29-0.38 tok/s, weights paged out) get NO summarizer: no Prime6-2GB fallback.
    static let rc2Id = "prime6-v2-rc2"
    static let rc2MinPhysical: UInt64 = 5 << 30
    static let rc2Artifacts = Prime6Artifacts(
        repo: "Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT",
        rev: "69436ad573f2ac386afe648ab8ee1032c179c588",
        dir: "v2-rc2",
        files: [
            ("tokenizer.spiece", 4_689_013, "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"),
            ("embedder_quantized.tflite", 348_137_600, "ea2311b93a48e405e1fc1f130bfb48f86cc86af11816339da7e7d0271dc33f64"),
            ("per_layer_embedder_quantized.tflite", 1_421_880_640, "22d61d92b9f8dd2e7a2340130bdf06390bc6d477d79205b284fa1d4cee521ccd"),
            ("optC_phaseB_opd80_main.tflite", 1_896_874_508, "e2e6ae621017bc0e452fbbd1468087eeeb2b681de213f758e230d5c810b9d739"),
            ("optC_phaseB_opd80_main.tflite.ids", 126_944, "e8c6a7998b85b5224a38760459ef9cb23edab64297df9fdbb0803c28e0c5b340"),
            ("auxiliary.tflite", 2_792_660, "a38e79f2ccf8ce4bea6488192e83ac51ef03f3b30c7d7d8b3ad1346bb26f20c2"),
        ],
        engineReady: true)
    static let rc2: ReaderModel = {
        let a = rc2Artifacts
        var m = ReaderModel(id: rc2Id, repo: a.repo, rev: a.rev, files: a.modelFiles)
        m.card = .load("prime6-v2-rc2")
        m.mainFile = a.main; m.tokenizerFile = a.tokenizer
        m.generation = "v6"; m.pinned = a.complete
        m.minPhysicalBytes = rc2MinPhysical; m.liveMinPhysicalBytes = rc2MinPhysical
        return m
    }()
    /// Whether this phone runs a summarizer at all (RC2's RAM class).
    static func summarizerSupported(physical: UInt64) -> Bool { ReaderGate.offered(physical: physical, minPhysical: rc2MinPhysical) }
    /// Prime8 d4e placeholder (card `prime8-d4e`, `mode: brief`): unpinned until artifacts are published; never offered nor run.
    static let prime8Id = "prime8-d4e"
    static let prime8: ReaderModel = {
        var m = ReaderModel(id: prime8Id, repo: "Luigi/Prime8-d4e-LiteRT", rev: "TODO", files: [])
        m.card = .load("prime8-d4e")
        m.generation = "v8"; m.pinned = false
        return m
    }()
    /// Every notes model the app knows (offered or being migrated away from).
    static let readers: [ReaderModel] = [.e2b, .e4b, .e4bV2, .rc2, .prime6, .prime6Small]
    /// The Settings choices, in order (a replaced model is not one): (choice id, model it stands for).
    /// RC2 only (owner GO 2026-12-20): Prime6-3.5GB and Prime6-2GB are replaced by it, the Gemma readers retired;
    /// E4B-v2 (Prime4) and E2B remain in `readers` for Ask-on-Gemma.
    static let choices: [(id: String, model: ReaderModel)] = [(rc2Id, .rc2)]
    /// The choices this phone may pick: pinned, and its RAM class allows them (ReaderGate.offered, under any upper bound).
    static func offered(physical: UInt64) -> [(id: String, model: ReaderModel)] {
        choices.filter { $0.model.pinned && ReaderGate.offered(physical: physical, minPhysical: $0.model.minPhysicalBytes, maxPhysical: $0.model.maxPhysicalBytes) }
    }
    static var replacements: [String: String] { Dictionary(uniqueKeysWithValues: readers.compactMap { m in m.replacedBy.map { (m.id, $0) } }) }
    static func byId(_ id: String) -> ReaderModel { readers.first { $0.id == id } ?? .rc2 }
    /// The model Ask runs on: with `askOnV6`, the summarizer (`reader`); otherwise the Gemma meeting
    /// agent — Prime4 (`e4bV2`) on a phone that fits it AND has it installed, else `e2b`.
    static func askSpec(reader: ReaderModel, askOnV6: Bool, installed: (ReaderModel) -> Bool) -> ReaderModel {
        if askOnV6 { return reader }
        if ReaderGate.offered(physical: ProcessInfo.processInfo.physicalMemory, minPhysical: e4bMinPhysical, maxPhysical: 0),
           installed(.e4bV2) {
            return .e4bV2
        }
        return .e2b
    }
}

enum ModelStoreError: Error, CustomStringConvertible {
    case badStatus(Int), size(String), hash(String), unpinned(String)
    /// Item 247: not enough free space for what is left to download (needed includes a margin).
    case insufficientStorage(needed: Int64, free: Int64)
    var description: String {
        switch self {
        case .insufficientStorage(let n, let f): return L("storage_insufficient", SizeFormat.bytes(n), SizeFormat.bytes(f))
        case .badStatus(let c): return L("dl_error_server", c)
        case .size, .hash: return L("dl_error_corrupt")
        case .unpinned: return L("dl_error_unavailable")
        }
    }
}

actor ModelStore {
    let root: URL
    init(root: URL = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("models")) {
        self.root = root
    }
    func dir(_ m: ReaderModel) -> URL { root.appendingPathComponent(m.id) }
    /// Written next to a model's files: the pinned revision they came from (as Android's `.revision`).
    static let revisionMarker = ".revision"
    /// XNNPACK's packed-weight cache, built on the first load. Keyed by buffer index, not content.
    static let weightCache = "weights.xnnpack_cache"
    private func sizesMatch(_ m: ReaderModel) -> Bool {
        m.files.allSatisfy { (try? FileManager.default.attributesOfItem(atPath: dir(m).appendingPathComponent($0.name).path)[.size] as? Int64) == $0.size }
    }
    private func marked(_ m: ReaderModel) -> Bool {
        (try? String(contentsOf: dir(m).appendingPathComponent(Self.revisionMarker), encoding: .utf8))?
            .trimmingCharacters(in: .whitespacesAndNewlines) == m.rev
    }
    /// Every file at its pinned size AND from the pinned revision: a re-pinned fine-tune of the same
    /// architecture has the same sizes, so the size alone would keep the old weights.
    func isComplete(_ m: ReaderModel) -> Bool {
        guard m.pinned, sizesMatch(m) else { return false }
        if marked(m) { return true }
        // Files from before the marker existed: they can only come from the revision pinned then, which
        // is this one until the first re-pin ships, so stamp them once instead of re-downloading GBs.
        let stamp = dir(m).appendingPathComponent(Self.revisionMarker)
        if !FileManager.default.fileExists(atPath: stamp.path), (try? m.rev.write(to: stamp, atomically: true, encoding: .utf8)) != nil { return true }
        return false
    }

    /// Downloads what is missing; `progress` gets (bytes done, bytes total) over the files to fetch only
    /// (`DownloadPlan.progress`), not those already there or lent by an installed model.
    func download(_ m: ReaderModel, progress: @escaping @Sendable (Int64, Int64) -> Void) async throws {
        guard m.pinned else { throw ModelStoreError.unpinned(m.id) }   // placeholder artifacts: nothing to fetch or check against
        let d = dir(m), fm = FileManager.default
        try fm.createDirectory(at: d, withIntermediateDirectories: true)
        let stamp = d.appendingPathComponent(Self.revisionMarker)
        if fm.fileExists(atPath: stamp.path), !marked(m) {
            // Files from another revision: none is trusted (same sizes are likely), and the packed-weight
            // cache must be rebuilt from the new weights. An unstamped folder is a first download in
            // progress, kept so it resumes.
            for f in m.files {
                let p = d.appendingPathComponent(f.name)
                try? fm.removeItem(at: p); try? fm.removeItem(at: p.appendingPathExtension("part"))
            }
            try? fm.removeItem(at: d.appendingPathComponent(Self.weightCache))
            try? fm.removeItem(at: stamp)
        }
        // Item 247: refuse before the first byte when the volume cannot hold what is still missing (+ 300 MB margin).
        let missing = m.files.reduce(Int64(0)) { acc, f in
            let p = d.appendingPathComponent(f.name)
            if (try? fm.attributesOfItem(atPath: p.path)[.size] as? Int64) == f.size { return acc }
            let part = (try? fm.attributesOfItem(atPath: p.appendingPathExtension("part").path)[.size] as? Int64) ?? 0
            return acc + max(0, f.size - min(part, f.size))
        }
        if missing > 0, let free = try? d.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage,
           free < missing + (300 << 20) { throw ModelStoreError.insufficientStorage(needed: missing + (300 << 20), free: free) }
        let sizes = m.files.map(\.size)
        var here = m.files.map { f in
            (try? fm.attributesOfItem(atPath: d.appendingPathComponent(f.name).path)[.size] as? Int64) == f.size || lender(m, f) != nil
        }
        for (i, f) in m.files.enumerated() {
            // A lender that fails its hash check: the file is fetched after all, and counts from here on.
            if here[i], (try? fm.attributesOfItem(atPath: d.appendingPathComponent(f.name).path)[.size] as? Int64) != f.size,
               !reuse(m, f, d.appendingPathComponent(f.name)) { here[i] = false }
            let plan = here
            try await fetch(m, f) { got in
                let p = DownloadPlan.progress(sizes: sizes, here: plan, file: i, got: got)
                if p.total > 0 { progress(p.done, p.total) }
            }
            let p = DownloadPlan.progress(sizes: sizes, here: plan, file: i, got: f.size)
            if p.total > 0 { progress(p.done, p.total) }
        }
        try m.rev.write(to: stamp, atomically: true, encoding: .utf8)
    }

    /// The GPU graph's path when it is fully there.
    func gpuGraph(_ m: ReaderModel) -> String? {
        guard let g = m.gpu else { return nil }
        let p = dir(m).appendingPathComponent(g.name).path
        return (try? FileManager.default.attributesOfItem(atPath: p)[.size] as? Int64) == g.size ? p : nil
    }

    /// Downloads the GPU graph (sha256-checked) next to the CPU files; nil when the model has none.
    func downloadGpu(_ m: ReaderModel, progress: @escaping @Sendable (Int64, Int64) -> Void) async throws -> String? {
        guard let g = m.gpu else { return nil }
        try FileManager.default.createDirectory(at: dir(m), withIntermediateDirectories: true)
        try await fetch(m, g) { progress($0, g.size) }
        return gpuGraph(m)
    }

    /// One file, resumed from its `.part`, checked, then moved into place; `progress` gets its bytes so far.
    private func fetch(_ m: ReaderModel, _ f: ModelFile, progress: @escaping @Sendable (Int64) -> Void) async throws {
        let dest = dir(m).appendingPathComponent(f.name), part = dest.appendingPathExtension("part")
        if let s = try? FileManager.default.attributesOfItem(atPath: dest.path)[.size] as? Int64, s == f.size { return }
        if reuse(m, f, dest) { return }
        let have = (try? FileManager.default.attributesOfItem(atPath: part.path)[.size] as? Int64) ?? 0
        switch PartPlan.of(have: have, size: f.size) {
        case .verify:
            // Whole already (a background transfer finished while suspended): only the checks below remain.
            progress(f.size)
            if let want = f.sha256, (try? Self.sha256(part)) != want {
                try? FileManager.default.removeItem(at: part)
                try await BackgroundDownloader.shared.fetch(URLRequest(url: m.url(f)), to: part, resumeFrom: 0, onProgress: progress)
            }
        case .discard, .fresh:
            try? FileManager.default.removeItem(at: part)
            try await BackgroundDownloader.shared.fetch(URLRequest(url: m.url(f)), to: part, resumeFrom: 0, onProgress: progress)
        case .range(let from):
            do { try await BackgroundDownloader.shared.fetch(URLRequest(url: m.url(f)), to: part, resumeFrom: from, onProgress: progress) }
            catch ModelStoreError.badStatus(416) {
                try? FileManager.default.removeItem(at: part)
                try await BackgroundDownloader.shared.fetch(URLRequest(url: m.url(f)), to: part, resumeFrom: 0, onProgress: progress)
            }
        }
        guard (try FileManager.default.attributesOfItem(atPath: part.path)[.size] as? Int64) == f.size else {
            try? FileManager.default.removeItem(at: part); throw ModelStoreError.size(f.name)
        }
        if let want = f.sha256, try Self.sha256(part) != want { try? FileManager.default.removeItem(at: part); throw ModelStoreError.hash(f.name) }
        try? FileManager.default.removeItem(at: dest)
        try FileManager.default.moveItem(at: part, to: dest)
    }

    /// An installed model that has the same file (size and sha256), and that file's name there.
    private func lender(_ m: ReaderModel, _ f: ModelFile) -> (ReaderModel, ModelFile)? {
        guard let want = f.sha256 else { return nil }
        for o in ReaderModel.readers where o.id != m.id && isComplete(o) {
            if let src = o.files.first(where: { $0.sha256 == want && $0.size == f.size }) { return (o, src) }
        }
        return nil
    }

    /// The same file (size and sha256) in another installed model's folder (E4B mobile-v2 shares mobile-v1's
    /// embedders and tokenizer): hard-linked (else copied), checked, kept; false when there is none.
    private func reuse(_ m: ReaderModel, _ f: ModelFile, _ dest: URL) -> Bool {
        guard let want = f.sha256 else { return false }
        let fm = FileManager.default
        for o in ReaderModel.readers where o.id != m.id && isComplete(o) {
            guard let src = o.files.first(where: { $0.sha256 == want && $0.size == f.size }) else { continue }
            let from = dir(o).appendingPathComponent(src.name), tmp = dest.appendingPathExtension("copy")
            try? fm.removeItem(at: tmp)
            do { try fm.linkItem(at: from, to: tmp) } catch { do { try fm.copyItem(at: from, to: tmp) } catch { continue } }
            guard (try? Self.sha256(tmp)) == want else { try? fm.removeItem(at: tmp); continue }
            try? fm.removeItem(at: dest)
            if (try? fm.moveItem(at: tmp, to: dest)) != nil { StatusLog.add("reused \(f.name) from \(o.id)"); return true }
        }
        return false
    }

    static func sha256(_ url: URL) throws -> String {
        let h = try FileHandle(forReadingFrom: url); defer { try? h.close() }
        var hasher = SHA256()
        while let d = try h.read(upToCount: 1 << 20), !d.isEmpty { hasher.update(data: d) }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }
}

/// Streams a response to `file` in network-sized chunks (iterating `URLSession.bytes` is per-byte and slow).
/// Resumes with `Range` when `resumeFrom > 0` and the server answers 206; a 200 restarts the file.
final class Chunked: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private var handle: FileHandle?, got: Int64 = 0, cont: CheckedContinuation<Void, Error>?
    /// The outcome when the task ended before the continuation was handed over (cancelled before it started).
    private var early: Result<Void, Error>?
    private let lock = NSLock()
    private let file: URL, resumeFrom: Int64, onProgress: (Int64) -> Void
    private var lastReport = Date.distantPast
    private static let slow = Dev.env["VOX_DLSLOW"] != nil
    private init(file: URL, resumeFrom: Int64, onProgress: @escaping (Int64) -> Void) { self.file = file; self.resumeFrom = resumeFrom; self.onProgress = onProgress }

    static func fetch(_ req: URLRequest, to file: URL, resumeFrom: Int64, onProgress: @escaping (Int64) -> Void) async throws {
        let d = Chunked(file: file, resumeFrom: resumeFrom, onProgress: onProgress)
        let session = URLSession(configuration: .default, delegate: d, delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }
        var r = req
        if resumeFrom > 0 { r.setValue("bytes=\(resumeFrom)-", forHTTPHeaderField: "Range") }
        // Created before the cancellation handler: a task already cancelled (Cancel tapped during the podcast's HEAD
        // request) runs onCancel at once, and a dataTask asked of the invalidated session then threw an Objective-C
        // exception that aborted the app (iPhone 17e, 2026-10-16). Cancelled before resume(), it just completes with
        // NSURLErrorCancelled.
        let task = session.dataTask(with: r)
        // Cancelling the calling task stops the transfer; the partial file stays for a later resume.
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
                d.start(c)
                task.resume()
            }
        } onCancel: { task.cancel(); session.invalidateAndCancel() }
    }

    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive resp: URLResponse, completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        guard code == 200 || code == 206 else { finish(ModelStoreError.badStatus(code)); completionHandler(.cancel); return }
        do {
            if code == 200 || !FileManager.default.fileExists(atPath: file.path) { FileManager.default.createFile(atPath: file.path, contents: nil); got = 0 }
            else { got = resumeFrom }
            handle = try FileHandle(forWritingTo: file)
            if code == 206 { try handle?.seekToEnd() }
            completionHandler(.allow)
        } catch { finish(error); completionHandler(.cancel) }
    }
    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        do { try handle?.write(contentsOf: data) } catch { finish(error); dataTask.cancel(); return }
        if Self.slow { usleep(useconds_t(min(data.count * 6, 900_000))) }   // DEV VOX_DLSLOW: a slow network, so a download outlasts the background grace
        got += Int64(data.count)
        if Date().timeIntervalSince(lastReport) > 0.5 { lastReport = Date(); onProgress(got) }
    }
    func urlSession(_ s: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) { onProgress(got); finish(error) }
    private func start(_ c: CheckedContinuation<Void, Error>) {
        lock.lock()
        if let r = early { early = nil; lock.unlock(); c.resume(with: r) } else { cont = c; lock.unlock() }
    }
    private func finish(_ error: Error?) {
        try? handle?.close(); handle = nil
        let r: Result<Void, Error> = error.map { .failure($0) } ?? .success(())
        lock.lock()
        guard let c = cont else { if early == nil { early = r }; lock.unlock(); return }
        cont = nil; lock.unlock()
        c.resume(with: r)
    }
}

/// Downloads (podcast episodes, models) that survive iOS suspending the app. A transfer runs on a plain foreground
/// session: with the screen locked or another app in front, iOS suspends the app (after the background grace asked
/// for here) and the connection dies, which used to end as "download failed". Now a transient failure (network
/// error, suspension, a server 5xx) PAUSES the download: it waits, keeps its `.part`, and resumes with a Range
/// request as soon as the app is back in front and online (or the user taps Resume). Only the user's Cancel or a
/// permanent error (404, too large, checksum, disk full) ends it.
@MainActor final class DownloadResumer: ObservableObject {
    static let shared = DownloadResumer()
    /// Downloads waiting to resume.
    @Published private(set) var paused = 0
    private var waiters: [CheckedContinuation<Void, Never>] = []
    private let monitor = NWPathMonitor()
    private var online = true
    private init() {
        monitor.pathUpdateHandler = { path in
            let up = path.status == .satisfied
            Task { @MainActor in let r = DownloadResumer.shared, was = r.online; r.online = up; if up && !was { r.kick() } }
        }
        monitor.start(queue: DispatchQueue(label: "downloads.net"))
        NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { _ in
            Task { @MainActor in DownloadResumer.shared.kick() }
        }
    }
    /// Every paused download tries again now (app back in front, network back, Resume, or a Cancel to observe).
    func kick() { let w = waiters; waiters = []; w.forEach { $0.resume() } }

    private func wait(after sec: Double) async {
        paused += 1; defer { paused -= 1 }
        await withCheckedContinuation { (c: CheckedContinuation<Void, Never>) in
            waiters.append(c)
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: UInt64(sec * 1e9))
                if UIApplication.shared.applicationState == .active && self.online { self.kick() }
            }
        }
    }

    /// Waits like a paused download (a kick, or `seconds` while in front and online): the podcast disk-full wait.
    func waitKick(seconds: Double) async { await wait(after: seconds) }

    /// Runs `attempt` until it succeeds, pausing on transient failures (`onPause(true)`, then `false` when it
    /// ends; that it goes on is known by its bytes: `SharedDownloads`). Throws only for a cancel of the calling task or a permanent error.
    func run(_ name: String, onPause: @escaping @MainActor (Bool) -> Void, _ attempt: @escaping @Sendable () async throws -> Void) async throws {
        var n = 0
        while true {
            let grace = BackgroundGrace(name)
            do { try await attempt(); grace.end(); onPause(false); return }
            catch {
                grace.end()
                if Task.isCancelled { onPause(false); throw CancellationError() }
                guard Self.transient(error) else { onPause(false); throw error }
                n += 1
                StatusLog.add("download \(name) paused (\(n)): \(error)")
                onPause(true)
                await wait(after: min(60, 2 * pow(2, Double(min(n, 5) - 1))))
                if Task.isCancelled { onPause(false); throw CancellationError() }
                StatusLog.add("download \(name) resumes")
            }
        }
    }

    /// A failure that waiting can fix: the network, a suspension, a busy server.
    nonisolated static func transient(_ e: Error) -> Bool {
        if e is CancellationError { return false }
        if let s = e as? ModelStoreError { if case .badStatus(let c) = s { return c >= 500 || c == 408 || c == 429 }; return false }
        let n = e as NSError
        if n.domain == NSURLErrorDomain {
            return ![NSURLErrorUnsupportedURL, NSURLErrorBadURL, NSURLErrorDataLengthExceedsMaximum, NSURLErrorFileDoesNotExist,
                     NSURLErrorNoPermissionsToReadFile, NSURLErrorCannotCreateFile, NSURLErrorCannotWriteToFile].contains(n.code)
        }
        if n.domain == NSPOSIXErrorDomain { return n.code != Int(ENOSPC) }
        return false
    }
}

/// The few seconds iOS grants a backgrounded app to finish what it was doing: asked for around each transfer, so a
/// short download completes and a long one gets its `.part` written up to the suspension.
@MainActor final class BackgroundGrace {
    private var id = UIBackgroundTaskIdentifier.invalid
    /// iOS took the time back before `end()`: the app was about to be suspended in the middle of the work.
    private(set) var expired = false
    init(_ name: String, onExpiry: @escaping @MainActor () -> Void = {}) {
        id = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self] in MainActor.assumeIsolated { self?.expired = true; onExpiry(); self?.end() } }   // called on the main thread
    }
    func end() { if id != .invalid { UIApplication.shared.endBackgroundTask(id); id = .invalid } }
}
