package studio.primeminutes.core.audio

/** 跳過靜音: the silent stretches between utterances that playback jumps over. */
object SkipSilence {
    const val MIN_GAP_MS = 1200
    /** Kept on both sides of a gap: a word's tail, and a pre-roll before the next one. */
    const val PAD_MS = 300

    /** While the playhead is in [fromMs, toMs), it moves to [toMs]. */
    data class Jump(val fromMs: Int, val toMs: Int)

    /** From utterance spans in milliseconds (any order, may overlap). The end of the file is left alone. */
    fun jumps(spans: List<Pair<Int, Int>>): List<Jump> {
        val out = ArrayList<Jump>()
        var end = 0
        for ((start, stop) in spans.sortedBy { it.first }) {
            if (start - end > MIN_GAP_MS) out += Jump(if (end == 0) 0 else end + PAD_MS, start - PAD_MS)
            end = maxOf(end, stop)
        }
        return out
    }

    fun at(jumps: List<Jump>, positionMs: Int): Jump? = jumps.firstOrNull { positionMs >= it.fromMs && positionMs < it.toMs }

    /**
     * Decides when to jump, once per gap. A video seek can land before the target (and the gaps move
     * while a meeting is still being transcribed), so a jumped stretch is not asked again until
     * playback has passed it, or the user seeks ([reset]).
     */
    class Skipper {
        private var done: Jump? = null

        /** The gap to jump now, or null. [suppressed]: a short preview is playing and must stay put. */
        fun next(jumps: List<Jump>, positionMs: Int, suppressed: Boolean = false): Jump? {
            // PAD_MS past the target: a seeking player already reports the target as its position.
            done?.let { if (positionMs >= it.toMs + PAD_MS) done = null }
            if (suppressed) return null
            val gap = at(jumps, positionMs) ?: return null
            // The same stretch, even when a later transcript update moved its edges.
            done?.let { if (gap.fromMs < it.toMs && gap.toMs <= it.toMs + PAD_MS) return null }
            done = gap
            return gap
        }

        fun reset() { done = null }
    }
}
