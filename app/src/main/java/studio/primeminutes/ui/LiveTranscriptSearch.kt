package studio.primeminutes.ui

import java.util.BitSet
import kotlin.math.abs

/**
 * Find in the live transcript (capture screen, #54): the pure part, tested on the JVM. Text only, no
 * model, so it runs on every supported phone.
 *
 * Matching ignores case and the Han script: the lines and the query both go through the script fold
 * (`PeopleStore.fold`, 繁 → 简) and lower case, one code point at a time, so a 繁體 query finds 简体
 * words and the other way round. Per code point, not per phrase: the folded query is then found in a
 * folded line whatever surrounds it (phrase rules rewrite by context), and every folded character
 * knows the displayed character it came from. The fold can change lengths (the T→S table writes 嗰
 * as the supplementary 𠮶 and 𡻕 as 岁), and highlights are drawn on the displayed text.
 *
 * Lines arrive in replace-all snapshots. A line's fold is kept until its text changes, so a snapshot
 * costs the provisional tail and the new lines, never the whole transcript. The current match keeps
 * its identity across snapshots: new matches change the count, not the match on screen.
 */
class LiveTranscriptSearch(script: (String) -> String) {
    private val fold = CodePointFold(script)
    private val lines = ArrayList<Line>()
    private class Line(val text: String, val folded: FoldedLine) {
        var query: String? = null
        var hits: List<LiveHit> = emptyList()
    }

    /** The query as matched: trimmed (a keyboard suggestion adds a trailing space), then folded. */
    var query: String = ""
        private set

    /** Lines folded so far: a line is folded again only when its text changed. */
    var folds: Int = 0
        private set

    private var anchor: Anchor? = null
    /** A new query: the next [result] picks the last match at or above this line. */
    private var pickFrom: Int? = null
    private var last: LiveSearchResult = LiveSearchResult.NONE

    /**
     * A new query. The current match becomes the last one at or above line [fromLine] (the bottom of
     * the view: what was just said), else the first one below it. False when the query matches as
     * before (only spaces around it changed): the current match stays.
     */
    fun setQuery(raw: String, fromLine: Int): Boolean {
        val q = fold.fold(raw.trim())
        if (q == query) return false   // e.g. a trailing space: the current match stays
        query = q
        anchor = null
        pickFrom = fromLine
        return true
    }

    /**
     * The matches in [texts] (the displayed lines, in order), and which one is current: the same
     * match as before the snapshot when it is still there, else the one nearest to where it was.
     */
    fun result(texts: List<String>): LiveSearchResult {
        if (query.isEmpty()) return LiveSearchResult.NONE.also { last = it }
        val changed = sync(texts)
        val hits = if (!changed && last.query == query) last.hits else lines.flatMap { it.hits }
        return LiveSearchResult(hits, resolve(hits), query).also { last = it }
    }

    /** The next match (wraps around); [result] reports it. */
    fun next() = step(1)

    /** The previous match (wraps around); [result] reports it. */
    fun prev() = step(-1)

    private fun step(delta: Int) {
        val r = last
        if (r.hits.isEmpty()) return
        pickFrom = null
        val i = (r.current.coerceAtLeast(0) + delta).mod(r.hits.size)
        anchor = anchorOf(r.hits[i])
        last = LiveSearchResult(r.hits, i, r.query)   // two taps before the screen catches up step twice
    }

    /** Fold the lines whose text changed and match the query in them. True when any line's matches changed. */
    private fun sync(texts: List<String>): Boolean {
        var changed = false
        for (i in texts.indices) {
            val t = texts[i]
            val l = lines.getOrNull(i)
            if (l != null && (l.text === t || l.text == t)) {
                if (l.query != query) { l.hits = l.folded.hits(i, query); l.query = query; changed = true }
                continue
            }
            val nl = Line(t, fold.line(t)).also { it.hits = it.folded.hits(i, query); it.query = query }
            folds++
            if (l == null) lines.add(nl) else lines[i] = nl
            changed = true
        }
        if (lines.size > texts.size) { lines.subList(texts.size, lines.size).clear(); changed = true }
        return changed
    }

    private fun resolve(hits: List<LiveHit>): Int {
        if (hits.isEmpty()) return -1   // keep the anchor (or the pending pick) for when matches come back
        val from = pickFrom ?: if (anchor == null) Int.MAX_VALUE else null
        if (from != null) {
            pickFrom = null
            val i = hits.indexOfLast { it.line <= from }.coerceAtLeast(0)
            anchor = anchorOf(hits[i])
            return i
        }
        val a = anchor!!
        // The same match: its line still reads the same up to the match's end.
        if (lines.getOrNull(a.hit.line)?.text?.startsWith(a.prefix) == true) {
            val i = hits.binarySearch { compareValuesBy(it, a.hit, LiveHit::line, LiveHit::start) }
            if (i >= 0) return i
        }
        // The line was rewritten (a provisional line split or merged, the final re-attribution): the
        // match nearest to where the current one was, read as one text. It becomes the current one.
        val starts = lineStarts()
        var best = 0
        var bestD = Long.MAX_VALUE
        for ((i, h) in hits.withIndex()) {
            val d = abs(starts[h.line] + h.start - a.offset)
            if (d < bestD) { best = i; bestD = d }
        }
        anchor = anchorOf(hits[best])
        return best
    }

    /** Where each line starts in the transcript read as one text (one separator between lines). */
    private fun lineStarts(): LongArray {
        val out = LongArray(lines.size + 1)
        for (i in lines.indices) out[i + 1] = out[i] + lines[i].text.length + 1
        return out
    }

