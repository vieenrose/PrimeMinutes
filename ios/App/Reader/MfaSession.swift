import os
import Foundation

#if VOX_REAL_READER   // needs LiteRT: CLiteRTLM (device) or the x86_64 libLiteRt.so built by native/litert_x86_sim (Intel simulator)

/// The Gemma-4 SentencePiece tokenizer (`Section1_SP_Tokenizer.spiece`). It parses the chat
/// template's special tokens itself (`<|turn>` = 105, `<turn|>` = 106); `<bos>` is not added.
final class SpTokenizer {
    private let h: OpaquePointer
    init(path: String) throws {
        var err = [CChar](repeating: 0, count: 512)
        guard let p = mfa_tok_load(path, &err, 512) else { throw ReaderError(description: String(cString: err)) }
        h = p
    }
    deinit { mfa_tok_free(h) }

    func encode(_ text: String) -> [Int] {
        var out: UnsafeMutablePointer<Int32>?
        let n = Int(mfa_tok_encode(h, text, &out))
        defer { mfa_ids_free(out) }
        return (0..<n).map { Int(out![$0]) }
    }
    /// Ids whose piece contains any character of `chars` (DRY sequence breakers, lt_server.py BRK); cached per string.
    func idsContaining(_ chars: String) -> [Int] {
        breakerLock.lock(); defer { breakerLock.unlock() }
        if let c = breakerCache[chars] { return c }
        var out: UnsafeMutablePointer<Int32>?
        let n = Int(mfa_tok_ids_containing(h, chars, &out))
        defer { mfa_ids_free(out) }
        let ids = (0..<n).map { Int(out![$0]) }
        breakerCache[chars] = ids
        return ids
    }
    /// Ids whose piece contains the substring `sub` (the DRY breaker `##`, lt_server_v2_1.py BRK2); cached.
    func idsContainingText(_ sub: String) -> [Int] {
        breakerLock.lock(); defer { breakerLock.unlock() }
        if let c = textCache[sub] { return c }
        var out: UnsafeMutablePointer<Int32>?
        let n = Int(mfa_tok_ids_containing_text(h, sub, &out))
        defer { mfa_ids_free(out) }
        let ids = (0..<n).map { Int(out![$0]) }
        textCache[sub] = ids
        return ids
    }
    private var textCache: [String: [Int]] = [:]
    /// The text of every id as HF `decode([id])` gives it (the v2.1 token tables): a UTF-8 blob and vocab+1 offsets.
    func tokenTexts() -> (blob: [UInt8], offsets: [Int32]) {
        var off: UnsafeMutablePointer<Int32>?
        var nbytes: Int32 = 0
        guard let p = mfa_tok_token_texts(h, &off, &nbytes) else { return ([], []) }
        defer { free(p); mfa_ids_free(off) }
        let n = Int(mfa_tok_piece_count(h))
        return (Array(UnsafeBufferPointer(start: UnsafeRawPointer(p).assumingMemoryBound(to: UInt8.self), count: Int(nbytes))),
                (0...n).map { off![$0] })
    }
    private var breakerCache: [String: [Int]] = [:]
    private let breakerLock = NSLock()
    /// A reply cut mid-character ends with U+FFFD, which a later call completes.
    func decode(_ ids: [Int]) -> String {
        let a = ids.map { Int32($0) }
        var n: Int32 = 0
        guard let p = mfa_tok_decode(h, a, Int32(a.count), &n) else { return "" }
        defer { free(p) }
        return String(decoding: UnsafeBufferPointer(start: UnsafeRawPointer(p).assumingMemoryBound(to: UInt8.self), count: Int(n)), as: UTF8.self)
    }
}

/// The forked LiteRT-LM CPU engine (cpp/mfa) running Google's Gemma-4 mobile graphs. Takes token
/// ids and reuses the longest prefix of each prompt already in its KV cache.
final class MfaEngine {
    private var h: OpaquePointer?
    static let bos = 2

