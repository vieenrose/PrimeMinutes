package studio.primeminutes.core.reader

import studio.primeminutes.core.events.TranscriptEvent

/**
 * The pure parts of the one-pass summarizer ([OnePassLane], v6 models, integration note §12): the
 * stabilized-transcript watermark, the speaker-change part planner and the summary's post-processing
 * (meta cut, merge6, list strip). No model, no Android: unit-tested on the JVM.
 */
object OnePass {
    private const val MAX_HIGHLIGHTS = 8
    /** A mark this long after a part's last line still belongs to that line. */
    private const val HIGHLIGHT_TAIL_S = 15

    /** The priority note for the lines of [part] being spoken at a mark; null when none is. */
    fun highlightNote(part: List<Line>, marks: List<Double>): String? {
        if (part.isEmpty() || marks.isEmpty()) return null
        val first = part.minOf { it.startS }
        val last = part.maxOf { it.startS }
        val times = marks.filter { it >= first && it <= last + HIGHLIGHT_TAIL_S }
            .map { at -> part.filter { it.startS <= at }.maxOf { it.startS } }
            .distinct().take(MAX_HIGHLIGHTS)
        if (times.isEmpty()) return null
        return "（使用者在會議中標記了重點，摘要務必涵蓋這些時間的內容：" +
            times.joinToString("、") { "[${ReaderProtocol.formatTs(it)}]" } + "）\n"
    }


    /**
     * The watermark of the live transcript the one-pass lane has taken: utterances up to it are final
     * (the engine's [TranscriptEvent.UtteranceSnapshot.stable] index, and at least [provisionalSec]
     * behind the snapshot's live edge — speaker labels near the edge are revised for ~5–10 s). It only
     * moves forward: what was taken is never taken again, whatever later snapshots say about it.
     */
    class Watermark(private val provisionalSec: Double = 10.0) {
        /** Utterances taken so far (by index in the live snapshot). */
        var taken = 0
            private set
        /** End time of the last taken utterance: how the final, re-attributed transcript is joined. */
        var takenUntilSec = -1.0
            private set

        /** The utterances of [snap] that became final since the last call (in order; maybe none). */
        fun advance(snap: TranscriptEvent.UtteranceSnapshot): List<TranscriptEvent.Utterance> {
            val u = snap.utterances
            val edge = u.lastOrNull()?.endSec ?: return emptyList()
            var upto = snap.stable.coerceAtMost(u.size)
            while (upto > taken && u[upto - 1].endSec > edge - provisionalSec) upto--
            if (upto <= taken) return emptyList()
            val fresh = u.subList(taken, upto).toList()
            taken = upto
            takenUntilSec = fresh.last().endSec
            return fresh
        }

        /** Stop: the final transcript's utterances not taken yet (those starting after the watermark). */
        fun flush(final: List<TranscriptEvent.Utterance>): List<TranscriptEvent.Utterance> {
            val rest = final.filter { it.startSec >= takenUntilSec - 0.01 && (takenUntilSec < 0 || it.endSec > takenUntilSec) }
            taken += rest.size
            rest.lastOrNull()?.let { takenUntilSec = it.endSec }
            return rest
        }
    }

    /**
     * Where a part ends: the transcript is fed one speaker turn at a time ([lines] with their token
     * [sizes]); a part takes whole turns while they fit in [budget] tokens and ends at the last speaker
     * change that fits. A single turn longer than [budget] (a monologue) is cut inside, at the last
     * line that fits. Returns the part ranges, in order, covering every line.
     */
    fun planParts(lines: List<Line>, sizes: List<Int>, budget: Int): List<IntRange> {
        require(lines.size == sizes.size && budget > 0)
        val out = ArrayList<IntRange>()
        var start = 0
        var used = 0
        var lastTurn = -1            // index where the current speaker turn started (inside this part)
        var i = 0
        while (i < lines.size) {
            if (i > start && lines[i].speaker != lines[i - 1].speaker) lastTurn = i
            if (used + sizes[i] > budget && i > start) {
                // Cut at the last speaker change of this part; none (one turn so far): cut here.
                val cut = if (lastTurn > start) lastTurn else i
                out += start until cut
                start = cut; used = 0; lastTurn = -1
                i = start
                continue
            }
            used += sizes[i]
            i++
        }
        if (start < lines.size) out += start until lines.size
        return out
    }

