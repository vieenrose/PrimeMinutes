package studio.primeminutes.core.models

/**
 * A selectable on-device summarization model.
 *
 * The shape is [ModelManager]'s revision-pinned, multi-file artifact set (the same one the ASR
 * model sets use). A GGUF is a SINGLE self-contained file — weights, tokenizer and chat template
 * all live inside it — so a GGUF spec simply has one entry in [files] and leaves
 * [weightCacheFile] / [tokenizerFile] empty. The multi-file machinery is kept rather than
 * special-cased because it is what gives us per-file sha256 verification and resumable,
 * revision-pinned downloads for free.
 */
data class LlmSpec(
    val id: String,
    val displayName: String,
    /** ModelManager subdirectory holding this model's files. */
    val dirName: String,
    /** HF `resolve/<commit>` base URL — commit-pinned, never `main`. */
    val revision: String,
    /** relative path -> (sizeBytes, sha256). Downloaded and verified file by file. */
    val files: Map<String, Pair<Long, String>>,
    /** Relative path of the model inside [dirName]. */
    val mainFile: String,
    /** Relative path of a pre-packed weight cache, or "" — GGUF needs none. llama.cpp mmaps the
     *  file, so the weights are file-backed and evictable from the start; the ~800 MiB of
     *  UNRECLAIMABLE anonymous memory XNNPACK materialised (and the pre-packed cache built to
     *  avoid it) has no analogue here. */
    val weightCacheFile: String = "",
    /** Relative path of a separate tokenizer blob, or "" — a GGUF embeds its own. */
    val tokenizerFile: String = "",
    val shortName: String = "",
    /** The context the graph is loaded with, in tokens (the mobile graphs run at 4k). */
    val maxCtx: Int,
    /** How to drive these weights (model_cards/<name>.json): chat template, sampler, the one-pass
     *  protocol and the title / Ask prompts. */
    val card: ModelCard,
    /** The model that replaces this one, or null. A replaced model is not offered any more; it stays
     *  listed so a phone that has it keeps reading with it until its successor is installed (then its
     *  files are deleted), and so meetings and notes it wrote keep their provenance. */
    val replacedBy: String? = null,
    /** Total RAM (ActivityManager totalMem) from which Settings offers this model; 0 = every phone. */
    val minRam: Long = 0L,
    /** Total RAM from which this model reads live, beside the speech engine; below it the summary is written after
     *  transcription (serialized). 0 = the app's generic live gate only. */
    val liveMinRam: Long = 0L,
    /** Model generation shown next to its name (`v4` note readers, `v6` one-pass summarizers). */
    val generation: String = "v4",
    /** True while [files] / [revision] are placeholders waiting for the maintainer's export: such a
     *  model is listed but never offered nor downloaded. */
    val pendingArtifacts: Boolean = false,
) {
    val totalBytes: Long get() = files.values.sumOf { it.first }
    /** The context for everything but the reading itself — Ask, the benchmark, backend probes: at most
     *  4k, so a 32k summarizer never makes them allocate a 32k cache, mask and attention scratch. */
    val auxCtx: Int get() = minOf(maxCtx, LlmRegistry.AUX_CTX)
    val isOnePass: Boolean get() = card.mode == ModelCard.Mode.ONE_PASS
    val template: ChatTemplate get() = card.template
    val sampler: SamplerProfile get() = card.sampler
}

/**
 * SamplerProfile v2.1 of a published `sampler_profile.json` (item 164): numeric / `[m:ss]` tokens exempt from the repeat
 * penalty, the script ban (Hangul, Cyrillic, Arabic, Thai, Devanagari; Kana too when the prompt holds fewer than
 * [kanaBanBelow] Kana), the divider ban ([dividerIds] for the whole generation, plus the line-start guard) and the dynamic
 * `<eos>` mask of the min-length rule (set per call by the one-pass lane). `sequence_breakers_contain` entries longer
 * than one character (`##`) match as substrings, single characters as before.
 */