    /// `dir` = the folder with the three `.tflite` files; `weightCache` is built on first load (CPU).
    /// `gpuGraph`: run on the GPU (ML Drift Metal) with this prefill/decode graph instead.
    /// `stopIds`: the model's end-of-reply tokens (its `ChatTemplate.stopIds`).
    init(dir: String, ctx: Int, threads: Int, weightCache: String, gpuGraph: String? = nil, stopIds: Set<Int> = ModelCard.default.template.stopIds,
         main: String = "prefill_decode_fused.tflite") throws {
        var err = [CChar](repeating: 0, count: 1024)
        guard let p = mfa_load(dir, gpuGraph ?? dir + "/" + main, Int32(ctx), Int32(threads),
                               gpuGraph == nil ? weightCache : "", gpuGraph == nil ? 0 : 1, &err, 1024)
        else { throw ReaderError(description: "mobile reader load failed: " + String(cString: err)) }
        h = p; onGpu = gpuGraph != nil
        let stops = stopIds.map { Int32($0) }
        stops.withUnsafeBufferPointer { mfa_set_stops(p, $0.baseAddress, Int32($0.count)) }
    }
    deinit { mfa_free(h) }

    var context: Int { h.map { Int(mfa_context($0)) } ?? 0 }
    /// Loaded on the GPU (ML Drift Metal) rather than the CPU.
    let onGpu: Bool
    /// The last `generate`: prefilled, reused, generated, prefill_s, decode_s.
    private(set) var lastStats = [Double](repeating: 0, count: 5)
    /// What the v2.1 controller did in the last `generateEx` (nil without the controls).
    private(set) var lastCtl: CtlInfo?
    private var tablesKey: Int?

    /// The tokenizer's token texts and the profile's divider ids: the tables of the SamplerProfile v2.1 controls (a call asking for
    /// them needs these). Built once per tokenizer / divider list (~0.3 s, a few MB).
    func setTokenTables(_ tok: SpTokenizer, dividerIds: [Int], stopIds: Set<Int>) {
        guard let h else { return }
        var hasher = Hasher()
        hasher.combine(ObjectIdentifier(tok)); hasher.combine(dividerIds); hasher.combine(stopIds.sorted())
        let key = hasher.finalize()
        if tablesKey == key { return }
        let (blob, offsets) = tok.tokenTexts()
        guard !blob.isEmpty else { return }
        let stops = stopIds.sorted().map { Int32($0) }, dv = dividerIds.map { Int32($0) }
        blob.withUnsafeBufferPointer { bp in
            bp.baseAddress!.withMemoryRebound(to: CChar.self, capacity: bp.count) { b in
                mfa_set_token_tables(h, b, offsets, Int32(offsets.count - 1), stops, Int32(stops.count), dv, Int32(dv.count))
            }
        }
        tablesKey = key
    }

