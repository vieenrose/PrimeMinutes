package studio.primeminutes.core.text

/**
 * "Find and replace" inside one meeting: where a text occurs, and what a line becomes once the
 * chosen occurrences are replaced. Pure text (no state, no UI); the iPhone's FindReplace.swift
 * follows the same rules, line for line.
 *
 * Never matched: a time tag ("[12:34]", also lists and ranges — the links of the summary) and a
 * speaker mark of the generated texts ("S2", shown as the speaker's name; see SpeakerRefs).
 */
object FindReplace {
    enum class Field { TRANSCRIPT, TITLE, SUMMARY, ACTIONS }

    /** One searchable text: a transcript line ([line] = its index), or a whole title / summary / list (0). */
    data class Source(val field: Field, val line: Int, val text: String)

    /** An occurrence: [start] until [end] of its source's text. */
    data class Match(val field: Field, val line: Int, val start: Int, val end: Int)

    /** The occurrences, and how many only count when words may be split (inside a longer Latin word). */
    data class Found(val matches: List<Match>, val insideWords: Int)

    private val TIME_TAG = Regex("""[\[［](?=[^\]］]*[:：])[0-9:：\s,，、;；\-–~～]+[\]］]""")
    private val SPEAKER_REF = Regex("(?<![A-Za-z0-9_])S\\d{1,2}(?![A-Za-z0-9_])")

    /**
     * Every occurrence of [query] (letter case ignored), left to right, never overlapping. Without
     * [insideWords] a query that starts or ends with a Latin letter or digit only matches where the
     * word does too: "Ali" is not found in "Alipay".
     */
    fun find(sources: List<Source>, query: String, insideWords: Boolean = false): Found {
        val q = query.trim()
        if (q.isEmpty()) return Found(emptyList(), 0)
        val all = scan(sources, q, insideWords = true)
        val whole = if (isWord(q.first()) || isWord(q.last())) scan(sources, q, insideWords = false) else all
        return Found(if (insideWords) all else whole, all.size - whole.size)
    }

    /**
     * [find] on what the screen shows: [query] as typed, else as the screen's Chinese script writes it
     * ([toScreen]) — "语音" typed over a Traditional transcript finds "語音".
     */
    fun findShown(sources: List<Source>, query: String, insideWords: Boolean, toScreen: (String) -> String): Found {
        val typed = find(sources, query, insideWords)
        if (typed.matches.isNotEmpty() || typed.insideWords > 0 || query.isBlank()) return typed
        val shown = toScreen(query)
        return if (shown == query) typed else find(sources, shown, insideWords)
    }

    /** A match with the words around it on its own line, for one preview row. */
    data class Context(val before: String, val hit: String, val after: String)

    /** The Markdown marks of a summary (heading, bullet, bold) are left out; a long run before the match is cut. */
    fun context(text: String, m: Match, before: Int = 24): Context {
        val from = if (m.start == 0) 0 else text.lastIndexOf('\n', m.start - 1) + 1
        val to = text.indexOf('\n', m.end).let { if (it < 0) text.length else it }
        val plain = m.field == Field.SUMMARY || m.field == Field.ACTIONS
        fun clean(t: String) = if (plain) t.replace("**", "") else t
        var b = clean(text.substring(from, m.start))
        if (plain) b = b.replace(LINE_MARK, "")
        if (b.length > before) {
            var cut = b.length - before
            if (b[cut].isLowSurrogate()) cut++
            b = "…" + b.substring(cut)
        }
        return Context(b, text.substring(m.start, m.end), clean(text.substring(m.end, to)))
    }

    private val LINE_MARK = Regex("""^\s*(?:#{1,6}\s+|[-*•]\s+)""")

    private fun scan(sources: List<Source>, q: String, insideWords: Boolean): List<Match> {
        val out = ArrayList<Match>()
        for (src in sources) {
            val t = src.text
            var i = t.indexOf(q, 0, ignoreCase = true)
            if (i < 0) continue
            val kept = protectedRanges(src)
            while (i >= 0) {
                val end = i + q.length
                val ok = kept.none { it.first < end && i <= it.last } && !(end < t.length && isMark(t[end])) &&
                    !splitsPair(t, i) && !splitsPair(t, end) &&
                    (insideWords || (!splitsWord(t, i) && !splitsWord(t, end)))
                if (ok) out += Match(src.field, src.line, i, end)
                i = t.indexOf(q, if (ok) end else i + 1, ignoreCase = true)
            }
        }
        return out
    }

    /** [text] with each of [matches] (all in this text, in order, not overlapping) replaced by [replacement], as typed. */
    fun replace(text: String, matches: List<Match>, replacement: String): String = buildString {
        var at = 0
        for (m in matches) { append(text, at, m.start); append(replacement); at = m.end }
        append(text, at, text.length)
    }

    private fun protectedRanges(s: Source): List<IntRange> =
        TIME_TAG.findAll(s.text).map { it.range }.toList() +
            if (s.field == Field.TRANSCRIPT) emptyList() else SPEAKER_REF.findAll(s.text).map { it.range }.toList()

    /** Position [i] is inside a run of Latin letters and digits. */
    private fun splitsWord(t: String, i: Int) = i > 0 && i < t.length && isWord(t[i - 1]) && isWord(t[i])
    private fun splitsPair(t: String, i: Int) = i > 0 && i < t.length && t[i - 1].isHighSurrogate() && t[i].isLowSurrogate()

    private fun isMark(c: Char) = c in '\u0300'..'\u036F'
    private fun isWord(c: Char) = c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || isMark(c) ||
        (c in '\u00C0'..'\u024F' && c != '\u00D7' && c != '\u00F7') || c in '\u1E00'..'\u1EFF' ||
        c in '\uFF10'..'\uFF19' || c in '\uFF21'..'\uFF3A' || c in '\uFF41'..'\uFF5A'
}
