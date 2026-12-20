package studio.primeminutes.core.llm

import java.io.Closeable
import kotlin.concurrent.withLock

/**
 * The mobile meeting reader's engine: the forked LiteRT-LM CPU engine (`cpp/mfa/`) running Google's
 * Gemma-4 mobile graphs (E2B, E4B) with the attention fused into one int8 op. It takes token ids
 * (see [SpTokenizer]) and reuses the longest prefix of each prompt that is already in its KV cache,
 * so callers resend the whole prompt every time and only its new tail is computed
 * (voxsumdroid-integration.md §13.3).
 *
 * One instance per loaded model. Not thread-safe: call [generate] from one thread; [cancel] may be
 * called from any thread. Engines of one process compute one at a time ([MfaCompute]).
 */
class MfaEngine private constructor(@Volatile private var handle: Long) : Closeable {

    /** Calls share it, [close] takes it alone: a call from a reader thread still queued when the
     *  model is closed must never reach the freed native engine (seen as a SIGSEGV in context()). */
    private val lock = java.util.concurrent.locks.ReentrantReadWriteLock()

    /** The context length the graph was loaded with (tokens). */
    val context: Int get() = lock.readLock().withLock { if (handle == 0L) 0 else nativeContext(handle) }

    /** What the last [generate] call did. [rewound]: the SWA guard refused a backward edit and the
     *  prompt was prefilled from 0 ([setSwaGuard]). */
    data class Stats(val prefilled: Int, val reused: Int, val generated: Int, val prefillSec: Double, val decodeSec: Double,
                     val rewound: Boolean = false, val ctl: CtlInfo? = null)

    var lastStats: Stats? = null
        private set

    fun interface TokenCallback { fun onToken(id: Int): Boolean }

    /**
     * Prefill [ids] (which must start with `<bos>`) and generate up to [maxNew] tokens; 0 only
     * prefills (feed the transcript as it arrives). [onToken] returns false to stop.
     */
    fun generate(
        ids: IntArray, maxNew: Int, temp: Float, topK: Int, topP: Float, seed: Int,
        onToken: TokenCallback? = null,
    ): IntArray {
        lock.readLock().withLock {
            check(handle != 0L) { "engine closed" }
            val st = DoubleArray(5)
            val out = MfaCompute.run { nativeGenerate(handle, ids, maxNew, temp, topK, topP, seed, onToken, st) }
            lastStats = Stats(st[0].toInt(), st[1].toInt(), st[2].toInt(), st[3], st[4])
            return out
        }
    }

    /**
     * [generate] with the engine's full sampler ([NativeSampler]: repeat penalty, DRY, logit bias, and
     * the EOS ban that holds until [setBan] (false) — call it from [onToken] once the reply is long
     * enough).
     */
    fun generate(ids: IntArray, maxNew: Int, sampler: NativeSampler, onToken: TokenCallback? = null): IntArray {
        lock.readLock().withLock {
            check(handle != 0L) { "engine closed" }
            val st = DoubleArray(13)
            val out = MfaCompute.run {
                nativeGenerateEx(handle, ids, maxNew, sampler.f, sampler.i, sampler.breakers, sampler.biasIds, sampler.biasValues,
                    sampler.banIds, null, onToken, st)
            }
            val ctl = if (sampler.features != 0 || sampler.minProse != 0)
                CtlInfo(st[6].toInt(), st[7].toInt(), st[8].toInt(), st[9].toInt(), st[10].toInt(), st[11], st[12].toInt()) else null
            lastStats = Stats(st[0].toInt(), st[1].toInt(), st[2].toInt(), st[3], st[4], st[5] != 0.0, ctl)
            return out
        }
    }

    private var tablesKey: Int? = null

    /**
     * The tokenizer's token texts and the profile's divider ids: the tables of the SamplerProfile v2.1 controls (a
     * call asking for them needs these). Built once per tokenizer / divider list (~0.3 s, a few MB).
     */
    fun setTokenTables(tok: SpTokenizer, dividerIds: List<Int>, stopIds: Set<Int>) {
        val key = 31 * System.identityHashCode(tok) + dividerIds.hashCode() * 17 + stopIds.hashCode()
        if (tablesKey == key) return
        val (blob, offsets) = tok.tokenTexts()
        lock.readLock().withLock {
            check(handle != 0L) { "engine closed" }
            nativeSetTokenTables(handle, blob, offsets, nativeVocab(handle), stopIds.sorted().toIntArray(), dividerIds.toIntArray())
        }
        tablesKey = key
    }