    /// Teacher-forced agreement with `forced` (another backend's greedy reply to `ids`): how many
    /// steps pick the next forced token. Near `forced.count` computes right, near 0 does not.
    func agree(_ ids: [Int], forced: [Int]) throws -> Int {
        guard let h else { throw ReaderError(description: "engine closed") }
        var err = [CChar](repeating: 0, count: 512)
        let r = MfaCompute.run { mfa_agree(h, ids.map { Int32($0) }, Int32(ids.count), forced.map { Int32($0) }, Int32(forced.count), &err, 512) }
        if r < 0 { throw ReaderError(description: String(cString: err)) }
        return Int(r)
    }
    func cancel() { if let h { mfa_cancel(h) } }
    /// Forget the KV cache and zero the per-token scale state: the next request prefills from position 0 (a one-pass
    /// part boundary).
    func reset() throws {
        guard let h else { return }
        var err = [CChar](repeating: 0, count: 512)
        if MfaCompute.run({ mfa_reset(h, &err, 512) }) < 0 { throw ReaderError(description: String(cString: err)) }
    }
    /// > 0: a request that would rewrite cached positions behind the frontier re-prefills from 0 (sliding-window ring
    /// of this many positions); 0 = off.
    func setSwaGuard(_ window: Int) { if let h { mfa_set_swa_guard(h, Int32(window)) } }
    /// SWA ring snapshots the split graph keeps for prefix forks (title after minutes), clamped 0..16; overrides MFA_SWA_SNAPS.
    func setSwaSnapshots(_ n: Int) { if let h { mfa_set_swa_snapshots(h, Int32(min(16, max(0, n)))) } }
    /// Diagnostics of the on-device parity run (Rc2Parity): teacher-force the next `generateEx` with `ids`; the steps where the draw
    /// differed: (step, sampled, forced, processed-logit gap).
    func setForced(_ ids: [Int]) { if let h { let a = ids.map { Int32($0) }; mfa_set_forced(h, a, Int32(a.count)) } }
    /// Gate A (Rc2Parity): serve the recorded reference logits of `dir` instead of running the model ("" = back to the model).
    func setReplay(_ dir: String) { if let h { mfa_set_replay(h, dir) } }
    /// Gate B (Rc2Parity): write the raw logits of every step of the next requests to `dir`/req_NNN.rph ("" = off).
    func setRecord(_ dir: String) { if let h { mfa_set_record(h, dir) } }
    func replayReport() -> String {
        guard let h else { return "" }
        var buf = [CChar](repeating: 0, count: 8192)
        _ = mfa_replay_report(h, &buf, Int32(buf.count))
        return String(cString: buf)
    }
    func forcedMisses() -> [(step: Int, sampled: Int, forced: Int, gap: Float)] {
        guard let h else { return [] }
        var buf = [Float](repeating: 0, count: 4 * 4096)
        let n = Int(mfa_forced_misses(h, &buf, Int32(buf.count)))
        return (0..<min(n, 4096)).map { (Int(buf[4 * $0]), Int(buf[4 * $0 + 1]), Int(buf[4 * $0 + 2]), buf[4 * $0 + 3]) }
    }
    /// Sizes of the v2.1 tables and the token-text hash (empty before `setTokenTables`).
    func tableStats() -> [Int64] {
        guard let h else { return [] }
        var buf = [Int64](repeating: 0, count: 32)
        let n = Int(mfa_table_stats(h, &buf, 32))
        return Array(buf.prefix(n))
    }

    /// The min-length ban of the running `generateEx` (off: the model may end its turn).
    func setBan(_ on: Bool) { if let h { mfa_set_ban(h, on ? 1 : 0) } }
    /// Per-step EOS boost of the running `generateEx` (pluggable brief guard).
    func setEosBoost(_ b: Float) { if let h { mfa_set_eos_boost(h, b) } }
    /// The graph keeps per-token int8 KV scales (v6 exports).
    var perTokenKv: Bool { h.map { mfa_per_token_kv($0) != 0 } ?? false }

