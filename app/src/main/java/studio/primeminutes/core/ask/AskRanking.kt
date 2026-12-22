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
    /**
     * Words of a question that name nothing, in both scripts (questions arrive folded to Simplified,
     * tests pass either): a CJK run is cut around them.
     */
    private val ASKING = listOf(
        "多少钱", "多少", "什么时候", "什么时间", "什么地方", "什么", "为什么", "怎么样", "怎么办", "怎么", "怎样", "如何", "有没有", "是不是", "可不可以", "能不能",
        "可以", "是否", "大约要", "大概要", "大约", "大概", "哪一个", "哪一些", "哪些", "哪个", "哪里", "哪场", "为何", "何时", "请问", "一下", "一天", "我们", "他们",
        "这场会议", "这场", "那个", "这个", "会议中", "会议里", "会议", "讨论", "提到", "谈到", "时候", "几个", "最近", "目前", "接下来", "负责", "决定", "重要", "待办",
        "事项", "事情", "问题", "没有", "解决", "完成", "话题", "一再", "出现", "需要", "应该", "关于", "内容", "大家", "公司", "部门", "时间", "地点", "进度", "结论", "日期", "金额",
        "多少錢", "什麼時候", "什麼時間", "什麼地方", "什麼", "為什麼", "怎麼樣", "怎麼辦", "怎麼", "怎樣", "有沒有", "能不能", "大約要", "大約", "哪場", "哪個", "哪裡", "為何", "何時", "請問", "我們", "他們",
        "這場會議", "這場", "那個", "這個", "會議中", "會議裡", "會議", "討論", "談到", "時候", "幾個", "接下來", "負責", "決定", "待辦", "事項", "問題", "沒有", "解決", "話題", "出現", "應該", "關於", "內容", "時間", "地點", "進度", "結論", "金額",
    )
    /** Particles and question characters a name does not hold: a run is cut at them too. */
    private val CUT = "的了是有还還在会會要做谁誰哪几幾何吗嗎呢吧啊么麼什怎没沒由之这這那我你他她们們也都".toSet()
    /** English question and meeting words that are no identifier. */
    private val LATIN_STOP = """
        about above action actions after again against also amount amounts answer anything because been before being below between both
        brief budget came come comes coming could date dates decide decided decision decisions describe detail details discuss discussed
        discussion does doing done during each explain from further gave give given gives have having here into item items
        just keep keeps kept last latest list made main make makes many meeting meetings mention mentioned mentions more
        most much need needs next only open other ours over owner owners owns please point points propose proposed question
        questions recent recently said same says should some someone something still such suggest suggested summarize
        summary take takes talk talked talking tell than that their them then there these they thing things think this
        those through told topic topics under unresolved until very want wants were what when where whether which while
        whom whose will with within would your yours
    """.split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()

    internal fun han(c: Char) = c in '一'..'鿿' || c in '㐀'..'䶿' || c in '豈'..'﫿'

    /** The Latin (and digit) words of a text; Han characters and punctuation separate them. */
    private fun latinWords(text: String): List<String> =
        text.split(Regex("[^\\p{L}\\p{N}]+|\\p{IsHan}+")).filter { it.isNotEmpty() }

    /** The question cut at its question words and particles, `|` between the pieces. */
    private fun cut(question: String): String {
        var q = question.lowercase()
        for (w in ASKING) q = q.replace(w, "|")
        return String(CharArray(q.length) { if (q[it] in CUT) '|' else q[it] })
    }

    private fun latinAnchors(q: String) = latinWords(q).filter { it.length >= 4 && it !in LATIN_STOP }.distinct()

    /** Whether a passage holds [anchor]: a CJK run anywhere, a Latin identifier as a whole word. */
    private fun holds(text: String, anchor: String): Boolean =
        if (anchor.any(::han)) text.contains(anchor) else anchor in latinWords(text.lowercase())

    /** Whether any distinctive string of the [question] appears in [texts], rare or not. */
    private fun mentioned(question: String, texts: List<String>): Boolean {
        val q = cut(question)
        if (latinAnchors(q).any { w -> texts.any { holds(it, w) } }) return true
        return q.split(Regex("[^\\p{IsHan}]+")).any { run ->
            run.windowed(ANCHOR_MIN).any { g -> texts.any { it.contains(g) } }
        }
    }

    /**
     * The CJK run of the [question] (at least [ANCHOR_MIN] characters) or Latin identifier (4 or
     * more) found verbatim in the fewest of [texts], but in at least one and in no more than a
     * quarter of them (3 at least); null when there is none. Both sides are folded by the caller.
     */
    fun anchor(question: String, texts: List<String>): String? {
        val q = cut(question)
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
        for (w in latinAnchors(q)) {
            val n = texts.count { holds(it, w) }
            if (n in 1..limit) found[w] = n
        }
        return found.entries.minWithOrNull(compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key.length })?.key
    }

    /**
     * [ranked] with up to [ANCHOR_SEEDS] passages containing the question's [anchor] moved to the front,
     * in [keywordOrder] (BM25). The [routed] meetings' passages are tried first; the others are only
     * looked at when the routed ones hold nothing of the question. [fold] normalizes case and script.
     */
    fun anchored(
        question: String, ranked: List<AskEngine.Excerpt>, keywordOrder: List<AskEngine.Excerpt>, fold: (String) -> String,
        routed: (AskEngine.Excerpt) -> Boolean = { true },
    ): List<AskEngine.Excerpt> {
        val folded = ranked.associateWith { fold(it.text) }
        val q = fold(question)
        val inRoute = ranked.filter(routed)
        val pool = if (mentioned(q, inRoute.map { folded.getValue(it) })) inRoute else ranked.filterNot(routed)
        val a = anchor(q, pool.map { folded.getValue(it) }) ?: return ranked
        val order = keywordOrder.withIndex().associate { (i, x) -> (x.entry.id to x.at) to i }
        val lead = pool.filter { holds(folded.getValue(it), a) }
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

    private val CJK_ASKING = listOf("的", "吗", "嗎", "什么", "什麼", "多少", "谁", "誰", "哪", "怎", "几", "幾", "呢", "如何", "是否")

    /**
     * A question put in English. Two Han characters or more make it Chinese when a Chinese question
     * word is among them or they outnumber the Latin words (「LiteRT 的預算是多少？」); a CJK name in
     * an English sentence does not.
     */
    fun englishQuestion(question: String): Boolean {
        val han = question.count(::han)
        if (han >= 2 && (CJK_ASKING.any { it in question } || han >= latinWords(question).size)) return false
        return asciiShare(question) >= 0.6f || (han > 0 && latinWords(question).size > han)
    }

    /**
     * Word (BM25) matches join the ranking when they mean something: a Chinese question, an English one
     * over mostly non-Chinese passages, or no dense ranking to stand on (iOS `usesKeywords`).
     */
    fun usesKeywords(english: Boolean, densePassages: List<String>): Boolean =
        !english || densePassages.isEmpty() || densePassages.count { t -> t.any(::han) } * 2 < densePassages.size

    /** The share of the excerpt budget summary notes may take under an English question. */
    const val EN_NOTE_SHARE = 0.15f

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
     * widened by [RADIUS] utterances, overlapping ranges of a meeting merged; best first. [only]
     * (meeting, utterance) limits the hits, e.g. to a named speaker's lines, unless none of them match.
     */
    fun englishSpans(question: String, meetings: List<List<String>>, only: ((Int, Int) -> Boolean)? = null): List<Span> {
        val at = ArrayList<Pair<Int, Int>>()
        val docs = ArrayList<Keywords.Doc>()
        meetings.forEachIndexed { m, utts -> utts.forEachIndexed { i, t -> at += m to i; docs += Keywords.doc(englishTerms(t)) } }
        val scores = Keywords.score(englishTerms(question), docs)
        val matching = docs.indices.filter { scores[it] > 0f }
        val theirs = if (only == null) emptyList() else matching.filter { only(at[it].first, at[it].second) }
        val hits = theirs.ifEmpty { matching }.sortedByDescending { scores[it] }.take(TOP_HITS)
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