    private fun anchorOf(h: LiveHit): Anchor {
        var offset = h.start.toLong()
        for (i in 0 until h.line) offset += lines[i].text.length + 1
        return Anchor(h, lines[h.line].text.substring(0, h.end), offset)
    }

    /** The current match's identity: the match, its line up to the match's end, its offset in the transcript. */
    private class Anchor(val hit: LiveHit, val prefix: String, val offset: Long)

    companion object {
        /** The LazyColumn item showing transcript line [line]: an optional notice row comes first. */
        fun itemOf(line: Int, notice: Boolean): Int = line + if (notice) 1 else 0

        /** The transcript line an item shows; the notice row reads as line 0, the end spacer as the last line. */
        fun lineOf(item: Int, notice: Boolean, lineCount: Int): Int =
            (item - if (notice) 1 else 0).coerceIn(0, maxOf(lineCount - 1, 0))
    }
}

/** A match: characters [start, end) of line [line]'s displayed text. */
data class LiveHit(val line: Int, val start: Int, val end: Int)

/** The matches of one query, in transcript order, and the current one (-1 = none). */
class LiveSearchResult(val hits: List<LiveHit>, val current: Int, internal val query: String = "") {
    val count: Int get() = hits.size
    val currentHit: LiveHit? get() = hits.getOrNull(current)

    /** The matches in line [line]. */
    fun hitsIn(line: Int): List<LiveHit> {
        var lo = 0
        var hi = hits.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (hits[mid].line < line) lo = mid + 1 else hi = mid }
        var end = lo
        while (end < hits.size && hits[end].line == line) end++
        return if (end == lo) emptyList() else hits.subList(lo, end)
    }

    companion object {
        val NONE = LiveSearchResult(emptyList(), -1)
    }
}

/**
 * A line folded for matching: queries are found in [folded], and each folded character maps back to
 * the displayed character (code point) it came from. Null maps = one to one, the usual case; only a
 * code point whose fold has another width needs them.
 */
class FoldedLine internal constructor(
    val text: String,
    val folded: String,
    private val starts: IntArray?,
    private val ends: IntArray?,
) {
    /** Where the displayed character behind folded character [k] starts. */
    fun sourceStart(k: Int): Int = starts?.get(k) ?: k

    /** Where the displayed character behind folded character [k] - 1 ends (the end of a folded range [.., k)). */
    fun sourceEnd(k: Int): Int = ends?.get(k - 1) ?: k

    /** Every match of the folded query [q] (non-overlapping, in order) as displayed ranges of line [line]. */
    fun hits(line: Int, q: String): List<LiveHit> {
        if (q.isEmpty()) return emptyList()
        var out: ArrayList<LiveHit>? = null
        var from = 0
        while (true) {
            val k = folded.indexOf(q, from)
            if (k < 0) break
            (out ?: ArrayList<LiveHit>(2).also { out = it }).add(LiveHit(line, sourceStart(k), sourceEnd(k + q.length)))
            from = k + q.length
        }
        return out ?: emptyList()
    }
}

/**
 * Folds text one code point at a time: the script fold, then lower case (per code point, so a capital
 * never changes width). Memoized: a transcript uses a few thousand distinct characters, so a line
 * costs a table lookup per character, not a dictionary pass.
 */
class CodePointFold(private val script: (String) -> String) {
    private val single = CharArray(0x10000)
    private val known = BitSet(0x10000)
    private val isSingle = BitSet(0x10000)
    /** Supplementary code points, and the BMP ones whose fold is not one BMP char. */
    private val other = HashMap<Int, String>()

    /** Distinct code points sent through the script fold. */
    var computed: Int = 0
        private set

    fun fold(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            append(cp, sb)
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    fun line(text: String): FoldedLine {
        val sb = StringBuilder(text.length)
        var starts: IntArray? = null
        var ends: IntArray? = null
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val w = Character.charCount(cp)
            val at = sb.length
            append(cp, sb)
            if (starts == null && sb.length - at != w) {
                // The first change of width: map explicitly from here (everything before was one to one).
                starts = IntArray(maxOf(text.length, sb.length) + 8) { it }
                ends = IntArray(starts.size) { it + 1 }
            }
            if (starts != null) {
                if (sb.length > starts.size) {
                    starts = starts.copyOf(sb.length * 2)
                    ends = ends!!.copyOf(sb.length * 2)
                }
                for (k in at until sb.length) { starts[k] = i; ends!![k] = i + w }
            }
            i += w
        }
        return FoldedLine(text, sb.toString(), starts, ends)
    }

    private fun append(cp: Int, sb: StringBuilder) {
        if (cp < 0x10000) {
            if (!known.get(cp)) compute(cp)
            if (isSingle.get(cp)) { sb.append(single[cp]); return }
        } else if (cp !in other) compute(cp)
        sb.append(other.getValue(cp))
    }

    private fun compute(cp: Int) {
        val src = String(Character.toChars(cp))
        val f = lower(script(src).ifEmpty { src })
        computed++
        if (cp < 0x10000) {
            known.set(cp)
            if (f.length == 1) { single[cp] = f[0]; isSingle.set(cp); return }
        }
        other[cp] = f
    }

    private fun lower(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            sb.appendCodePoint(Character.toLowerCase(cp))
            i += Character.charCount(cp)
        }
        return sb.toString()
    }
}