    /// `generate` with the card's whole sampler profile (repeat penalty, DRY, logit bias) and the min-length ban on
    /// `banIds` (on from the start until `setBan(false)`). `breakers`: DRY sequence-breaker ids; `historySeed`: tokens
    /// the penalties count as history before the reply's.
    func generateEx(_ ids: [Int], maxNew: Int, sampler p: ModelCard.Sampler, breakers: [Int], banIds: [Int], historySeed: [Int] = [],
                    seed: UInt32, v21Features: Int32 = 0, minProse: Int32 = 0, tStart: Int32 = 0, tEnd: Int32 = 0, onToken: (Int) -> Bool = { _ in true }) throws -> [Int] {
        guard let h else { throw ReaderError(description: "engine closed") }
        let a = ids.map { Int32($0) }, br = breakers.map { Int32($0) }, ban = banIds.map { Int32($0) }, hs = historySeed.map { Int32($0) }
        let bias = p.logitBias.sorted { $0.key < $1.key }, bi = bias.map { Int32($0.key) }, bv = bias.map(\.value)
        var err = [CChar](repeating: 0, count: 512)
        var out: UnsafeMutablePointer<Int32>?
        var stats = [Double](repeating: 0, count: 13)
        typealias CB = (Int) -> Bool
        let n: Int32 = MfaCompute.run { withoutActuallyEscaping(onToken) { cb in
            var box = cb
            return br.withUnsafeBufferPointer { brp in ban.withUnsafeBufferPointer { banp in hs.withUnsafeBufferPointer { hsp in
                bi.withUnsafeBufferPointer { bip in bv.withUnsafeBufferPointer { bvp in
                    var s = mfa_sampler()
                    mfa_sampler_default(&s)
                    s.temp = p.temp; s.top_k = Int32(p.topK); s.top_p = p.topP
                    s.repeat_penalty = p.repeatPenalty; s.repeat_last_n = Int32(p.repeatLastN)
                    s.dry_multiplier = p.dryMultiplier; s.dry_base = p.dryBase; s.dry_allowed_length = Int32(p.dryAllowedLength); s.dry_last_n = Int32(p.dryLastN)
                    s.dry_breakers = brp.baseAddress; s.n_dry_breakers = Int32(brp.count)
                    s.bias_ids = bip.baseAddress; s.bias_values = bvp.baseAddress; s.n_bias = Int32(bip.count)
                    s.ban_ids = banp.baseAddress; s.n_ban = Int32(banp.count)
                    s.history_seed = hsp.baseAddress; s.n_history_seed = Int32(hsp.count)
                    s.min_p = p.minP; s.softcap = p.softcap; s.chain = p.chain ? 1 : 0; s.history_prompt_tail = Int32(p.historyPromptTail)
                    s.v21_features = v21Features; s.min_prose_chars = minProse
                    s.t_start = tStart; s.t_end = tEnd
                    return withUnsafeMutablePointer(to: &box) { ptr in
                        mfa_generate_ex(h, a, Int32(a.count), Int32(maxNew), &s, seed,
                                        { id, user in user!.assumingMemoryBound(to: CB.self).pointee(Int(id)) ? 1 : 0 },
                                        UnsafeMutableRawPointer(ptr), &out, &stats, &err, 512)
                    }
                } }
            } } }
        } }
        guard n >= 0 else { throw ReaderError(description: String(cString: err)) }
        lastStats = Array(stats.prefix(5))
        lastCtl = (v21Features != 0 || minProse != 0) ? CtlInfo(eosMaskedSteps: Int(stats[6]), lineGuardHits: Int(stats[7]), bodyChars: Int(stats[8]), released: Int(stats[9]),
                                                             repStallChecks: Int(stats[10]), repStallMax: stats[11], anchorStallMax: Int(stats[12])) : nil
        StatusLog.add("trace mfa-ex prefilled \(Int(stats[0])) (reused \(Int(stats[1]))\(stats[5] > 0 ? ", SWA guard: re-prefilled from 0" : "")) in \(Int(stats[3])) s; generated \(Int(stats[2])) in \(Int(stats[4])) s")
        defer { mfa_ids_free(out) }
        return (0..<Int(n)).map { Int(out![$0]) }
    }

    /// Prefill `ids` (starting with `<bos>`) and generate up to `maxNew` tokens (0 = prefill only);
    /// `onToken` returns false to stop.
    func generate(_ ids: [Int], maxNew: Int, temp: Float, topK: Int, topP: Float, seed: UInt32,
                  onToken: (Int) -> Bool = { _ in true }) throws -> [Int] {
        guard let h else { throw ReaderError(description: "engine closed") }
        let a = ids.map { Int32($0) }
        var err = [CChar](repeating: 0, count: 512)
        var out: UnsafeMutablePointer<Int32>?
        var stats = [Double](repeating: 0, count: 5)
        typealias CB = (Int) -> Bool
        let n: Int32 = MfaCompute.run { withoutActuallyEscaping(onToken) { cb in
            var box = cb
            return withUnsafeMutablePointer(to: &box) { ptr in
                mfa_generate(h, a, Int32(a.count), Int32(maxNew), temp, Int32(topK), topP, seed,
                             { id, user in user!.assumingMemoryBound(to: CB.self).pointee(Int(id)) ? 1 : 0 },
                             UnsafeMutableRawPointer(ptr), &out, &stats, &err, 512)
            }
        } }
        guard n >= 0 else { throw ReaderError(description: String(cString: err)) }
        lastStats = stats
        if stats[3] + stats[4] > 5 {   // prefilled, reused, generated, prefill_s, decode_s: compute-bound or paging?
            StatusLog.add("trace mfa prefilled \(Int(stats[0])) (reused \(Int(stats[1]))) in \(Int(stats[3])) s = \(Int(stats[0] / max(stats[3], 0.1))) tok/s; generated \(Int(stats[2])) in \(Int(stats[4])) s; \(os_proc_available_memory() / 1_048_576) MB free")
        }
        defer { mfa_ids_free(out) }
        return (0..<Int(n)).map { Int(out![$0]) }
    }
}