data class V21Profile(
    val exemptRepeat: Boolean = true, val scriptBan: Boolean = true, val kanaBanBelow: Int = 3,
    val dividerIds: List<Int> = emptyList(), val lineGuard: Boolean = true,
) {
    companion object {
        const val VERSION = "v2.1"
        private fun resource(name: String) =
            checkNotNull(V21Profile::class.java.getResourceAsStream("/sampler_profile/$name")) { "no sampler profile resource $name" }
                .use { it.readBytes().toString(Charsets.UTF_8) }

        fun parse(s: org.json.JSONObject): V21Profile? {
            if (s.optString("sampler_profile_version") != VERSION) return null
            val sb = s.optJSONObject("script_ban")
            check(sb == null || listOf("hangul", "cyrillic", "arabic", "thai", "devanagari").all { sb.optBoolean(it, false) }) { "v2.1 script_ban: all five scripts are banned" }
            val db = s.optJSONObject("divider_ban")
            val ids = when (val v = db?.opt("ids")) {
                is org.json.JSONArray -> (0 until v.length()).map { v.getInt(it) }
                is String -> resource(v).split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.map { it.toInt() }
                else -> emptyList()
            }
            return V21Profile(
                exemptRepeat = true, scriptBan = sb != null, kanaBanBelow = sb?.optInt("kana_if_prompt_kana_lt", 3) ?: 0,
                dividerIds = ids, lineGuard = db?.has("line_guard") ?: false,
            )
        }
    }
}

/**
 * The reader's sampler (integration note §13.4: top-k 40, top-p 0.95, T 0.2 in the shipped card), and
 * for v6 summarizers (§12.1) the engine's repeat penalty, DRY and logit bias (cpp/mfa/sampler.h).
 * The defaults switch every extension off: a card without them samples exactly as before.
 *
 * [dryBreakers]: characters; every token whose piece contains one of them is a DRY breaker (lt_server BRK).
 * [logitBias]: token id -> additive bias (-Infinity bans). The min-length EOS ban lives in the
 * one-pass card ([ModelCard.OnePassCard.minChars]); it bans the template's stop ids.
 */
data class SamplerProfile(
    val topK: Int, val topP: Float, val temp: Float,
    val repeatPenalty: Float = 1f, val repeatLastN: Int = 0,
    val dryMultiplier: Float = 0f, val dryBase: Float = 1.75f, val dryAllowedLength: Int = 2, val dryLastN: Int = 0,
    val dryBreakers: List<String> = emptyList(),
    val logitBias: Map<Int, Float> = emptyMap(),
    /** v6 (meeting-summarizer eval/lt_server.py `chain`): min-p, the logit softcap, the chain order and the
     *  prompt tail the penalties see; seed fixed by the card (lt_server: 1). */
    val minP: Float = 0f, val softcap: Float = 0f, val chain: Boolean = false, val historyPromptTail: Int = 0,
    val seed: Int = 0,
    /** SamplerProfile v2.1 (Prime6 v2 Option C, the published `sampler_profile.json` with `sampler_profile_version`
     *  "v2.1"): the controls the engine applies on top of the chain (cpp/mfa/decode_ctl.h). Null: none. */
    val v21: V21Profile? = null,
) {
    /** Whether any engine-side extension is on (else the plain top-k/top-p/temperature path runs). */
    val extended: Boolean get() = repeatPenalty != 1f || dryMultiplier > 0f || logitBias.isNotEmpty() || chain || softcap > 0f

    companion object {
        /** The engine's v6 chain (cpp/mfa/sampler.h), as sampler_profile.json writes its `order`. */
        val CHAIN_ORDER = listOf("logit_bias", "repeat_penalty", "dry", "top_k", "top_p", "min_p", "temperature", "sample")

        /**
         * A card's `sampler` section. Also reads the published `sampler_profile.json` shape, so a card can carry it as is:
         * `temperature` (for `temp`), `logit_softcap`, `repeat_penalty: {value, last_n}`, `dry: {multiplier, base,
         * allowed_length, last_n, sequence_breakers_contain}`, `history.prompt_tail_tokens`, and `order` (must be
         * [CHAIN_ORDER]: the chain). The card's own keys win where both are given. A temperature of 0 is greedy (the
         * engine's argmax after every logit processor, sampler.cc `draw_chain` / `draw`).
         */
        fun parse(s: org.json.JSONObject): SamplerProfile {
            val rp = s.optJSONObject("repeat_penalty")
            val dry = s.optJSONObject("dry")
            val hist = s.optJSONObject("history")
            val order = s.optJSONArray("order")?.let { a -> (0 until a.length()).map { a.getString(it) } }
            check(order == null || order == CHAIN_ORDER) { "sampler order $order (supported: $CHAIN_ORDER)" }
            check(hist == null || hist.optBoolean("include_generated", true)) { "sampler history without the generated tokens" }
            fun d(key: String, up: Double?, def: Double) = if (s.has(key)) s.getDouble(key) else up ?: def
            fun i(key: String, up: Int?, def: Int) = if (s.has(key)) s.getInt(key) else up ?: def
            return SamplerProfile(
                topK = s.getInt("top_k"), topP = s.getDouble("top_p").toFloat(),
                temp = (if (s.has("temp")) s.getDouble("temp") else s.getDouble("temperature")).toFloat(),
                repeatPenalty = (if (rp != null) rp.optDouble("value", 1.0) else s.optDouble("repeat_penalty", 1.0)).toFloat(),
                repeatLastN = i("repeat_last_n", rp?.optInt("last_n", 0), 0),
                dryMultiplier = d("dry_multiplier", dry?.optDouble("multiplier", 0.0), 0.0).toFloat(),
                dryBase = d("dry_base", dry?.optDouble("base", 1.75), 1.75).toFloat(),
                dryAllowedLength = i("dry_allowed_length", dry?.optInt("allowed_length", 2), 2),
                dryLastN = i("dry_last_n", dry?.optInt("last_n", 0), 0),
                dryBreakers = (s.optJSONArray("dry_breakers") ?: dry?.optJSONArray("sequence_breakers_contain"))
                    ?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList(),
                logitBias = s.optJSONObject("logit_bias")?.let { b ->
                    b.keys().asSequence().associate { it.toInt() to (if (b.optString(it) == "-inf") Float.NEGATIVE_INFINITY else b.getDouble(it).toFloat()) }
                } ?: emptyMap(),
                minP = s.optDouble("min_p", 0.0).toFloat(),
                softcap = d("softcap", if (s.has("logit_softcap")) s.getDouble("logit_softcap") else null, 0.0).toFloat(),
                chain = s.optBoolean("chain", false) || order != null,
                historyPromptTail = i("history_prompt_tail", hist?.optInt("prompt_tail_tokens", 0), 0),
                seed = s.optInt("seed", 0),
                v21 = V21Profile.parse(s),
            )
        }
    }
}

