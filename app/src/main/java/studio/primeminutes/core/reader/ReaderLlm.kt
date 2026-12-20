package studio.primeminutes.core.reader

/**
 * The KV-keeping session the meeting reader drives: one growing conversation, extended by
 * [append] (prefill only) and [generateContinue] (its tokens join the sequence), restarted by
 * [reset]. Implemented by [studio.primeminutes.core.llm.MfaSession]; tests use a fake. Not thread-safe:
 * the reader serializes every call on one thread.
 */
interface ReaderLlm {
    /** The model's chat template: every turn the reader writes is framed by its pieces. */
    val template: studio.primeminutes.core.models.ChatTemplate

    /** Ids of the tokens whose piece contains any of [chars] (to ban them, e.g. the title grammar); empty when unknown. */
    fun idsContaining(chars: String): Set<Int> = emptySet()

    /** Ids whose text (the tokenizer's `decode([id])`: byte pieces above 0x7F read U+FFFD, so they never match) satisfies
     *  [pred]; [key] caches the result per session. Empty when unknown (fakes). */
    fun idsWhere(key: String, pred: (String) -> Boolean): Set<Int> = emptySet()

    /** Token ids of [text] without BOS; [special] parses template pieces (`<|turn>` …). */
    fun tokenize(text: String, special: Boolean): IntArray

    /** Prefill [tokens] onto the cache. Returns the new sequence length, or -1 on failure. */
    fun append(tokens: IntArray): Int

    /** Decode from the current state until [stop] (kept in the sequence AND at the end of the returned text),
     *  end of generation or [maxTokens]; [onToken] receives streamed pieces. */
    fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String

    /**
     * [generateContinue] with a model's full sampler ([sampler]: softcap, repeat penalty, DRY, min-p, the v6
     * chain) and [ban]: token ids that cannot be drawn during this call (the min-length rounds ban the
     * end-of-turn ids, then `##`). [seed] overrides the profile's. An engine without those extensions
     * samples as [generateContinue] does.
     */
    fun generateWith(maxTokens: Int, stop: String, sampler: studio.primeminutes.core.models.SamplerProfile, ban: Set<Int> = emptySet(),
                     seed: Int = sampler.seed, onToken: (String) -> Unit): String = generateContinue(maxTokens, stop, sampler.temp, onToken)

    /**
     * [generateWith] steered by [guard] (an app-side, per-call sampler hook: the brief guard's EOS boost and caps).
     * An engine without a per-step EOS bias only applies [GenerationGuard.finish] (fakes, tests).
     */
    fun generateGuarded(maxTokens: Int, stop: String, sampler: studio.primeminutes.core.models.SamplerProfile, guard: GenerationGuard,
                        seed: Int = sampler.seed, onToken: (String) -> Unit): String {
        val raw = generateWith(maxTokens, stop, sampler, emptySet(), seed, onToken)
        return guard.finish(if (stop.isEmpty()) raw else raw.substringBefore(stop))
    }

    /**
     * [generateWith] / [generateGuarded] with the SamplerProfile v2.1 controls of [controls] (the sampler's
     * [studio.primeminutes.core.models.SamplerProfile.v21]: repeat-penalty exemption, script and divider bans, the dynamic
     * end-of-turn mask). An engine without them (fakes, tests) ignores [controls].
     */
    fun generateControlled(maxTokens: Int, stop: String, sampler: studio.primeminutes.core.models.SamplerProfile,
                           controls: studio.primeminutes.core.llm.DecodeControls, ban: Set<Int> = emptySet(), guard: GenerationGuard? = null,
                           seed: Int = sampler.seed, onToken: (String) -> Unit): String =
        if (guard != null) generateGuarded(maxTokens, stop, sampler, guard, seed, onToken) else generateWith(maxTokens, stop, sampler, ban, seed, onToken)

    /** The token ids the last generate call produced, end-of-turn id included (diagnostics, the parity run). */
    val lastTokens: IntArray get() = IntArray(0)

    /** What the engine's v2.1 controller did in the last generate call, when it ran. */
    val lastCtl: studio.primeminutes.core.llm.CtlInfo? get() = null

    /** The cache counters of the last generate call (tokens prefilled / reused, rewound), when the engine reports them. */
    val lastFill: Triple<Int, Int, Boolean>? get() = null

    /**
     * Replace the reply: the sequence becomes its first [keep] tokens followed by [text] tokenized (the cut text of a guard,
     * to be continued). The engine recomputes only what differs (SWA snapshots let it restart near the prompt's end).
     * Fakes without a cache keep the sequence as it is.
     */
    fun replaceReply(keep: Int, text: String) {}

    /** Whether the last [generateWith] ended on an end-of-turn id (the min-length rounds only extend a stopped reply). */
    val lastStop: Boolean get() = true

    fun seqLength(): Int

    /** Clear the cache and the sequence. */
    fun reset()

    /** [reset], and make the engine forget its cache too (no prefix reuse; per-token KV scales zeroed). */
    fun resetCache() = reset()
}