/// The meeting reader's session on the mobile engine (port of Android `MfaSession`). The engine
/// keeps no sessions: the "conversation" is this token list — `append` prefills it (only the new
/// tail is computed), `generateContinue` resends it with a decode budget and appends the reply,
/// `reset` just forgets it.
final class MfaSession: ReaderLlm {
    private let engine: MfaEngine, tok: SpTokenizer
    private let topK: Int, topP: Float, seed: UInt32
    let template: ChatTemplate
    private var seq: [Int] = []
    /// Whether the last `generateProfiled` ended on an end-of-turn id (OnePassLlm).
    internal(set) var lastStop = false
    fileprivate var lastTokensStore: [Int] = []
    fileprivate var lastCtlStore: CtlInfo?
    /// Sticky: a stopped reading stays stopped through its remaining windows until `resume()`.
    private let cancelledLock = NSLock()
    private var cancelled = false

    init(engine: MfaEngine, tok: SpTokenizer, topK: Int = ModelCard.default.sampler.topK, topP: Float = ModelCard.default.sampler.topP, seed: UInt32 = 0, template: ChatTemplate = ModelCard.default.template) {
        self.engine = engine; self.tok = tok; self.topK = topK; self.topP = topP; self.seed = seed; self.template = template
    }

    private var isCancelled: Bool { cancelledLock.lock(); defer { cancelledLock.unlock() }; return cancelled }
    func cancel() { cancelledLock.lock(); cancelled = true; cancelledLock.unlock(); engine.cancel() }
    func resume() { cancelledLock.lock(); cancelled = false; cancelledLock.unlock() }

    func idsContaining(_ chars: String) -> Set<Int> { Set(tok.idsContaining(chars)) }
    private lazy var texts: [String] = {
        let (blob, off) = tok.tokenTexts()
        guard off.count >= 2 else { return [] }
        return (0..<(off.count - 1)).map { i in
            let lo = Int(off[i]), hi = Int(off[i + 1])
            return String(decoding: blob[lo..<hi], as: UTF8.self)
        }
    }()
    private var whereCache: [String: Set<Int>] = [:]
    func idsWhere(_ key: String, _ pred: (String) -> Bool) -> Set<Int> {
        if let cached = whereCache[key] { return cached }
        let s = Set(texts.indices.filter { pred(texts[$0]) }).subtracting(template.stopIds)
        whereCache[key] = s
        return s
    }

    func generateGuarded(maxTokens: Int, stop: String, sampler: ModelCard.Sampler, ban: Set<Int> = [], `guard` g: GenerationGuard? = nil, onToken: (String) -> Void) -> String {
        generateProfiled(maxTokens: maxTokens, stop: stop, sampler: sampler, ban: ban, seed: sampler.seed, guard: g, onToken: onToken)
    }

    func tokenize(_ text: String, special: Bool) -> [Int] {
        // SentencePiece parses the template's pieces (<|turn>, <turn|>) but not <bos>: map it here.
        guard special, text.contains(template.bos) else { return tok.encode(text) }
        var out: [Int] = []
        for (i, part) in text.components(separatedBy: template.bos).enumerated() {
            if i > 0 { out.append(template.bosId) }
            if !part.isEmpty { out += tok.encode(part) }
        }
        return out
    }

    func append(_ tokens: [Int]) -> Int {
        if isCancelled || engine.context == 0 { return -1 }
        let next = seq + tokens
        if next.count >= engine.context { return -1 }   // a refused append leaves the sequence as it was
        do { _ = try engine.generate(next, maxNew: 0, temp: 0, topK: 1, topP: 1, seed: seed) } catch { return -1 }
        if isCancelled { return -1 }
        seq = next
        return seq.count
    }