/**
 * The on-device summarizer: the Gemma-4-E2B meeting agent (QAT, Q4_0, Apache-2.0), fine-tuned as a
 * live READING AGENT (github.com/vieenrose/meeting-summarizer): it reads a meeting window by window
 * and writes short, typed, cited notes; the minutes are those notes grouped by type
 * ([studio.primeminutes.core.reader]). The protocol lives in `system_prompt.txt`, shipped next to the
 * weights and used verbatim — the model was fine-tuned on it.
 *
 * Measured upstream (v11) on 38 held-out zh-TW meetings: coverage 0.89, 72 % of gold decisions
 * recalled, 71 % of listed decisions really decided, 17 % of statements contradicted by the transcript. Live on a Reno7 (Dimensity 900): 67 s median
 * lag after each ~4 min window.
 */
object LlmRegistry {
    const val E2B_MOBILE_ID = "gemma4-e2b-meeting-agent-zh-mobile-v1"
    /** E4B mobile-v1: replaced by [E4B_MOBILE_V2_ID] (2026-10-18), kept only to migrate phones that have it. */
    const val E4B_MOBILE_ID = "gemma4-e4b-meeting-agent-zh-mobile"
    /** E4B mobile-v2 (2026-10): fewer contradicted notes and better summaries than mobile-v1 E4B, which
     *  it replaces (docs/model-eval-mobile-v2.md); its card sets its note cap and prose budget. */
    const val E4B_MOBILE_V2_ID = "gemma4-e4b-meeting-agent-zh-mobile-v2"
    /** The Gemma readers' ids are retired as summarizers (integration note §13: the v6 models replace them).
     *  These names serve the provenance of the meetings they wrote. Only the folders in
     *  ModelManager.RETIRED_LLM_DIRS are deleted (E4B mobile-v1 and the older GGUF agents): E2B mobile-v1 and
     *  E4B mobile-v2 stay on disk, because Ask still runs on them ([askSpec], [ASK_MODELS]). */
    val RETIRED_NAMES = mapOf(
        E2B_MOBILE_ID to "Gemma-4-E2B meeting agent mobile-v1 (zh)",
        E4B_MOBILE_ID to "Gemma-4-E4B meeting agent (zh)",
        E4B_MOBILE_V2_ID to "Prime4",
    )
    /** Prime6 v2 RC2 (owner GO 2026-12-20, item 164): the ONLY current summarizer, on phones from [RC2_MIN_RAM];
     *  smaller phones get no summarizer (no Prime6-2GB fallback): their meetings are transcribed only. */
    const val RC2_ID = "prime6-v2-rc2"
    const val DEFAULT_ID = RC2_ID

