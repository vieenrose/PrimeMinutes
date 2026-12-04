package studio.primeminutes.core.reader

/**
 * The KV-keeping session the meeting reader drives: one growing conversation, extended by
 * [append] (prefill only) and [generateContinue] (its tokens join the sequence), restarted by
 * [reset]. Implemented by [studio.primeminutes.core.llm.MfaSession]; tests use a fake. Not thread-safe:
 * the reader serializes every call on one thread.
 */
interface ReaderLlm {
    /** The model's chat template: every turn the reader writes is framed by its pieces. */
    val template: studio.primeminutes.core.models.ChatTemplate get() = studio.primeminutes.core.models.ModelCard.DEFAULT.template

    /** Token ids of [text] without BOS; [special] parses template pieces (`<|turn>` …). */
    fun tokenize(text: String, special: Boolean): IntArray

    /** Prefill [tokens] onto the cache. Returns the new sequence length, or -1 on failure. */
    fun append(tokens: IntArray): Int

    /** Decode from the current state until [stop] (kept in the sequence AND at the end of the returned text),
     *  end of generation or [maxTokens]; [onToken] receives streamed pieces. */
    fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String

    /**
     * [generateContinue] with a model's full sampler ([sampler]: repeat penalty, DRY, logit bias) and a
     * minimum reply length: the template's stop ids cannot end the reply before it is [minChars]
     * characters long (one-pass summaries). An engine without those extensions samples as
     * [generateContinue] does.
     */
    fun generateWith(maxTokens: Int, stop: String, sampler: studio.primeminutes.core.models.SamplerProfile, minChars: Int,
                     onToken: (String) -> Unit): String = generateContinue(maxTokens, stop, sampler.temp, onToken)

    fun seqLength(): Int

    /** Clear the cache and the sequence. */
    fun reset()

    /** [reset], and make the engine forget its cache too (no prefix reuse; per-token KV scales zeroed). */
    fun resetCache() = reset()
}
