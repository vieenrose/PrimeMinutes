package studio.primeminutes.core.ask

import studio.primeminutes.core.embed.Keywords

/**
 * Two corrections of the dense + keyword fusion, both pure:
 * - [anchored]: a passage carrying a rare CJK name of the question verbatim (「轟趴館」) leads, since
 *   rank fusion put passages found by both lists ahead of the one keyword hit that answers.
 * - English questions on an English transcript: [englishSpans] ranks the transcript's own utterances
 *   by BM25 (4-letter prefixes and their bigrams), each hit with its neighbours.
 */
object AskRanking {
    // ---- CJK anchors ----

    private const val ANCHOR_MIN = 3
    private const val ANCHOR_SEEDS = 2
    /** Question phrases that look like names to a substring search (Simplified, as folded). */
    private val ASKING = listOf("多少钱", "什么时候", "什么时间", "为什么", "怎么样", "怎么办", "有没有", "是不是", "可不可以", "能不能", "大约要", "大概要", "大约多少", "大概多少", "什么地方", "哪一个", "哪一些", "这场会议", "会议中", "会议里")

    private fun han(c: Char) = c in '一'..'鿿' || c in '㐀'..'䶿' || c in '豈'..'﫿'

    /**
     * The CJK run of the [question] (at least [ANCHOR_MIN] characters) found verbatim in the fewest of
     * [texts], but in at least one and in no more than a quarter of them (3 at least); null when there
     * is none. Both sides are folded by the caller.
     */
    fun anchor(question: String, texts: List<String>): String? {
        var q = question
        for (w in ASKING) q = q.replace(w, "|")
        val limit = maxOf(3, texts.size / 4)
        val found = LinkedHashMap<String, Int>()
        var covered = 0   // runs inside a longer run already found are not names of their own
        for (i in q.indices) {
            var j = i
            var best: String? = null
            var count = 0
            while (j < q.length && han(q[j])) {
                val s = q.substring(i, j + 1)
                val n = texts.count { it.contains(s) }
                if (n == 0) break
                if (s.length >= ANCHOR_MIN) { best = s; count = n }
                j++
            }
            if (best != null && i + best.length > covered) {
                covered = i + best.length
                if (count <= limit) found[best] = count
            }
        }
        return found.entries.minWithOrNull(compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key.length })?.key
    }

    /**
     * [ranked] with up to [ANCHOR_SEEDS] passages containing the question's [anchor] moved to the front,
     * in [keywordOrder] (BM25). [fold] normalizes case and script.
     */
    fun anchored(
        question: String, ranked: List<AskEngine.Excerpt>, keywordOrder: List<AskEngine.Excerpt>, fold: (String) -> String,
    ): List<AskEngine.Excerpt> {
        val folded = ranked.associateWith { fold(it.text) }
        val a = anchor(fold(question), folded.values.toList()) ?: return ranked
        val order = keywordOrder.withIndex().associate { (i, x) -> (x.entry.id to x.at) to i }
        val lead = ranked.filter { folded.getValue(it).contains(a) }
            .sortedBy { order[it.entry.id to it.at] ?: Int.MAX_VALUE }
            .take(ANCHOR_SEEDS)
        return lead + ranked.filter { it !in lead }
    }

    // ---- English transcripts ----

    const val TOP_HITS = 12
    const val RADIUS = 2
    /** The share of the excerpt budget the English transcript hits fill before the fused passages. */
    const val EN_SHARE = 0.85f

    private val STOP = setOf(
        "the", "and", "for", "are", "was", "were", "what", "when", "where", "who", "whom", "why", "how", "did", "does",
        "do", "is", "in", "on", "of", "to", "a", "an", "it", "that", "this", "with", "about", "from", "be", "been",
        "they", "them", "their", "we", "you", "i", "he", "she", "at", "by", "or", "as", "was", "will", "would",
        "can", "could", "should", "any", "there", "meeting", "say", "said", "says", "much", "many", "which",
    )

    private fun asciiShare(text: String): Float {
        var letters = 0
        var ascii = 0
        for (c in text) if (c.isLetter()) { letters++; if (c.code < 128) ascii++ }
        return if (letters == 0) 0f else ascii.toFloat() / letters
    }

    fun englishQuestion(question: String): Boolean = asciiShare(question) >= 0.6f

    fun englishTranscript(texts: List<String>): Boolean = texts.isNotEmpty() && asciiShare(texts.joinToString(" ")) >= 0.5f

    private fun words(text: String): List<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 && it !in STOP }

    /** 4-letter prefixes and the bigrams of neighbouring ones, as one text [Keywords] can count. */
    internal fun englishTerms(text: String): String {
        val w = words(text).map { it.take(4) }
        return (w + w.zipWithNext { a, b -> "${a}x$b" }).joinToString(" ")
    }

    /** A hit's utterance range ([a]..[b]) in meeting [meeting] of the list given, with its BM25 score. */
    data class Span(val meeting: Int, val a: Int, val b: Int, val score: Float)

    /**
     * The [TOP_HITS] utterances of [meetings] matching [question] best (BM25 over all of them), each
     * widened by [RADIUS] utterances, overlapping ranges of a meeting merged; best first.
     */
    fun englishSpans(question: String, meetings: List<List<String>>): List<Span> {
        val at = ArrayList<Pair<Int, Int>>()
        val docs = ArrayList<Keywords.Doc>()
        meetings.forEachIndexed { m, utts -> utts.forEachIndexed { i, t -> at += m to i; docs += Keywords.doc(englishTerms(t)) } }
        val scores = Keywords.score(englishTerms(question), docs)
        val hits = docs.indices.filter { scores[it] > 0f }.sortedByDescending { scores[it] }.take(TOP_HITS)
        val out = ArrayList<Span>()
        for (h in hits) {
            val (m, i) = at[h]
            var s = Span(m, maxOf(0, i - RADIUS), minOf(meetings[m].lastIndex, i + RADIUS), scores[h])
            val near = out.filter { it.meeting == m && it.a <= s.b + 1 && it.b >= s.a - 1 }
            if (near.isNotEmpty()) {
                s = Span(m, minOf(s.a, near.minOf { it.a }), maxOf(s.b, near.maxOf { it.b }), maxOf(s.score, near.maxOf { it.score }))
                val place = near.minOf { out.indexOf(it) }
                out.removeAll(near.toSet())
                out.add(place.coerceAtMost(out.size), s)
            } else out += s
        }
        return out
    }

    /**
     * [primary] up to [share] of [budget] (priced by [price]), then [rest], then what is left of
     * [primary]: [AskEngine.select] takes them in this order while the budget lasts.
     */
    fun <T> lead(primary: List<T>, rest: List<T>, budget: Int, share: Float, price: (T) -> Int): List<T> {
        var used = 0
        var n = 0
        while (n < primary.size) {
            used += price(primary[n])
            if (used > budget * share && n > 0) break
            n++
        }
        return primary.take(n) + rest + primary.drop(n)
    }
}
