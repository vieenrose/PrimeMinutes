package studio.primeminutes.core.llm

import studio.primeminutes.core.models.ChatTemplate
import studio.primeminutes.core.reader.ReaderLlm

/**
 * The meeting reader's session ([ReaderLlm]) on the mobile engine. The engine keeps no sessions:
 * it reuses the longest prefix of each prompt already in its KV cache. So the "conversation" is
 * this token list — [append] prefills it (only the new tail is computed), [generateContinue]
 * resends it with a decode budget and appends the reply, [reset] just forgets it (the next prompt
 * shares its system-prompt prefix with the cache and reuses that).
 */
class MfaSession(
    private val engine: MfaEngine,
    private val tok: SpTokenizer,
    private val topK: Int = 40,
    private val topP: Float = 0.95f,
    private val seed: Int = 0,
    override val template: ChatTemplate = studio.primeminutes.core.models.LlmRegistry.ALL.first().template,
) : ReaderLlm {

    private val seq = ArrayList<Int>()

    /** Sticky: the engine clears its own flag at each request, but a stopped reading must stay
     *  stopped through its remaining windows. Cleared by [resume] before the next reading. */
    @Volatile private var cancelled = false

    fun cancel() { cancelled = true; engine.cancel() }

    fun resume() { cancelled = false }

    override fun tokenize(text: String, special: Boolean): IntArray {
        // SentencePiece parses the template's pieces (<|turn>, <turn|>) but not <bos>: map it here.
        if (!special || !text.contains(template.bos)) return tok.encode(text)
        val out = ArrayList<Int>()
        text.split(template.bos).forEachIndexed { i, part ->
            if (i > 0) out += template.bosId
            if (part.isNotEmpty()) out += tok.encode(part).toList()
        }
        return out.toIntArray()
    }

    override fun append(tokens: IntArray): Int {
        if (cancelled || engine.context == 0) return -1   // stopped, or the model was closed
        val next = seq + tokens.toList()
        // The prompt must leave room in the cache; a refused append leaves the sequence as it was.
        if (next.size >= engine.context) return -1
        return try {
            engine.generate(next.toIntArray(), maxNew = 0, temp = 0f, topK = 1, topP = 1f, seed = seed)
            if (cancelled) return -1
            seq += tokens.toList()
            seq.size
        } catch (e: IllegalStateException) {
            -1
        }
    }

    override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String {
        val gen = ArrayList<Int>()
        var shown = ""
        var stopped = false
        // Never ask past the cache: the reply is cut at its end, like a length stop.
        val room = engine.context - seq.size - 1
        if (room <= 0 || cancelled) return ""
        engine.generate(seq.toIntArray(), minOf(maxTokens, room), temp, topK, topP, seed) { id ->
            gen += id
            val text = tok.decode(gen.toIntArray())
            // Stream only complete characters: a reply cut mid-character decodes to U+FFFD.
            val stable = text.trimEnd('�')
            if (stable.length > shown.length && stable.startsWith(shown)) { onToken(stable.substring(shown.length)); shown = stable }
            if (stop.isNotEmpty() && text.contains(stop)) { stopped = true; false } else true
        }
        // The reply joins the sequence, and the stop string with it. The
        // generated ids themselves go in (re-tokenizing the text could differ and break the
        // engine's prefix reuse); an end-of-turn id is the model's, not the text's, so it is left out.
        val kept = gen.filter { it !in template.stopIds }
        var text = tok.decode(kept.toIntArray())
        if (stopped) text = text.substring(0, text.indexOf(stop) + stop.length)
        seq += kept
        return text
    }

    override fun generateWith(
        maxTokens: Int, stop: String, sampler: studio.primeminutes.core.models.SamplerProfile, ban: Set<Int>, seed: Int,
        onToken: (String) -> Unit,
    ): String {
        lastStop = false
        if (!sampler.extended && ban.isEmpty()) return generateContinue(maxTokens, stop, sampler.temp, onToken)
        return generateExt(maxTokens, stop, sampler, ban, seed, null, onToken)
    }

    /** [generateWith] with a [guard] steering the stop ids' bias per step (MfaEngine.setEosBoost) and able to end
     *  the reply; the returned text is [GenerationGuard.finish]ed (the cache keeps every generated token). */
    override fun generateGuarded(
        maxTokens: Int, stop: String, sampler: studio.primeminutes.core.models.SamplerProfile, guard: studio.primeminutes.core.reader.GenerationGuard,
        seed: Int, onToken: (String) -> Unit,
    ): String {
        lastStop = false
        return guard.finish(generateExt(maxTokens, stop, sampler, emptySet(), seed, guard, onToken).let { if (stop.isEmpty()) it else it.substringBefore(stop) })
    }

    private fun generateExt(
        maxTokens: Int, stop: String, sampler: studio.primeminutes.core.models.SamplerProfile, ban: Set<Int>, seed: Int,
        guard: studio.primeminutes.core.reader.GenerationGuard?, onToken: (String) -> Unit,
    ): String {
        val gen = ArrayList<Int>()
        var shown = ""
        var stopped = false
        val room = engine.context - seq.size - 1
        if (room <= 0 || cancelled) return ""
        val ns = NativeSampler.of(sampler, sampler.temp, seed, ban) { tok.idsContaining(it) }
        val out = engine.generate(seq.toIntArray(), minOf(maxTokens, room), ns) { id ->
            gen += id
            val text = tok.decode(gen.toIntArray())
            val stable = text.trimEnd('\uFFFD')
            if (stable.length > shown.length && stable.startsWith(shown)) { onToken(stable.substring(shown.length)); shown = stable }
            if (stop.isNotEmpty() && text.contains(stop)) { stopped = true; false }
            else if (guard != null) guard.step(stable).let { st -> engine.setEosBoost(st.eosBoost); !st.stop }
            else true
        }
        val kept = gen.filter { it !in template.stopIds }
        var text = tok.decode(kept.toIntArray())
        if (stopped) text = text.substring(0, text.indexOf(stop) + stop.length)
        seq += kept
        // The engine returns the end-of-turn id it stopped on (the callback never sees it).
        lastStop = stopped || out.lastOrNull()?.let { it in template.stopIds } == true
        return text
    }

    override fun idsContaining(chars: String): Set<Int> = tok.idsContaining(chars).toSet()

    override var lastStop: Boolean = false
        private set

    /** Forget the engine's cache too (per-token KV scales zeroed): between one-pass parts. */
    override fun resetCache() { seq.clear(); engine.reset() }

    override fun seqLength(): Int = seq.size

    override fun reset() { seq.clear() }
}
