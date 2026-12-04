package studio.primeminutes.core.llm

import studio.primeminutes.core.models.SamplerProfile

/**
 * A [SamplerProfile] as the engine's JNI takes it (cpp/mfa/sampler.h, `nativeGenerateEx`):
 * [f] = [temp, top_p, repeat_penalty, dry_multiplier, dry_base], [i] = [top_k, seed, repeat_last_n,
 * dry_allowed_length, dry_last_n]. Kept apart from [MfaEngine] so the mapping is testable on the JVM.
 */
class NativeSampler(
    val f: FloatArray, val i: IntArray, val breakers: IntArray, val biasIds: IntArray, val biasValues: FloatArray,
    /** Banned while the engine's ban flag is set (empty: no ban). */
    val banIds: IntArray,
) {
    companion object {
        /**
         * [tokenize] maps a breaker string to ids; only single-token breakers are kept (the engine's DRY
         * breaks on token ids). [temp] overrides the profile's (callers pass their call's temperature).
         * [banIds]: the ids the min-length ban holds off (empty when there is no minimum).
         */
        fun of(p: SamplerProfile, temp: Float, seed: Int, banIds: Collection<Int>, tokenize: (String) -> IntArray): NativeSampler {
            val breakers = p.dryBreakers.mapNotNull { s -> tokenize(s).singleOrNull() }.distinct()
            val bias = p.logitBias.entries.sortedBy { it.key }
            return NativeSampler(
                f = floatArrayOf(temp, p.topP, p.repeatPenalty, p.dryMultiplier, p.dryBase),
                i = intArrayOf(p.topK, seed, p.repeatLastN, p.dryAllowedLength, p.dryLastN),
                breakers = breakers.toIntArray(),
                biasIds = bias.map { it.key }.toIntArray(),
                biasValues = bias.map { it.value }.toFloatArray(),
                banIds = banIds.sorted().toIntArray(),
            )
        }
    }
}