    /** Diagnostic (Rc2ParityTest): teacher-force the next [generate] with [ids] (the draws are recorded, not used). */
    fun setForced(ids: IntArray) { lock.readLock().withLock { if (handle != 0L) nativeSetForced(handle, ids) } }

    /** Gate A (replay.h): serve the recorded logits of the part in [dir] (req_NNN.bin) instead of running the model; "" = the model again. */
    fun setReplay(dir: String) { lock.readLock().withLock { if (handle != 0L) nativeSetReplay(handle, dir) } }
    /** Gate B (logit_rec.h): write the raw logits of every step of the next requests to [dir]/req_NNN.rph; "" = off. */
    fun setRecord(dir: String) { lock.readLock().withLock { if (handle != 0L) nativeSetRecord(handle, dir) } }
    /** Gate A: the replay's log so far (prompt / step mismatches, summary). */
    fun replayReport(): String = lock.readLock().withLock { if (handle != 0L) nativeReplayReport(handle) else "" }

    /** Diagnostic: exempt, script ban, kana, dividers, lead runs (- * _ x ge1..3), token-text hash of the v2.1 tables (empty before they are set). */
    fun tableStats(): LongArray = lock.readLock().withLock { if (handle != 0L) nativeTableStats(handle) else LongArray(0) }

    /** The steps of the last forced [generate] where the draw differed: (step, sampled, forced, processed-logit gap) x n. */
    fun forcedMisses(): FloatArray = lock.readLock().withLock { if (handle != 0L) nativeForcedMisses(handle) else FloatArray(0) }
    /** Diagnostic: per forced step 6 floats (raw top-1 id, raw top-1, raw forced, processed best id, processed best, processed forced). */
    fun forcedTrace(): FloatArray = lock.readLock().withLock { if (handle != 0L) nativeForcedTrace(handle) else FloatArray(0) }

    /** Lift (false) or set the EOS ban of the running [generate]; callable from its token callback. */
    fun setBan(on: Boolean) { lock.readLock().withLock { if (handle != 0L) nativeSetBan(handle, on) } }

    /** The per-step EOS boost of the running [generate] (added to the stop ids' logits from the next step; a
     *  pluggable app-side guard such as [studio.primeminutes.core.reader.BriefGuard]); reset to 0 by every generate. */
    fun setEosBoost(b: Float) { lock.readLock().withLock { if (handle != 0L) nativeSetEosBoost(handle, b) } }

    /** > 0: the graph's sliding-window layers are a ring of this many positions; a request editing the
     *  cache behind its frontier is then prefilled again from 0 instead of corrupting it. */
    fun setSwaGuard(window: Int) { lock.readLock().withLock { if (handle != 0L) nativeSetSwaGuard(handle, window) } }

    /** SWA ring snapshots the split graph keeps for prefix forks (the title call after the minutes), clamped
     *  0..16 natively; overrides the `MFA_SWA_SNAPS` environment fallback. From the model card. */
    fun setSwaSnapshots(n: Int) { lock.readLock().withLock { if (handle != 0L) nativeSetSwaSnapshots(handle, n.coerceIn(0, 16)) } }

    /** Forget the cache (the next request prefills from 0) and zero the per-token KV scales. */
    fun reset() { lock.readLock().withLock { if (handle != 0L) MfaCompute.run { nativeReset(handle) } } }

    /** The graph carries per-token int8 KV scales (v6 exports, integration note §11). */
    val perTokenKv: Boolean get() = lock.readLock().withLock { handle != 0L && nativePerTokenKv(handle) }