    func generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Void) -> String {
        let room = engine.context - seq.count - 1
        if room <= 0 || isCancelled { return "" }
        var gen: [Int] = [], shown = "", stopped = false
        _ = try? engine.generate(seq, maxNew: min(maxTokens, room), temp: temp, topK: topK, topP: topP, seed: seed) { [tok] id in
            gen.append(id)
            let text = tok.decode(gen)
            // Stream only complete characters: a reply cut mid-character decodes to U+FFFD.
            var stable = text; while stable.hasSuffix("\u{FFFD}") { stable.removeLast() }
            if stable.utf16.count > shown.utf16.count && stable.hasPrefix(shown) {
                onToken(String(stable.dropFirst(shown.count))); shown = stable
            }
            if !stop.isEmpty && text.contains(stop) { stopped = true; return false }
            return true
        }
        // The generated ids themselves join the sequence (re-tokenizing the text could differ and
        // break the engine's prefix reuse); an end-of-turn id is the model's, not the text's.
        let kept = gen.filter { !template.stopIds.contains($0) }
        var text = tok.decode(kept)
        if stopped, let r = text.range(of: stop) { text = String(text[..<r.upperBound]) }
        seq += kept
        return text
    }

    var seqLength: Int { seq.count }
    var context: Int { engine.context }
    /// The last generate: prefilled, reused, generated, prefill_s, decode_s.
    var lastStats: [Double] { engine.lastStats }
    func reset() { seq.removeAll() }
}

extension MfaSession: OnePassLlm {
    /// SamplerProfile v2.1 (`OptionCDecoder`, Android `MfaSession.generateControlled`): the call with the per-call controls.
    func generateControlled(maxTokens: Int, sampler p: ModelCard.Sampler, controls: DecodeControls, ban: Set<Int>, seed: Int,
                            guard g: GenerationGuard?, onToken: (String) -> Void) -> String {
        generateProfiled(maxTokens: maxTokens, stop: "", sampler: p, ban: ban, seed: seed, guard: g, controls: controls, onToken: onToken)
    }

    /// The ids of the last call (the end-of-turn id the engine stopped on included).
    var lastTokens: [Int] { lastTokensStore }
    var lastCtl: CtlInfo? { lastCtlStore }

    /// The session's reply is edited: the sequence is cut back to `keep` tokens (the prompt) and `text` is tokenized after it.
    /// The engine re-prefills only what differs (the SWA guard turns a backward edit into a full re-prefill).
    func replaceReply(keep: Int, text: String) {
        if seq.count > keep { seq.removeLast(seq.count - keep) }
        seq += tokenize(text, special: false)
    }

    func hardReset() {
        seq.removeAll()
        do { try engine.reset() } catch { StatusLog.add("trace one-pass reset failed: \(error)") }
    }

    /// Android `MfaSession.generateWith`: the card's sampler, `ban` held for the whole call, `seed` the call's,
    /// and optional per-token `guard` (brief guard).
    func generateProfiled(maxTokens: Int, sampler p: ModelCard.Sampler, ban: Set<Int>, seed: Int, onToken: (String) -> Void) -> String {
        generateProfiled(maxTokens: maxTokens, stop: "", sampler: p, ban: ban, seed: seed, guard: nil, onToken: onToken)
    }

    /// With a per-token guard (the one-pass restart guard, `RestartGuard.Online`): the engine stops when it asks.
    func generateProfiled(maxTokens: Int, sampler p: ModelCard.Sampler, ban: Set<Int>, seed: Int, guard g: GenerationGuard, onToken: (String) -> Void) -> String {
        generateProfiled(maxTokens: maxTokens, stop: "", sampler: p, ban: ban, seed: seed, guard: Optional(g), onToken: onToken)
    }

