package studio.primeminutes.core.reader

import studio.primeminutes.core.models.ModelCard

/**
 * An app-side, per-call sampler hook (pluggable: the engine only exposes a per-step bias on its stop ids,
 * `MfaEngine.setEosBoost`). After each streamed token [step] sees the reply so far and returns the stop ids'
 * boost for the next step, or asks to end the reply; [finish] cleans the returned text.
 */
interface GenerationGuard {
    data class Step(val eosBoost: Float = 0f, val stop: Boolean = false)
    fun step(text: String): Step
    fun finish(text: String): String = text
}

/**
 * The brief guard (Prime8 SUMMARY_BRIEF_500, maintainer `BriefGuardConfig`, `mfa_guards.h`), configured from the
 * card's `brief.guard` and used ONLY by the brief call (never the title or Ask):
 * - from [ModelCard.BriefGuardCard.rampStart] characters on, right after a sentence end (optionally followed by a
 *   `[mm:ss]` anchor), the stop ids get a boost rising linearly from `eosBoostStart` to `eosBoostEnd` at
 *   `rampEnd` (held beyond); mid-sentence the boost is 0;
 * - the reply ends once it reaches `hardCapChars` or holds more than `maxTimestamps` anchors;
 * - [finish] cuts it before the anchor past `maxTimestamps`, to `hardCapChars`, then back to its last sentence
 *   end (when it has one).
 * Linear interpolation is this port's reading of "1.5 -> 24"; to re-check against `mfa_guards.h` at publication.
 */
class BriefGuard(private val c: ModelCard.BriefGuardCard) : GenerationGuard {
    override fun step(text: String): GenerationGuard.Step {
        val n = text.length
        if (n >= c.hardCapChars || TS.findAll(text).count() > c.maxTimestamps) return GenerationGuard.Step(stop = true)
        return GenerationGuard.Step(eosBoost = boost(text))
    }

    /** The stop ids' boost after [text]. */
    fun boost(text: String): Float {
        val n = text.length
        if (n < c.rampStart || !atSentenceEnd(text)) return 0f
        val f = if (c.rampEnd <= c.rampStart) 1f else ((n - c.rampStart).toFloat() / (c.rampEnd - c.rampStart)).coerceIn(0f, 1f)
        return c.eosBoostStart + (c.eosBoostEnd - c.eosBoostStart) * f
    }

    fun atSentenceEnd(text: String): Boolean {
        var t = text.trimEnd()
        t = TS_TAIL.replace(t, "").trimEnd()
        return t.isNotEmpty() && t.last() in c.sentenceEnds
    }

    override fun finish(text: String): String {
        var t = text.trim()
        // Past the anchor cap: the reply ends with the last allowed anchor.
        if (TS.findAll(t).count() > c.maxTimestamps) TS.findAll(t).elementAtOrNull(c.maxTimestamps - 1)
            .let { t = if (it == null) TS.replace(t, "") else t.substring(0, it.range.last + 1) }
        if (t.length > c.hardCapChars) t = t.substring(0, c.hardCapChars)
        if (!atSentenceEnd(t)) {
            // Back to the last sentence end (its trailing anchor kept).
            val cut = (t.length - 1 downTo 0).firstOrNull { t[it] in c.sentenceEnds }
            if (cut != null) {
                var end = cut + 1
                TS_HEAD.find(t, end)?.takeIf { it.range.first == end }?.let { end = it.range.last + 1 }
                t = t.substring(0, end)
            }
        }
        return t.trim()
    }

    companion object {
        /** A `[mm:ss]` / `[h:mm:ss]` anchor (full-width brackets too). */
        val TS = Regex("""[\[［]\s*\d{1,2}:\d{2}(?::\d{2})?\s*[\]］]""")
        private val TS_TAIL = Regex("""[\[［]\s*\d{1,2}:\d{2}(?::\d{2})?\s*[\]］]\s*$""")
        private val TS_HEAD = Regex("""\s*[\[［]\s*\d{1,2}:\d{2}(?::\d{2})?\s*[\]］]""")
    }
}