    /** Prime6-3.5GB (Nemotron-3.5-Bolt-E4B D2_S12): the first v6 model, a one-pass 32k summarizer
     *  (integration note §12). Replaced by [RC2_ID]: kept for the provenance of the meetings it wrote. */
    const val PRIME6_ID = "prime6-3.5gb"
    /** Prime6-2GB: the smaller v6 one-pass summarizer. Replaced by [RC2_ID], as [PRIME6_ID]. */
    const val PRIME6_2GB_ID = "prime6-2gb"
    /** The current summarizers (one). */
    val V6_IDS = listOf(RC2_ID)
    /** The earlier v6 summarizers, replaced by RC2 (never offered nor run; their files go once RC2 is installed). */
    val LEGACY_V6_IDS = listOf(PRIME6_ID, PRIME6_2GB_ID)
    /** Prime8 day4e (brief mode, SUMMARY_BRIEF_500): a SCAFFOLD entry, never offered nor downloaded
     *  ([LlmSpec.pendingArtifacts]) until its weights are on HF (docs/design/prime8-scaffold.md). */
    const val PRIME8_ID = "prime8-d4e"

    /** Whether a phone with [totalMem] bytes runs a summarizer at all: RC2 from [RC2_MIN_RAM] (owner decision
     *  2026-12-20: no fallback below it). Unknown RAM ([totalMem] <= 0, JVM tests) counts as supported. */
    fun summarizerSupported(totalMem: Long): Boolean = totalMem <= 0L || totalMem >= RC2_MIN_RAM

    /** The v6 model a phone runs: RC2 (the only one; [summarizerSupported] says whether it runs at all). */
    @Suppress("UNUSED_PARAMETER")
    fun v6For(totalMem: Long): String = RC2_ID

    /**
     * The summarizer a saved choice [id] stands for (§13 and the RC2 release: one current model): always RC2, whatever
     * was saved (Prime6-3.5GB / Prime6-2GB / Prime8 / a Gemma reader). Whether it runs is [summarizerSupported].
     */
    @Suppress("UNUSED_PARAMETER")
    fun readerChoice(id: String?, totalMem: Long): String = RC2_ID

    /** The summarizers Settings lists on a phone with [totalMem] bytes: RC2, or none below [RC2_MIN_RAM]. */
    fun pickable(totalMem: Long): List<LlmSpec> = if (summarizerSupported(totalMem)) listOf(byId(RC2_ID)) else emptyList()

    val ALL: List<LlmSpec> = listOf(
        rc2(),
        prime6Large(),
        prime6Small(),
        prime8(),
    )

    /** The models Settings offers: the ones nothing replaces and whose artifacts are final. */
    val OFFERED: List<LlmSpec> get() = ALL.filter { it.replacedBy == null && !it.pendingArtifacts }

    /** The models Settings lists, in order (a pending one shows disabled). */
    val LISTED: List<LlmSpec> get() = ALL.filter { it.replacedBy == null }

    /** Whether a phone with [totalMem] bytes of RAM may pick [spec]. */
    fun fitsRam(spec: LlmSpec, totalMem: Long): Boolean = totalMem >= spec.minRam

    /** The model a saved choice [id] stands for today: [id], or what replaced it (followed to the end). */
    fun current(id: String): LlmSpec {
        var s = byId(id)
        repeat(ALL.size) { s = s.replacedBy?.let(::byId) ?: return s }
        return s
    }

    /**
     * The model to run for the choice [id]: the [current] one when it is installed ([ready]); while it is
     * not (its download pending or running), an installed model it replaced, so a phone being migrated
     * keeps reading; else the current one (to be downloaded).
     */
    fun runnable(id: String, ready: (LlmSpec) -> Boolean): LlmSpec {
        // A model whose artifacts are still placeholders is never run: the default stands in.
        val want = current(id).takeUnless { it.pendingArtifacts } ?: byId(DEFAULT_ID)
        if (ready(want)) return want
        // RC2 is the only summarizer (owner decision 2026-12-20): a replaced Prime6 never stands in while it downloads.
        if (want.id == RC2_ID) return want
        return ALL.firstOrNull { it.replacedBy != null && it.id != want.id && current(it.id).id == want.id && ready(it) } ?: want
    }

