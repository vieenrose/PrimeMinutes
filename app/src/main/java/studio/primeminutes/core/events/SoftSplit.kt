package studio.primeminutes.core.events

/**
 * Two consecutive transcript turns that cut one utterance in two: the screen marks the first with a
 * soft "…". Display only; the stored and exported text never changes.
 */
object SoftSplit {
    const val MAX_GAP_S = 0.25
    const val MARK = "…"

    /** [text] stops on a word or a Han character (no punctuation) and the next turn follows at once. */
    fun continues(text: String, endSec: Double, nextStartSec: Double): Boolean {
        val last = text.trimEnd().lastOrNull() ?: return false
        return last.isLetterOrDigit() && nextStartSec - endSec < MAX_GAP_S
    }

    fun continues(utterances: List<TranscriptEvent.Utterance>, i: Int): Boolean {
        val u = utterances.getOrNull(i) ?: return false
        val next = utterances.getOrNull(i + 1) ?: return false
        return u.speaker == next.speaker && continues(u.text, u.endSec, next.startSec)
    }
}