    /**
     * Teacher-forced agreement: prefill [ids], feed [forced] token by token and count the steps where
     * the greedy choice is the next forced token. Against the CPU's greedy reply it tells a backend
     * that computes right (near [forced].size) from one that only produces tokens (near 0).
     */
    fun agree(ids: IntArray, forced: IntArray): Int = lock.readLock().withLock {
        check(handle != 0L) { "engine closed" }
        MfaCompute.run { nativeAgree(handle, ids, forced) }
    }

    fun cancel() { lock.readLock().withLock { if (handle != 0L) nativeCancel(handle) } }

    /** Waits for a running [generate] (cancel it first to make that quick). */
    override fun close() {
        lock.writeLock().withLock { if (handle != 0L) { nativeFree(handle); handle = 0L } }
    }

    companion object {
        init { System.loadLibrary("primeminutes-mfa") }

        /** `<bos>`: the engine does not add it (unlike LiteRT-LM), so every prompt starts with it.
         *  Generation stops at the [load]ed stop ids (the model's [studio.primeminutes.core.models.ChatTemplate.stopIds]). */
        const val BOS = 2

        /**
         * Load the model in [dir] (the `mfa/` folder of the HF repo). [weightCache] is built on the
         * first load (~0.8 GB for E2B, 2.2 GB for E4B) — do that once after the download, before any
         * recording, with nothing else loaded (§13.2). [backend]: 0 CPU, 1 GPU, 2 NPU (see
         * [studio.primeminutes.core.hw.Backend]). [stopIds]: the model's end-of-reply tokens. [main]: the prefill/decode graph, the GPU variant's for
         * the GPU (the embedders of [dir] serve both). Throws IllegalStateException on failure.
         */
        fun load(dir: String, ctx: Int, threads: Int, weightCache: String, backend: Int = 0,
                 main: String = "$dir/prefill_decode_fused.tflite",
                 stopIds: Set<Int> = studio.primeminutes.core.models.LlmRegistry.ALL.first().template.stopIds): MfaEngine =
            MfaEngine(nativeLoad(dir, main, ctx, threads, weightCache, backend)).also {
                nativeSetStops(it.handle, stopIds.toIntArray())
            }

        @JvmStatic private external fun nativeLoad(dir: String, main: String, ctx: Int, threads: Int, cache: String, backend: Int): Long
        @JvmStatic private external fun nativeGenerate(
            h: Long, ids: IntArray, maxNew: Int, temp: Float, topK: Int, topP: Float, seed: Int,
            cb: TokenCallback?, stats: DoubleArray,
        ): IntArray
        @JvmStatic private external fun nativeGenerateEx(
            h: Long, ids: IntArray, maxNew: Int, f: FloatArray, i: IntArray, breakers: IntArray?, biasIds: IntArray?,
            biasVals: FloatArray?, ban: IntArray?, historySeed: IntArray?, cb: TokenCallback?, stats: DoubleArray,
        ): IntArray
        @JvmStatic private external fun nativeSetTokenTables(h: Long, blob: ByteArray, offsets: IntArray, vocab: Int, stops: IntArray, dividers: IntArray)
        @JvmStatic private external fun nativeVocab(h: Long): Int
        @JvmStatic private external fun nativeSetForced(h: Long, ids: IntArray)
        @JvmStatic private external fun nativeSetReplay(h: Long, dir: String)
        @JvmStatic private external fun nativeReplayReport(h: Long): String
        @JvmStatic private external fun nativeSetRecord(h: Long, dir: String)
        @JvmStatic private external fun nativeForcedMisses(h: Long): FloatArray
        @JvmStatic private external fun nativeForcedTrace(h: Long): FloatArray
        @JvmStatic private external fun nativeTableStats(h: Long): LongArray
        @JvmStatic private external fun nativeSetBan(h: Long, on: Boolean)
        @JvmStatic private external fun nativeSetEosBoost(h: Long, b: Float)
        @JvmStatic private external fun nativeSetSwaGuard(h: Long, window: Int)
        @JvmStatic private external fun nativeSetSwaSnapshots(h: Long, n: Int)
        @JvmStatic private external fun nativeReset(h: Long)
        @JvmStatic private external fun nativePerTokenKv(h: Long): Boolean
        @JvmStatic private external fun nativeAgree(h: Long, ids: IntArray, forced: IntArray): Int
        @JvmStatic private external fun nativeSetStops(h: Long, stops: IntArray)
        @JvmStatic private external fun nativeCancel(h: Long)
        @JvmStatic private external fun nativeFree(h: Long)
        @JvmStatic private external fun nativeContext(h: Long): Int
    }
}

