package studio.primeminutes.core.reader

import studio.primeminutes.core.models.ModelCard

/**
 * The title's length controller (item 245, [ModelCard.TitleCard.LengthCtl]): the per-step EOS boost ramp and the hard stop,
 * as a [GenerationGuard]. Integer counting; the boost is a value of the card's table (no arithmetic on it), so the logits
 * are the same on every CPU. Same algorithm on iOS (`TitleLength` in `BriefWriter.swift`), shared vectors in
 * `title_length_vectors.json`.
 */
object TitleLength {
    /** Display units: a Han, Kana/Hangul or fullwidth character (U+2E80 and above, except the halfwidth forms) is 2, else 1. */
    fun units(t: String): Int {
        var n = 0
        var i = 0
        while (i < t.length) {
            val c = t.codePointAt(i)
            n += if (c >= 0x2E80 && !(c in 0xFF61..0xFFDC)) 2 else if (c == '\n'.code) 0 else 1
            i += Character.charCount(c)
        }
        return n
    }

    /** What a step does at [units] written: the EOS boost (0 below `eosFrom`) and whether the title must end. */
    fun step(c: ModelCard.TitleCard.LengthCtl, units: Int): GenerationGuard.Step {
        if (units >= 2 * c.hardStop) return GenerationGuard.Step(stop = true)
        if (units < 2 * c.eosFrom || c.boost.isEmpty()) return GenerationGuard.Step()
        val idx = minOf(c.boost.size - 1, (units - 2 * c.eosFrom) / 2)
        return GenerationGuard.Step(eosBoost = c.boost[idx])
    }

    /** The guard of the title's second phase (from `eosFrom`): ramp + hard stop. */
    class Ramp(private val c: ModelCard.TitleCard.LengthCtl, private val prefix: String) : GenerationGuard {
        override fun step(text: String) = step(c, units(prefix + text))
    }

    /** The guard of the first phase: stops as soon as `eosFrom` is reached (the second phase adds the connector penalty). */
    class UpTo(private val c: ModelCard.TitleCard.LengthCtl) : GenerationGuard {
        var reached = false
            private set
        override fun step(text: String): GenerationGuard.Step {
            if (units(text) >= 2 * c.eosFrom) { reached = true; return GenerationGuard.Step(stop = true) }
            return GenerationGuard.Step()
        }
    }

    /** A code point the title may not hold (Hangul, Kana except ・ U+30FB, Cyrillic, Arabic, Thai, Devanagari, and
     *  their halfwidth / extension blocks). */
    fun foreign(c: Int): Boolean =
        c in 0xAC00..0xD7AF || c in 0x1100..0x11FF || c in 0x3130..0x318F || c in 0xA960..0xA97F || c in 0xD7B0..0xD7FF ||
            c in 0xFFA0..0xFFDC || c in 0x3040..0x309F || (c in 0x30A0..0x30FF && c != 0x30FB) ||
            c in 0x31F0..0x31FF || c in 0xFF66..0xFF9F || c in 0x0400..0x052F || c in 0x0600..0x06FF ||
            c in 0x0900..0x097F || c in 0x0E00..0x0E7F

    fun hasForeign(t: String): Boolean = t.codePoints().anyMatch(::foreign)

    /** A token text starting (after its leading spaces) with one of [connectors]. */
    fun startsWithConnector(t: String, connectors: List<String>): Boolean {
        val s = t.trimStart(' ')
        return s.isNotEmpty() && connectors.any { s.startsWith(it) }
    }
}
