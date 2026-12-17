package studio.primeminutes.core.alerts

import studio.primeminutes.core.events.TranscriptEvent
import java.text.Normalizer
import java.util.Locale

/**
 * Name and keyword alerts while recording (#53): finds the user's words in the live transcript as its
 * lines settle. Pure (no Android, no model), one instance per recording, fed every snapshot.
 *
 * - Only the first `stable` lines of a snapshot are read. They no longer change, so a line alerts at
 *   most once, after the live speaker delay (TranscriptionConfig.speakerDelaySec), never on a guess.
 * - Snapshots are replace-all: the lines already read are remembered (a watermark), so a stable prefix
 *   repeated by every later snapshot is not read again.
 * - [end] marks the capture over. The engine's last snapshot re-attributes the whole talk and can move
 *   line boundaries: nothing in it alerts (not even the tail that was still provisional).
 * - Text is compared folded on both sides ([fold]: 繁/简 → one script, PeopleStore.fold in the app),
 *   ignoring case and full-width forms, so 預算 finds 预算 and LUIGI finds luigi. A word that starts or
 *   ends with a Latin letter or digit matches whole words only on that side ("art" is not in "start");
 *   Chinese is written without spaces, so a Han word matches anywhere.
 * - The same word does not alert again within [repeatSec] of meeting time (the lines' start times):
 *   that also keeps a line the final pass re-cut from alerting twice.
 */
class KeywordAlertMatcher(
    private val fold: (String) -> String = { it },
    private val repeatSec: Double = REPEAT_SEC,
) {
    /** A settled line holding one or more of the words: [keywords] as the user typed them. */
    data class Hit(val keywords: List<String>, val index: Int, val startSec: Double, val text: String)

    /** One watched word: [key] is its folded form; [wordStart]/[wordEnd]: that edge needs a word boundary. */
    private class Term(val word: String, val key: String, val wordStart: Boolean, val wordEnd: Boolean)

    private var input: List<String> = emptyList()
    private var terms: List<Term> = emptyList()
    /** Stable lines already read. */
    private var scanned = 0
    private var ended = false
    /** Folded word → start (s) of the line it last alerted on. */
    private val lastAt = HashMap<String, Double>()

    /** Some word is watched and the capture is still going. */
    val active: Boolean get() = terms.isNotEmpty() && !ended

    /**
     * The words to watch for (the name first), as they are in Settings now. Cheap when unchanged, so it
     * can be called with every snapshot: an edit made mid-recording applies to the lines settling after.
     */
    fun setKeywords(words: List<String>) {
        if (words == input) return
        input = words.toList()
        terms = words.mapNotNull { w ->
            val word = w.trim()
            val key = normalize(word, fold)
            if (key.isEmpty()) null else Term(word, key, isWordChar(key.first()), isWordChar(key.last()))
        }.distinctBy { it.key }
    }

    /** The lines of a snapshot that settled since the last call → the alerts they raise (in order). */
    fun scan(utterances: List<TranscriptEvent.Utterance>, stable: Int): List<Hit> {
        if (ended) return emptyList()
        val upTo = minOf(stable, utterances.size)
        if (upTo <= scanned) return emptyList()
        val from = scanned
        // Advanced even with no word set: a word added later watches the lines to come, not the past.
        scanned = upTo
        if (terms.isEmpty()) return emptyList()
        val out = ArrayList<Hit>()
        for (i in from until upTo) {
            val u = utterances[i]
            val text = normalize(u.text, fold)
            val found = terms.filter { t -> contains(text, t) && rested(t, u.startSec) }
            if (found.isEmpty()) continue
            for (t in found) lastAt[t.key] = u.startSec
            out += Hit(found.map { it.word }, i, u.startSec, u.text)
        }
        return out
    }

    /** The capture is over: this and every later snapshot (the final re-attribution) raise nothing. */
    fun end() { ended = true }

    private fun rested(t: Term, at: Double): Boolean =
        lastAt[t.key]?.let { kotlin.math.abs(at - it) >= repeatSec } ?: true

    private fun contains(text: String, t: Term): Boolean {
        var from = 0
        while (true) {
            val i = text.indexOf(t.key, from)
            if (i < 0) return false
            val end = i + t.key.length
            val startOk = !t.wordStart || i == 0 || !isWordChar(text[i - 1])
            val endOk = !t.wordEnd || end == text.length || !isWordChar(text[end])
            if (startOk && endOk) return true
            from = i + 1
        }
    }

    companion object {
        /** The same word does not alert again within this much meeting time (to tune on phones). */
        const val REPEAT_SEC = 30.0

        /** What the user typed in Settings → words: one per line, or separated by commas or semicolons
         *  (ASCII, full-width, or the ideographic 、). Trimmed, blanks and repeats dropped. */
        fun parse(text: String): List<String> =
            text.split('\n', ',', '，', '、', ';', '；').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        /** Index of the line a jump to [sec] (a line's start) lands on: the last line starting at or
         *  before it; -1 when there is none yet. */
        fun lineAt(utterances: List<TranscriptEvent.Utterance>, sec: Double): Int {
            var best = -1
            for (i in utterances.indices) {
                if (utterances[i].startSec <= sec + 1e-3) best = i else break
            }
            return if (best < 0 && utterances.isNotEmpty()) 0 else best
        }

        /** Compatibility forms (full-width Latin) → plain, [fold] (繁/简), lower case, runs of spaces as one,
         *  and no space between two CJK characters (the recognizer may space them; Chinese is not). */
        internal fun normalize(s: String, fold: (String) -> String): String {
            val n = fold(Normalizer.normalize(s, Normalizer.Form.NFKC)).lowercase(Locale.ROOT)
            val sb = StringBuilder(n.length)
            var space = false
            for (c in n) {
                if (c.isWhitespace()) { if (sb.isNotEmpty()) space = true; continue }
                if (space && !(isCjk(sb.last()) && isCjk(c))) sb.append(' ')
                space = false
                sb.append(c)
            }
            return sb.toString()
        }

        /** A letter or digit of a script written with spaces between words. */
        private fun isWordChar(c: Char): Boolean = Character.isLetterOrDigit(c) && !isCjk(c)

        private fun isCjk(c: Char): Boolean = when (Character.UnicodeScript.of(c.code)) {
            Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL -> true
            else -> false
        }
    }
}
