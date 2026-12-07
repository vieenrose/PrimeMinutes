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
    companion object {
        /**
         * [breakerIds] maps the profile's breaker characters to the ids of every token whose piece contains
         * one ([SpTokenizer.idsContaining]). [temp] overrides the profile's. [banIds]: banned (-inf) for the
         * whole call (min-length continuation rounds).
         */
        fun of(p: SamplerProfile, temp: Float, seed: Int, banIds: Collection<Int>, breakerIds: (String) -> IntArray): NativeSampler {
            val breakers = if (p.dryBreakers.isEmpty()) emptyList() else breakerIds(p.dryBreakers.joinToString("")).distinct().sorted()
            val bias = p.logitBias.entries.sortedBy { it.key }
            return NativeSampler(
                f = floatArrayOf(temp, p.topP, p.repeatPenalty, p.dryMultiplier, p.dryBase, p.minP, p.softcap),
                i = intArrayOf(p.topK, seed, p.repeatLastN, p.dryAllowedLength, p.dryLastN, if (p.chain) 1 else 0, p.historyPromptTail),
                breakers = breakers.toIntArray(),
                biasIds = bias.map { it.key }.toIntArray(),
                biasValues = bias.map { it.value }.toFloatArray(),
                banIds = banIds.sorted().toIntArray(),
            )
        }
    }
}
