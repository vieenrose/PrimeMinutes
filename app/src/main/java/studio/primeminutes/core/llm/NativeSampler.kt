package studio.primeminutes.core.llm

import studio.primeminutes.core.models.SamplerProfile

/**
 * A [SamplerProfile] as the engine's JNI takes it (cpp/mfa/sampler.h, `nativeGenerateEx`):
 * [f] = [temp, top_p, repeat_penalty, dry_multiplier, dry_base, min_p, softcap], [i] = [top_k, seed, repeat_last_n,
 * dry_allowed_length, dry_last_n, chain, history_prompt_tail]. Kept apart from [MfaEngine] so the mapping is testable on the JVM.
 */
class NativeSampler(
    val f: FloatArray, val i: IntArray, val breakers: IntArray, val biasIds: IntArray, val biasValues: FloatArray,
    /** Banned while the engine's ban flag is set (empty: no ban). */
    val banIds: IntArray,
) {
    /** SamplerProfile v2.1 controls of this call (`i[7]` = [features], `i[8]` = [minProse]); 0 / 0 when off. */
    val features: Int get() = if (i.size > 7) i[7] else 0
    val minProse: Int get() = if (i.size > 8) i[8] else 0

    companion object {
        /**
         * [breakerIds] maps the profile's breaker characters to the ids of every token whose piece contains
         * one ([SpTokenizer.idsContaining]); an entry longer than one character (`##`) matches as a substring
         * ([breakerText]). [temp] overrides the profile's. [banIds]: banned (-inf) for the whole call (min-length
         * continuation rounds). [controls]: the v2.1 per-call controls (null: none); they take effect with
         * [SamplerProfile.v21] and the engine's token tables ([MfaEngine.setTokenTables]).
         */
        fun of(p: SamplerProfile, temp: Float, seed: Int, banIds: Collection<Int>, controls: DecodeControls? = null,
               breakerText: (String) -> IntArray = { IntArray(0) }, breakerIds: (String) -> IntArray): NativeSampler {
            val breakers = if (p.dryBreakers.isEmpty()) emptyList() else
                (breakerIds(p.dryBreakers.filter { it.length == 1 }.joinToString("")).toList() + p.dryBreakers.filter { it.length > 1 }.flatMap { breakerText(it).toList() })
                    .distinct().sorted()
            val bias = p.logitBias.entries.sortedBy { it.key }
            val v = p.v21
            var features = 0
            if (v != null) {
                if (v.exemptRepeat) features = features or FEATURE_EXEMPT
                if (v.scriptBan) features = features or FEATURE_SCRIPT_BAN
                if (v.scriptBan && controls?.kanaBan == true) features = features or FEATURE_KANA_BAN
                if (v.lineGuard || v.dividerIds.isNotEmpty()) features = features or FEATURE_DIVIDER_BAN
            }
            val minProse = if (v != null) controls?.minProseChars ?: 0 else 0
            val tStart = if (v != null && controls != null && controls.tEnd > controls.tStart) controls.tStart else 0
            val tEnd = if (v != null && controls != null && controls.tEnd > controls.tStart) controls.tEnd else 0
            val base = intArrayOf(p.topK, seed, p.repeatLastN, p.dryAllowedLength, p.dryLastN, if (p.chain) 1 else 0, p.historyPromptTail)
            return NativeSampler(
                f = floatArrayOf(temp, p.topP, p.repeatPenalty, p.dryMultiplier, p.dryBase, p.minP, p.softcap),
                i = when {
                    tEnd > tStart -> base + intArrayOf(features, minProse, tStart, tEnd)
                    features == 0 && minProse == 0 -> base
                    else -> base + intArrayOf(features, minProse)
                },
                breakers = breakers.toIntArray(),
                biasIds = bias.map { it.key }.toIntArray(),
                biasValues = bias.map { it.value }.toFloatArray(),
                banIds = banIds.sorted().toIntArray(),
            )
        }

        // decode_ctl.h V21_*
        const val FEATURE_EXEMPT = 1
        const val FEATURE_SCRIPT_BAN = 2
        const val FEATURE_KANA_BAN = 4
        const val FEATURE_DIVIDER_BAN = 8
    }
}

/**
 * The per-call SamplerProfile v2.1 controls the one-pass lane asks for: [minProseChars] > 0 masks the stop ids until the
 * generated body (plan line, `[m:ss]` anchors and whitespace excluded) holds that many characters (released on a loop,
 * repetition, near the context or token budget: cpp/mfa/decode_ctl.h); [kanaBan]: the prompt holds fewer than 3 Kana.
 */
data class DecodeControls(val minProseChars: Int = 0, val kanaBan: Boolean = false, val tStart: Int = 0, val tEnd: Int = 0)

/** What the engine's v2.1 controller did in the last call (diagnostics, the on-device parity run). */
data class CtlInfo(
    val eosMaskedSteps: Int, val lineGuardHits: Int, val bodyChars: Int, val released: Int,
    val repStallChecks: Int, val repStallMax: Double, val anchorStallMax: Int,
) {
    val releasedName: String? get() = listOf(null, "ctx", "max_tokens", "loop", "rep_stall", "anchor_stall", "coverage").getOrNull(released)
}