    /** Replaced models whose successor ([current]) passes [installed]: their files can go. */
    fun reclaimable(installed: (LlmSpec) -> Boolean): List<LlmSpec> =
        ALL.filter { it.replacedBy != null && current(it.id).let { c -> c.id != it.id && installed(c) } }


    /** E4B takes ~3 GB next to the ASR engine: offered on 8 GB phones only (totalMem reads ~7.3 GiB there). */
    const val E4B_MIN_RAM = 7L * 1024 * 1024 * 1024

    /**
     * Prime6-3.5GB, measured by the maintainer on a Galaxy A53 in the split layout with the published engine:
     * VmHWM 3.12 GB (3,600-token prompt), 3.33 GB at 32k (integration note §12 RAM). With the live ASR +
     * diarization engine (~1.25 GB PSS) that is ~4.6 GB: an 8 GB phone (~7.3 GiB totalMem) holds it; a 6 GB
     * phone (~5.5 GiB, ~1 GB kept by the system) would be at the low-memory killer's edge. Kept at 7 GiB until
     * measured in the app WITH the ASR on a phone (then it may come down, §12). It also gates live reading.
     */
    const val PRIME6_MIN_RAM = 7L * 1024 * 1024 * 1024
    /** The phone size Settings names for [PRIME6_MIN_RAM] (an "8 GB" phone reads ~7.3 GiB). */
    const val PRIME6_MIN_RAM_GB = 8

    /**
     * Prime6-2GB, estimated (NOT measured — device validation needed; its export does not exist yet): a ~2 GB
     * graph (file-backed, mostly resident while reading) + the 32k int8 KV cache (≈0.8 GB if it keeps the
     * 3.5GB model's KV heads and caching layers; less if it has fewer) + ≈0.25 GB attention scratch ≈ 3.1 GB,
     * ≈4.4 GB with the live ASR + diarization engine (~1.25 GB PSS). A 6 GB phone reports ~5.5 GiB of totalMem
     * and keeps ~1 GB for the system: 5 GiB is the floor (6 GB phones and up); 4 GB phones (~3.6 GiB) are not
     * offered a v6 model. Context stays 32768: the KV cache is the part that grows with it, and 0.8 GB still
     * fits under this floor; if the device run shows otherwise, drop maxCtx (16k halves KV + scratch) before
     * raising the gate. Same value gates live (concurrent) reading.
     */
    const val PRIME6_2GB_MIN_RAM = 5L * 1024 * 1024 * 1024
    const val PRIME6_2GB_MIN_RAM_GB = 6

    /**
     * RC2 (Prime6 v2, ~3 bpw): 2.11 GiB VmHWM at 32k on the Note10+ (main graph 1.90 GB + the shared embedders), plus
     * the live speech engine. Owner decision 2026-12-20: offered from 7 GiB of totalMem (8 GB phones) only, with no
     * smaller model below it. Same value gates live (concurrent) reading.
     */
    const val RC2_MIN_RAM = 7L * 1024 * 1024 * 1024
    /** The phone size Settings names for [RC2_MIN_RAM] (an "8 GB" phone reads ~7.3 GiB). */
    const val RC2_MIN_RAM_GB = 8

    /** See [LlmSpec.auxCtx]. */
    const val AUX_CTX = 4096

    /** A placeholder for an artifact field the maintainer's export will fill (never a real hash). */
    const val TODO_SHA = "TODO-sha256-from-maintainer-export"

    /** The HF repo folder RC2 is published in (Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT @ 69436ad5, `v2-rc2/`). */
    private const val RC2_DIR = "v2-rc2"