/**
 * Process-wide: one [MfaEngine] computes at a time. Two engines can be loaded together (the reader
 * worker's and Ask's: Ask is refused while a job runs, but a job starting during Ask's prefill
 * loads the reader next to it), and the native fused-attention op shares its scratch buffers
 * (host: SIGSEGV or wrong replies with two engines on two threads, docs/quality-eval-2026-10.md).
 * The op locks itself too; this lock also keeps two engines from splitting the CPU between them.
 * Fair: a waiting engine runs next. Kept apart from [MfaEngine] so it is testable without the
 * native library.
 */
internal object MfaCompute {
    private val lock = java.util.concurrent.locks.ReentrantLock(true)

    fun <T> run(block: () -> T): T = lock.withLock(block)
}

/** The Gemma-4 SentencePiece tokenizer (`Section1_SP_Tokenizer.spiece`). It parses the chat
 *  template's special tokens itself (`<|turn>` = 105, `<turn|>` = 106); `<bos>` is not added. */
class SpTokenizer private constructor(@Volatile private var handle: Long) : Closeable {

    private val lock = java.util.concurrent.locks.ReentrantReadWriteLock()   // see MfaEngine.lock

    /** Empty once closed. */
    fun encode(text: String): IntArray = lock.readLock().withLock { if (handle == 0L) IntArray(0) else nativeEncode(handle, text) }

    /** Decoded text; a reply cut mid-character ends with U+FFFD, which a later call completes. */
    /** Ids whose piece contains any of [chars] (DRY sequence breakers); computed once per tokenizer. */
    fun idsContaining(chars: String): IntArray = lock.readLock().withLock {
        if (handle == 0L) IntArray(0) else breakerCache.getOrPut(chars) { nativeIdsContaining(handle, chars) }
    }
    private val breakerCache = java.util.concurrent.ConcurrentHashMap<String, IntArray>()

    /** Ids whose piece contains the substring [sub] (the DRY breaker `##` of SamplerProfile v2.1). */
    fun idsContainingText(sub: String): IntArray = lock.readLock().withLock {
        if (handle == 0L) IntArray(0) else breakerCache.getOrPut("\u0000$sub") { nativeIdsContainingText(handle, sub) }
    }

    /** The text of every id as the HF tokenizer's `decode([id])` gives it (`▁` a space, byte pieces below 0x80 their
     *  character, the others U+FFFD): the concatenated UTF-8 bytes and size + 1 offsets. */
    fun tokenTexts(): Pair<ByteArray, IntArray> = lock.readLock().withLock {
        if (handle == 0L) return@withLock ByteArray(0) to IntArray(1)
        val offsets = IntArray(nativePieceCount(handle) + 1)
        nativeTokenTexts(handle, offsets) to offsets
    }

    fun decode(ids: IntArray): String = lock.readLock().withLock {
        if (handle == 0L) "" else String(nativeDecode(handle, ids), Charsets.UTF_8)
    }

    override fun close() {
        lock.writeLock().withLock { if (handle != 0L) { nativeFree(handle); handle = 0L } }
    }

    companion object {
        init { System.loadLibrary("primeminutes-mfa") }

        fun load(path: String): SpTokenizer = SpTokenizer(nativeLoad(path))

        @JvmStatic private external fun nativeLoad(path: String): Long
        @JvmStatic private external fun nativeEncode(h: Long, text: String): IntArray
        @JvmStatic private external fun nativeDecode(h: Long, ids: IntArray): ByteArray
        @JvmStatic private external fun nativeIdsContaining(h: Long, chars: String): IntArray
        @JvmStatic private external fun nativeIdsContainingText(h: Long, sub: String): IntArray
        @JvmStatic private external fun nativeTokenTexts(h: Long, offsets: IntArray): ByteArray
        @JvmStatic private external fun nativePieceCount(h: Long): Int
        @JvmStatic private external fun nativeFree(h: Long)
    }
}