    private func generateProfiled(maxTokens: Int, stop: String, sampler p: ModelCard.Sampler, ban: Set<Int>, seed: Int, `guard` g: GenerationGuard?,
                                  controls: DecodeControls? = nil, onToken: (String) -> Void) -> String {
        lastStop = false
        let room = engine.context - seq.count - 1
        if room <= 0 || isCancelled { return "" }
        // DRY breakers: every token whose piece contains one of the breaker characters (lt_server.py BRK, as Android).
        // An entry longer than one character (`##`) matches as a substring (lt_server_v2_1.py BRK2), single characters as before.
        let breakers = p.dryBreakers.isEmpty ? [] : Array(Set(tok.idsContaining(p.dryBreakers.filter { $0.count == 1 }.joined())
            + p.dryBreakers.filter { $0.count > 1 }.flatMap { tok.idsContainingText($0) })).sorted()
        // v2.1: Kana are banned too when the whole prompt (the sequence so far) holds fewer than 3 (the reference counts `text`)
        var features: Int32 = 0, minProse: Int32 = 0
        if let v = p.v21 {
            features |= 1
            if v.scriptBan {
                features |= 2
                let kana = tok.decode(seq).unicodeScalars.reduce(0) { n, c in (0x3040...0x30ff).contains(c.value) ? n + 1 : n }
                if kana < v.kanaBanBelow { features |= 4 }
            }
            if v.lineGuard || !v.dividerIds.isEmpty { features |= 8 }
            minProse = Int32(controls?.minProseChars ?? 0)
            engine.setTokenTables(tok, dividerIds: v.dividerIds, stopIds: template.stopIds)
        }
        // History: the prompt's tail when the card names one (the engine takes history_prompt_tail), else the older
        // iOS flag; the reply's tokens follow.
        let hist = p.historyPromptTail == 0 && p.historyFromPrompt ? Array(seq.suffix(max(p.repeatLastN, p.dryLastN))) : []
        let ts = Int32(controls?.tStart ?? 0), te = Int32(controls?.tEnd ?? 0)
        var gen: [Int] = [], shown = "", acc = "", stopped = false
        let ids = (try? engine.generateEx(seq, maxNew: min(maxTokens, room), sampler: p, breakers: breakers, banIds: ban.sorted(),
                                          historySeed: hist, seed: UInt32(truncatingIfNeeded: seed), v21Features: features, minProse: minProse,
                                          tStart: te > ts ? ts : 0, tEnd: te > ts ? te : 0) { [tok, engine] id in
            gen.append(id)
            var stable = tok.decode(gen); while stable.hasSuffix("\u{FFFD}") { stable.removeLast() }
            if stable.utf16.count > shown.utf16.count && stable.hasPrefix(shown) {
                let piece = String(stable.dropFirst(shown.count))
                shown = stable
                if stop.isEmpty {
                    onToken(piece)
                } else if !stopped {
                    acc += piece
                    if let range = acc.range(of: stop) {
                        let prefix = String(acc[..<range.lowerBound])
                        if !prefix.isEmpty { onToken(prefix) }
                        acc = ""
                        stopped = true
                        return false
                    } else {
                        var hold = 0
                        let maxHold = min(acc.count, stop.count - 1)
                        if maxHold > 0 {
                            for len in stride(from: maxHold, through: 1, by: -1) {
                                if stop.hasPrefix(acc.suffix(len)) { hold = len; break }
                            }
                        }
                        let emitCount = acc.count - hold
                        if emitCount > 0 {
                            let emit = String(acc.prefix(emitCount))
                            acc.removeFirst(emitCount)
                            onToken(emit)
                        }
                    }
                }
            }
            if let g {
                let step = g.step(stable)
                engine.setEosBoost(step.eosBoost)
                if step.stop { return false }
            }
            return true
        }) ?? gen
        if g != nil { engine.setEosBoost(0) }
        if !stopped && !acc.isEmpty { onToken(acc) }
        // The engine returns the end-of-turn id it stopped on (the callback never sees it).
        lastStop = stopped || (ids.last.map { template.stopIds.contains($0) } ?? false)
        let kept = ids.filter { !template.stopIds.contains($0) }
        seq += kept
        lastTokensStore = ids
        lastCtlStore = engine.lastCtl
        var raw = tok.decode(kept)
        if !stop.isEmpty { raw = raw.components(separatedBy: stop)[0] }
        return g?.finish(raw) ?? raw
    }

}

#endif