    /**
     * Prime6 v2 RC2 (Option C, `optC_phaseB_opd80`; package `optC_phaseB_opd80.litertlm`, sha256 34f4607e…c2c10, not
     * downloaded: the app runs the split files), as published in the `v2-rc2/` folder of the Prime6-2GB repo (owner GO
     * 2026-12-20, item 164; `v2-rc2/manifest.json`). Same split layout, engine, embedders, RoPE/mask model and tokenizer
     * as Prime6 (byte-identical, copied into the folder so the engine finds them next to the graph); its own main graph
     * and `.ids` (= Prime6-2GB's). Decoding: SamplerProfile v2.1 (the card's `sampler`, [OptionCDecoder]).
     */
    private fun rc2(): LlmSpec = LlmSpec(
        id = RC2_ID, displayName = "Prime6 v2 one-pass summarizer (RC2)", shortName = "Prime6 v2",
        dirName = "prime6-v2-rc2-litert",
        revision = "https://huggingface.co/Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT/resolve/69436ad573f2ac386afe648ab8ee1032c179c588",
        files = mapOf(
            "$RC2_DIR/auxiliary.tflite" to (2_792_660L to "a38e79f2ccf8ce4bea6488192e83ac51ef03f3b30c7d7d8b3ad1346bb26f20c2"),
            "$RC2_DIR/embedder_quantized.tflite" to (348_137_600L to "ea2311b93a48e405e1fc1f130bfb48f86cc86af11816339da7e7d0271dc33f64"),
            "$RC2_DIR/per_layer_embedder_quantized.tflite" to (1_421_880_640L to "22d61d92b9f8dd2e7a2340130bdf06390bc6d477d79205b284fa1d4cee521ccd"),
            "$RC2_DIR/optC_phaseB_opd80_main.tflite" to (1_896_874_508L to "e2e6ae621017bc0e452fbbd1468087eeeb2b681de213f758e230d5c810b9d739"),
            "$RC2_DIR/optC_phaseB_opd80_main.tflite.ids" to (126_944L to "e8c6a7998b85b5224a38760459ef9cb23edab64297df9fdbb0803c28e0c5b340"),
            "$RC2_DIR/tokenizer.spiece" to (4_689_013L to "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"),
        ),
        mainFile = "$RC2_DIR/optC_phaseB_opd80_main.tflite",
        tokenizerFile = "$RC2_DIR/tokenizer.spiece",
        maxCtx = 32768,
        card = ModelCard.load("prime6-v2-rc2"),
        minRam = RC2_MIN_RAM,
        liveMinRam = RC2_MIN_RAM,
        generation = "v6",
    )

    /**
     * Prime6-3.5GB, as published (HF `Luigi/Prime6-3.5GB-meeting-summarizer-zh-LiteRT` @ 33c54830, `manifest.json`;
     * meeting-summarizer reports/v6_release_manifest.md): the split-cache graph D2_S12 with its reduced-vocabulary
     * `.ids`, the auxiliary RoPE/mask model, the quantized embedders and the Gemma-4 `.spiece`, one flat folder.
     * Run by the maintainer's engine (cpp/mfa, split layout). The prompts and sampler are in the card.
     */
    private fun prime6Large(): LlmSpec = LlmSpec(
        id = PRIME6_ID, displayName = "Prime6-3.5GB one-pass summarizer (v6)", shortName = "Prime6",
        dirName = "prime6-3.5gb-litert",
        revision = "https://huggingface.co/Luigi/Prime6-3.5GB-meeting-summarizer-zh-LiteRT/resolve/33c5483035b754c3b7f8548462ff4244b6aeaf72",
        files = mapOf(
            "auxiliary.tflite" to (2_792_660L to "a38e79f2ccf8ce4bea6488192e83ac51ef03f3b30c7d7d8b3ad1346bb26f20c2"),
            "embedder_quantized.tflite" to (348_137_600L to "ea2311b93a48e405e1fc1f130bfb48f86cc86af11816339da7e7d0271dc33f64"),
            "per_layer_embedder_quantized.tflite" to (1_421_880_640L to "22d61d92b9f8dd2e7a2340130bdf06390bc6d477d79205b284fa1d4cee521ccd"),
            "prime6_3p5gb_main.tflite" to (2_661_100_416L to "8f3576ea4683a767769feb666bef322e1754b13b2a2ac2dec2f2b07e4f186b51"),
            "prime6_3p5gb_main.tflite.ids" to (126_944L to "44e862a85803c46681396f9646f4aa0a6a6602347eb178f5407522a429ac281e"),
            "tokenizer.spiece" to (4_689_013L to "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"),
        ),
        mainFile = "prime6_3p5gb_main.tflite",
        tokenizerFile = "tokenizer.spiece",
        maxCtx = 32768,
        card = ModelCard.load("prime6-3.5gb-v6"),
        replacedBy = RC2_ID,
        minRam = PRIME6_MIN_RAM,
        liveMinRam = PRIME6_MIN_RAM,
        generation = "v6",
    )