    /** Upstream `split_plan`: the plan line (`# 計畫：…`) and the summary without it. */
    private val PLAN = Regex("""^\s*(# ?計畫[：:][^\n]*)\n+""")
    fun splitPlan(text: String): Pair<String?, String> {
        val m = PLAN.find(text) ?: return null to text
        return m.groupValues[1] to text.substring(m.range.last + 1).trim()
    }

    private val PLAN_LINE = Regex("""^\s*# ?計畫[：:]""")

    /**
     * A finished part's reply without the private notes the model sometimes writes after its minutes: whole lines
     * that are one bracketed note (`（註：…）`, either width of bracket and colon; the last line of the part may lack its closing bracket, cut
     * off by the token limit) and any `# 計畫：` line but the leading one ([splitPlan] takes that). Everything else,
     * a note inside a sentence included, is kept as is; without such a line [text] is returned untouched.
     * For storage and display only: the decoder and its guards work on the reply as generated.
     */
    fun stripSelfNotes(text: String): String {
        val lines = text.split('\n')
        val first = lines.indexOfFirst { it.isNotBlank() }
        val last = lines.indexOfLast { it.isNotBlank() }
        val out = ArrayList<String>(lines.size)
        var cut = false          // the lines just before were removed: no second blank line in their place
        var any = false
        for ((i, l) in lines.withIndex()) {
            if (isSelfNote(l.trim(), last = i == last) || (i != first && PLAN_LINE.containsMatchIn(l))) { cut = true; any = true; continue }
            if (cut && l.isBlank() && (out.isEmpty() || out.last().isBlank())) continue
            cut = false
            out += l
        }
        return if (any) out.joinToString("\n").trimEnd() else text
    }

    /** The model mixes full and half widths: all four openings count. */
    private val NOTE_START = Regex("""^[（(]註[：:]""")

    /** [line] is one note from its first bracket to the matching last one, or never closed on the [last] line. */
    private fun isSelfNote(line: String, last: Boolean): Boolean {
        if (!NOTE_START.containsMatchIn(line)) return false
        var depth = 0
        for ((i, c) in line.withIndex()) {
            if (c == '（' || c == '(') depth++
            else if ((c == '）' || c == ')') && --depth == 0) return i == line.lastIndex
        }
        return last
    }

    private val ANCHOR = Regex("""\s*\[[\d:, ]+\]""")

    /** Upstream `nch`: the reply's characters without the plan line and without `[m:ss]` anchors. */
    fun bodyChars(text: String): Int = ANCHOR.replace(splitPlan(text).second, "").length

    /** The number of plan items (`；` + 1), or 6 without a plan line: once the reply has that many `##`
     *  sections, a continuation may not open a new one. */
    fun planItems(text: String): Int = splitPlan(text).first?.let { it.count { c -> c == '；' } + 1 } ?: 6

    fun sectionCount(text: String): Int = Regex("""^##\s""", RegexOption.MULTILINE).findAll(splitPlan(text).second).count()

    /**
     * Upstream meta guard (onepass_summary.py, RD_MIN_META) on the text a min-length continuation appended:
     * on a match, keep [new] up to the last newline before it (nothing when there is none) and report the cut.
     */
    fun metaGuard(new: String, guard: Regex?): Pair<String, Boolean> {
        val m = guard?.find(new) ?: return new to false
        val nl = new.lastIndexOf('\n', m.range.first - 1)
        return (if (nl >= 0) new.substring(0, nl + 1).trimEnd() else "") to true
    }

    /** Trailing markdown dividers left by a meta cut (`---`, `***`, `___`). */
    fun dropDividers(text: String): String = Regex("""(?:\n\s*(?:-{3,}|\*{3,}|_{3,})\s*)+$""").replace(text.trimEnd(), "")

    private val LIST = Regex("""^\s*(?:[-*•‧·]|\d{1,2}[.、)）]|[（(]\d{1,2}[)）])\s+""")