/// Dev hook (VOX_MFABENCH): prefill / decode throughput of the mobile engine on synthetic ids, the
/// same protocol as the Android mfa_bench (warm-up 130, prefill 1024 with 129 reused, decode 64).
enum MfaBench {
    static func run(dir: String?, main: String = "prefill_decode_fused.tflite", tokenizer: String = "Section1_SP_Tokenizer.spiece") -> String {
#if VOX_REAL_READER
        guard let dir else { return "mfabench: no reader model" }
        do {
            // GPU (VOX_MFA_BACKEND=1): graph pushed to Documents/mfa-gpu.tflite; agreement with the CPU's greedy reply first.
            let gpu = ProcessInfo.processInfo.environment["VOX_MFA_BACKEND"] == "1" ? NSHomeDirectory() + "/Documents/mfa-gpu.tflite" : nil
            var agree = ""
            if gpu != nil { freopen(NSHomeDirectory() + "/Documents/mfa_stderr.txt", "w", stderr); setvbuf(stderr, nil, _IONBF, 0) }
            if let gpu {
                let tok = try SpTokenizer(path: dir + "/" + tokenizer)
                let p = [MfaEngine.bos] + Array(tok.encode("會議討論新辦公室的搬遷時程，搬家公司報價有三種，發言者傾向中間價位，並要求合約註明損壞賠償條款。下一步請整理成筆記，列出決議與待辦事項，並標註負責人與期限。").prefix(80))
                let ref = try autoreleasepool { try MfaEngine(dir: dir, ctx: 4096, threads: Prefs.effectiveThreads, weightCache: dir + "/" + ModelStore.weightCache, main: main).generate(p, maxNew: 32, temp: 0, topK: 1, topP: 1, seed: 0) }
                let t = Date()
                let g = try MfaEngine(dir: dir, ctx: 4096, threads: Prefs.effectiveThreads, weightCache: "", gpuGraph: gpu)
                let gl = Date().timeIntervalSince(t)
                let out = try g.generate(p, maxNew: 32, temp: 0, topK: 1, topP: 1, seed: 0)
                agree = String(format: " agree %d/%d first_load %.1fs ref %@ gpu %@ ", try g.agree(p, forced: ref), ref.count, gl,
                               tok.decode(ref), tok.decode(out))
            }
            let t0 = Date()
            let e = try MfaEngine(dir: dir, ctx: 4096, threads: Prefs.effectiveThreads, weightCache: dir + "/" + ModelStore.weightCache, gpuGraph: gpu, main: main)
            let load = Date().timeIntervalSince(t0)
            var ids = [MfaEngine.bos]; var x: UInt32 = 12345
            while ids.count < 1024 { x = x &* 1103515245 &+ 12345; ids.append(1000 + Int((x >> 8) % 30000)) }
            var warm = Array(ids.prefix(130)); warm[129] = 7
            _ = try e.generate(warm, maxNew: 2, temp: 0, topK: 1, topP: 1, seed: 1)
            var t = Date(); _ = try e.generate(ids, maxNew: 0, temp: 0, topK: 1, topP: 1, seed: 1)
            let pf = Date().timeIntervalSince(t)
            var n = 0; t = Date()
            let out = try e.generate(ids, maxNew: 64, temp: 0, topK: 1, topP: 1, seed: 1) { _ in n += 1; return true }
            var h: UInt32 = 2166136261; for v in out { h = (h ^ UInt32(truncatingIfNeeded: v)) &* 16777619 }
            var vi = task_vm_info_data_t(); var cnt = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<natural_t>.size)
            _ = withUnsafeMutablePointer(to: &vi) { $0.withMemoryRebound(to: integer_t.self, capacity: Int(cnt)) { task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &cnt) } }
            var ru = rusage(); getrusage(RUSAGE_SELF, &ru)
            let dc = Date().timeIntervalSince(t)
            return String(format: "mfabench threads=%d load %.2fs prefill 895 tok %.2fs = %.1f tok/s decode %d tok %.2fs = %.2f tok/s hash %08x peak_footprint %d MB maxrss %d MB backend=%@",
                          Prefs.effectiveThreads, load, pf, 895 / pf, n, dc, Double(n) / dc, h,
                          Int(vi.ledger_phys_footprint_peak >> 20), Int(ru.ru_maxrss >> 20), ProcessInfo.processInfo.environment["VOX_MFA_BACKEND"] ?? "0") + agree
        } catch { return "mfabench FAIL \(error)" }
#else
        return "mfabench: no real reader in this build"
#endif
    }
}