    /**
     * Prime6-2GB, as published (HF `Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT` @ c740721f, `manifest.json`;
     * integration note §13): same layout, signatures, embedders, prompts, sampler and engine as Prime6-3.5GB
     * (the auxiliary model, both embedders and the tokenizer are byte-identical to it); only the main graph
     * and its `.ids` differ.
     */
    private fun prime6Small(): LlmSpec = LlmSpec(
        id = PRIME6_2GB_ID, displayName = "Prime6-2GB one-pass summarizer (v6)", shortName = "Prime6-2GB",
        dirName = "prime6-2gb-litert",
        revision = "https://huggingface.co/Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT/resolve/c740721fddc6dfc27e44af031b9f7e4c3ab9f11e",
        files = mapOf(
            "auxiliary.tflite" to (2_792_660L to "a38e79f2ccf8ce4bea6488192e83ac51ef03f3b30c7d7d8b3ad1346bb26f20c2"),
            "embedder_quantized.tflite" to (348_137_600L to "ea2311b93a48e405e1fc1f130bfb48f86cc86af11816339da7e7d0271dc33f64"),
            "per_layer_embedder_quantized.tflite" to (1_421_880_640L to "22d61d92b9f8dd2e7a2340130bdf06390bc6d477d79205b284fa1d4cee521ccd"),
            "prime6_2gb_main.tflite" to (1_649_148_428L to "11fe237a62835233398ae481b8d57a34e1268bb92548e76099a0b7bdbd182072"),
            "prime6_2gb_main.tflite.ids" to (126_944L to "e8c6a7998b85b5224a38760459ef9cb23edab64297df9fdbb0803c28e0c5b340"),
            "tokenizer.spiece" to (4_689_013L to "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"),
        ),
        mainFile = "prime6_2gb_main.tflite",
        tokenizerFile = "tokenizer.spiece",
        maxCtx = 32768,
        card = ModelCard.load("prime6-2gb-v6"),
        replacedBy = RC2_ID,
        // Measured 2026-12-05: reader VmHWM 2.44 GB (A53, 32k one-pass, 90-min meeting) + ~0.33 GB for the live speech
        // engine (Note10+ co-resident run: 4.11 GB with the 3.5GB reader at 3.79 GB). A 6 GB phone holds ~2.8 GB;
        // a 4 GB phone (~3.6 GiB) would be at the low-memory killer's edge: it summarizes after transcription.
        liveMinRam = PRIME6_2GB_MIN_RAM,
        generation = "v6",
    )

    /**
     * Prime8 day4e (maintainer answers 2026-12-06; meeting-summarizer PR #6): frozen, NOT on HF. Same split-graph
     * family as Prime6 (C 32768, SWA 512, prefill_128/512/1024 + decode signatures — re-check at publication), no
     * `.wcache`. Known: main graph 2,661,121,280 B (sha256 starts 35a131e2), `.ids` K=31735 (126,944 B). The
     * revision, the hashes and the shared files (auxiliary, embedders, tokenizer: assumed Prime6's, unverified) are
     * placeholders; [LlmSpec.pendingArtifacts] keeps it out of Settings, downloads and [runnable].
     */
    private fun prime8(): LlmSpec = LlmSpec(
        id = PRIME8_ID, displayName = "Prime8 brief summarizer (v8)", shortName = "Prime8",
        dirName = "prime8-d4e-litert",
        revision = "TODO-hf-revision-from-maintainer-publication",
        files = mapOf(
            // TODO: real sha256 (only the prefix 35a131e2 is known).
            "model_split_lm_v8_d4e.tflite" to (2_661_121_280L to TODO_SHA),
            "model_split_lm_v8_d4e.tflite.ids" to (126_944L to TODO_SHA),
            // TODO: confirm the shared files and their hashes in the Prime8 manifest.
            "auxiliary.tflite" to (2_792_660L to TODO_SHA),
            "embedder_quantized.tflite" to (348_137_600L to TODO_SHA),
            "per_layer_embedder_quantized.tflite" to (1_421_880_640L to TODO_SHA),
            "tokenizer.spiece" to (4_689_013L to TODO_SHA),
        ),
        mainFile = "model_split_lm_v8_d4e.tflite",
        tokenizerFile = "tokenizer.spiece",
        maxCtx = 32768,
        card = ModelCard.load("prime8-d4e"),
        minRam = PRIME6_MIN_RAM,
        liveMinRam = PRIME6_MIN_RAM,
        generation = "v8",
        pendingArtifacts = true,
    )