    /** List markers removed (the item's text stays, as a sentence of its section). */
    fun stripLists(text: String): String = text.lines().joinToString("\n") { LIST.replace(it, "") }

    /** One `## ` section: its heading (without `## `) and body lines. */
    data class Section(val heading: String, val body: String)

    /** [text] as the part before the first `## ` heading (maybe empty) and its sections. */
    fun sections(text: String): Pair<String, List<Section>> {
        val pre = StringBuilder()
        val out = ArrayList<Section>()
        var head: String? = null
        val body = StringBuilder()
        fun close() { head?.let { out += Section(it, body.toString().trim()) }; body.setLength(0) }
        for (l in text.lines()) {
            if (l.startsWith("## ")) { close(); head = l.removePrefix("## ").trim() }
            else if (head == null) pre.append(l).append('\n')
            else body.append(l).append('\n')
        }
        close()
        return pre.toString().trim() to out
    }

    /** merge6's section length: characters without whitespace and without `[m:ss]` anchors (§12 Q9). */
    private fun len(s: Section) = ANCHOR.replace(s.body, "").count { !it.isWhitespace() }

    /**
     * merge6 (integration note §12 Q9), per part: while there are more than [maxTopics] `##` sections, the
     * adjacent pair with the smallest combined length ([len]; the earliest pair on a tie) becomes one section
     * titled `A；B` ([join]), paragraphs kept in order, no sentence changed. Text before the first heading stays.
     */
    fun merge(text: String, maxTopics: Int = 6, join: String = "；"): String {
        val (pre, secs0) = sections(text)
        val secs = secs0.toMutableList()
        while (secs.size > maxTopics && secs.size >= 2) {
            var best = 0
            for (k in 1 until secs.size - 1) if (len(secs[k]) + len(secs[k + 1]) < len(secs[best]) + len(secs[best + 1])) best = k
            val a = secs[best]; val b = secs[best + 1]
            secs[best] = Section("${a.heading}$join${b.heading}", listOf(a.body, b.body).filter { it.isNotEmpty() }.joinToString("\n\n"))
            secs.removeAt(best + 1)
        }
        val body = secs.joinToString("\n\n") { s -> "## ${s.heading}" + if (s.body.isEmpty()) "" else "\n\n${s.body}" }
        return listOf(pre, body).filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    /**
     * A part's reply made into minutes: cut at end-of-turn, plan line removed (kept apart for the title),
     * timestamps checked against the part's line times ([ReaderProtocol.repairTimestamps]), merge6, lists
     * stripped. Returns (plan, minutes).
     */
    fun cleanPart(raw: String, known: Collection<String>, turnEnd: String, maxTopics: Int, join: String, stripLists: Boolean): Pair<String?, String> {
        val (plan, body) = splitPlan(raw.substringBefore(turnEnd).trim())
        var t = ReaderProtocol.repairTimestamps(body, known).replace(Regex("""[ \t]+([。，、；：！？.,;:!?])"""), "$1")
        t = merge(t, maxTopics, join)
        if (stripLists) t = stripLists(t)
        return plan to t.lines().joinToString("\n") { it.trimEnd() }.replace(Regex("""\n{3,}"""), "\n\n").trim()
    }

    /** The parts' minutes as one summary: joined in order with a blank line (`v5_budget_merge merge`). */
    fun mergeParts(parts: List<String>): String = parts.filter { it.isNotBlank() }.joinToString("\n\n").trim()

    /** `v5_title.outline`: `- 標題：首句` per `##` section (決定 / 待辦 skipped), anchors out, first sentence. */
    fun titleOutline(minutes: String): String =
        Regex("""^##\s*(.+)\n+([^\n]*)""", RegexOption.MULTILINE).findAll(minutes).mapNotNull { m ->
            val t = m.groupValues[1].trim()
            if (t.startsWith("決定") || t.startsWith("待辦")) null
            else "- $t：" + m.groupValues[2].replace(Regex("""\[[\d:]+\]"""), "").split("。")[0].trim()
        }.joinToString("\n")
}
