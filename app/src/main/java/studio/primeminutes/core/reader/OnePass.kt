package studio.primeminutes.core.reader

import studio.primeminutes.core.events.TranscriptEvent

/**
 * The pure parts of the one-pass summarizer ([OnePassLane], v6 models, integration note §12): the
 * stabilized-transcript watermark, the speaker-change part planner and the summary's post-processing
 * (meta cut, merge6, list strip). No model, no Android: unit-tested on the JVM.
 */
object OnePass {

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

    /** The reply cut at the first line [metaCut] matches (a self-note written once the model could not
     *  stop), else unchanged. */
    fun cutMeta(text: String, metaCut: Regex?): String {
        if (metaCut == null) return text
        val lines = text.lines()
        val at = lines.indexOfFirst { metaCut.containsMatchIn(it) }
        return if (at < 0) text else lines.take(at).joinToString("\n").trimEnd()
    }

    private val LIST = Regex("""^\s*(?:[-*•‧·]|\d{1,2}[.、)）]|[（(]\d{1,2}[)）])\s+""")

    /** List markers removed (the item's text stays, as a sentence of its section). */
    fun stripLists(text: String): String = text.lines().joinToString("\n") { LIST.replace(it, "") }

    /** One `## ` section: its heading (without `## `) and body lines. */
    data class Section(val heading: String, val body: String)

    /** [text] as the part before the first `## ` heading (plan line, maybe empty) and its sections. */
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

    /**
     * merge6: while there are more than [maxTopics] `##` sections, the adjacent pair with the shortest
     * bodies (in characters, the earliest pair on a tie) becomes one section: both headings joined
     * with "、", bodies one after the other. Sentences are never edited. Text before the first heading
     * stays in front.
     */
    // TODO(maintainer: merge6 contract): iOS (OnePassLane.compose) differs and the two must converge once
    // upstream merge6 is known: iOS takes the "## 決定" / "## 待辦" sections out of the topics before merging (items of
    // every part pooled, "- 無" when empty), merges only the topics with a card-set join (merge_join "、"), drops
    // the "# 計畫：" plan line (card `plan` regex) and strips lists from topics only. Android merges every "##"
    // section (決定/待辦 included, so one can be merged into a topic), keeps the plan line and strips all lists.
    fun merge(text: String, maxTopics: Int = 6): String {
        val (pre, secs0) = sections(text)
        val secs = secs0.toMutableList()
        while (secs.size > maxTopics && secs.size >= 2) {
            var best = 0
            for (k in 1 until secs.size - 1) if (secs[k].body.length + secs[k + 1].body.length < secs[best].body.length + secs[best + 1].body.length) best = k
            val a = secs[best]; val b = secs[best + 1]
            secs[best] = Section("${a.heading}、${b.heading}", listOf(a.body, b.body).filter { it.isNotEmpty() }.joinToString("\n"))
            secs.removeAt(best + 1)
        }
        val body = secs.joinToString("\n\n") { s -> "## ${s.heading}" + if (s.body.isEmpty()) "" else "\n${s.body}" }
        return listOf(pre, body).filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    /**
     * A part's reply made into minutes: cut at end-of-turn and at a meta line, timestamps checked
     * against the part's line times ([ReaderProtocol.repairTimestamps]), lists stripped.
     */
    fun cleanPart(raw: String, known: Collection<String>, turnEnd: String, metaCut: Regex?, stripLists: Boolean): String {
        var t = raw.substringBefore(turnEnd)
        t = cutMeta(t, metaCut)
        t = ReaderProtocol.repairTimestamps(t, known)
            .replace(Regex("""[ \t]+([。，、；：！？.,;:!?])"""), "$1")
        if (stripLists) t = stripLists(t)
        return t.lines().joinToString("\n") { it.trimEnd() }.replace(Regex("""\n{3,}"""), "\n\n").trim()
    }

    /** The parts' minutes as one summary: joined in order, then [merge]d to [maxTopics] sections. */
    fun mergeParts(parts: List<String>, maxTopics: Int): String =
        merge(parts.filter { it.isNotBlank() }.joinToString("\n\n"), maxTopics).trim()
}