    /**
     * The Gemma meeting agents Ask runs on (owner decision 2026-12-06, §12 Q10: Ask keeps Gemma until Prime8):
     * NOT summarizers — outside [ALL], so never listed, picked, run as reader nor reclaimed. Restored as they were
     * before edc54a4e (same revisions, hashes, cards), minus the reader's `system_prompt.txt`, which Ask does not read.
     */
    val ASK_MODELS: List<LlmSpec> by lazy {
        listOf(
            mobile(
                id = E2B_MOBILE_ID, displayName = "Gemma-4-E2B meeting agent mobile-v1 (zh)", shortName = "E2B",
                dirName = "gemma4-meeting-agent-e2b-mobile-v1",
                repo = "Luigi/gemma-4-E2B-meeting-agent-zh-GGUF", rev = "f47086170552f9b8e8719e9884af9fb9b56156d1",
                dir = "mobile-v1/mfa",
                sizes = listOf(
                    103_811_720L to "280327ee5720663acd2268c2e5d42caad33f70ba7931eef8c8b3018b4e2a4980",
                    1_284_518_392L to "dca1e5553b4159558b17073c94fcc7ff16646e99a56a0614728435ac4b571720",
                    818_394_320L to "6a7555ccc349be490fca4ed63ebf7fdafd8e4a4510012f3ae9c38f8009b5fcae",
                ),
                card = ModelCard.load("gemma4-meeting-agent-zh"),
            ),
            mobile(
                id = E4B_MOBILE_V2_ID, displayName = "Prime4", shortName = "Prime4",
                dirName = "gemma4-meeting-agent-e4b-mobile-v2",
                repo = "Luigi/gemma-4-E4B-meeting-agent-zh-LiteRT", rev = "389bc2f944f1c5a4d74bc30348e32e13e931d987",
                dir = "mobile-v2/mfa",
                sizes = listOf(
                    170_920_584L to "94cf45ffd3d0dd7040d27b22e70845cf1054db90613bf31d8ffc1623d23d4a40",
                    836_778_512L to "d35fe41db89fa0128f5da9530886a12581cee715369e1b9ed9a3644e43d16a6a",
                    2_260_210_576L to "2d346d0e5f4c1a91ae3ab9df7cea2e29992f4d60a7c661ccbc886e964fe618d0",
                ),
                card = ModelCard.load("gemma4-meeting-agent-zh-v2"),
                minRam = E4B_MIN_RAM,
            ),
        )
    }

    /**
     * The model Ask runs on: with [askOnV6] the summarizer ([runnable] for [readerId], Prime6 zero-shot at its 4k
     * aux context); otherwise the Gemma meeting agent — E4B mobile-v2 on a phone that fits it AND has it
     * ([installed]), else E2B mobile-v1 (downloaded on demand).
     */
    fun askSpec(readerId: String, totalMem: Long, askOnV6: Boolean, installed: (LlmSpec) -> Boolean): LlmSpec {
        if (askOnV6) return runnable(readerId, installed)
        val e4b = askById(E4B_MOBILE_V2_ID)!!
        return if (fitsRam(e4b, totalMem) && installed(e4b)) e4b else askById(E2B_MOBILE_ID)!!
    }

    fun askById(id: String): LlmSpec? = ASK_MODELS.firstOrNull { it.id == id }

    /** A summarizer or an Ask model by id (the card of the model Ask loaded). */
    fun anyById(id: String): LlmSpec = askById(id) ?: byId(id)

    /** embedder, per-layer embedder and the fused graph, in that order; plus the shared tokenizer (4k mobile graphs). */
    private fun mobile(
        id: String, displayName: String, shortName: String, dirName: String, repo: String, rev: String,
        dir: String, sizes: List<Pair<Long, String>>, card: ModelCard, minRam: Long = 0L,
    ) = LlmSpec(
        id = id, displayName = displayName, shortName = shortName, dirName = dirName,
        revision = "https://huggingface.co/$repo/resolve/$rev",
        files = mapOf(
            "$dir/Section1_SP_Tokenizer.spiece" to (4_689_013L to "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"),
            "$dir/Section2_TFLiteModel_tf_lite_embedder.tflite" to sizes[0],
            "$dir/Section3_TFLiteModel_tf_lite_per_layer_embedder.tflite" to sizes[1],
            "$dir/prefill_decode_fused.tflite" to sizes[2],
        ),
        mainFile = "$dir/prefill_decode_fused.tflite",
        tokenizerFile = "$dir/Section1_SP_Tokenizer.spiece",
        maxCtx = 4096,
        card = card,
        minRam = minRam,
        generation = "v4",
    )

    fun byId(id: String): LlmSpec =
        ALL.firstOrNull { it.id == id } ?: ALL.first { it.id == DEFAULT_ID }
}
