package studio.primeminutes.core.reader

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.models.ModelCard
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The one-pass summarization LANE (v6 models, `card.mode == one_pass`, integration note §12), beside
 * [ReaderLane]: the model reads the transcript of a part (up to its 32k context) in ONE user turn and
 * writes that part's minutes in one reply.
 *
 * Live, the transcript is prefilled while the meeting runs, strictly append-only: [feed] takes only
 * the utterances behind the stabilized watermark ([OnePass.Watermark]), renders them as
 * `[m:ss] Sx: text` lines and appends them (prefill only) on the lane's low-priority thread, one
 * speaker turn at a time — the current turn is held back until the speaker changes, so a part can
 * always end at the last speaker change ([OnePass.planParts] rule). When the next turn would not fit
 * the part's budget, the part is closed: prompt tail, one generation (EOS banned until the reply is
 * min(1500 chars, 7 % of the part) long, then a meta-line guard), timestamps repaired against the
 * part's lines, the cache reset, and the next part starts with the prompt head. [finish] flushes the
 * final transcript's tail, closes the last part, merges the parts (merge6, lists stripped) and
 * writes one title.
 *
 * Post-hoc (queue drain, imports, re-summarize) is the same path fed all at once ([feedAll],
 * [feedText]). Minutes only: no notes, actions or note provenance.
 */
class OnePassLane(
    private val llm: ReaderLlm,
    private val card: ModelCard,
    /** The context the model was loaded with (tokens). */
    private val ctx: Int,
    private val events: (AgentEvent) -> Unit,
    provisionalSec: Double = 10.0,
    /** The meeting's length when known (a file, a finished transcript), for the prompt's `{len}`; null = live. */
    private val expectedSeconds: Int? = null,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "primeminutes-onepass")
    },
) : AutoCloseable {
    private val op = checkNotNull(card.onePass) { "${card.name} is not a one-pass card" }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val watermark = OnePass.Watermark(provisionalSec)
    private var failure: Throwable? = null

    // --- lane-thread state ---
    /** Meeting time where the next part starts (for its `{len}`). */
    private var partStartS = 0
    private fun len(fromS: Int) = op.lengthRange(expectedSeconds?.let { maxOf(0, it - fromS) } ?: op.liveAssumedS)
    private fun headTokens(fromS: Int): IntArray =
        llm.tokenize(llm.template.userFirst, true) + llm.tokenize(op.head.replace("{len}", len(fromS)), false)
    private val tailTokens: IntArray by lazy { llm.tokenize(op.tail.replace("{len}", len(0)), false) + llm.tokenize(llm.template.p2, true) }
    /** Transcript tokens a part may hold. */
    val budget: Int by lazy {
        if (op.partTokens > 0) op.partTokens else ctx - headTokens(0).size - tailTokens.size - op.maxTokens - op.slackTokens
    }
    private val committed = ArrayList<Line>()
    private var committedTokens = 0
    private val run = ArrayList<Pair<Line, IntArray>>()
    private var runTokens = 0
    private var open = false
    private val parts = ArrayList<String>()
    private val raws = ArrayList<String>()

    /** The part replies as the model wrote them (diagnostics). */
    val rawParts: List<String> get() = raws.toList()
    /** The transcript lines of each closed part (tests, diagnostics). */
    val partLines = ArrayList<List<Line>>()

    private fun post(block: () -> Unit) {
        executor.execute {
            if (failure != null) return@execute
            try { block() } catch (t: Throwable) { failure = t; runCatching { android.util.Log.e("primeminutes-onepass", "one-pass lane failed", t) } }
        }
    }

    /** Start the first part: the prompt head is prefilled right away. */
    fun start() = post { openPart() }

    /** A live snapshot: the utterances that became final since the last call are prefilled. */
    fun feed(snapshot: TranscriptEvent.UtteranceSnapshot) = offer(watermark.advance(snapshot))

    /** Post-hoc: a whole finished transcript. */
    fun feedAll(utterances: List<TranscriptEvent.Utterance>) = offer(watermark.flush(utterances))

    /** Post-hoc from an already formatted transcript (`[M:SS] S1: text` lines). */
    fun feedText(transcript: String) {
        val lines = transcript.lines().mapNotNull(ReaderProtocol::parseLine).map { it.copy(text = ReaderProtocol.cleanText(it.text)) }.filter { it.text.isNotEmpty() }
        if (lines.isNotEmpty()) post { lines.forEach(::onLine) }
    }

    private fun offer(utts: List<TranscriptEvent.Utterance>) {
        val lines = utts.mapNotNull { ReaderLane.toLine(it) }
        if (lines.isNotEmpty()) post { lines.forEach(::onLine) }
    }

    /** What [finish] returns: the merged minutes (null: nothing usable) and the title (when asked). */
    data class Result(val minutes: String?, val title: String?, val parts: Int)

    /**
     * End of input: [final] (the fully re-attributed transcript) is joined after the watermark, the
     * held turn is committed, the last part generated; then merge6 + list strip and one title call.
     */
    suspend fun finish(final: List<TranscriptEvent.Utterance>, withTitle: Boolean): Result {
        offer(watermark.flush(final))
        return withContext(dispatcher) {
            failure?.let { throw it }
            if (!open) openPart()
            if (run.isNotEmpty()) commitRun()
            if (committed.isNotEmpty()) closePart(reopen = false)
            failure?.let { throw it }
            val minutes = OnePass.mergeParts(parts).ifBlank { null }
            events(AgentEvent.State(AgentState.SUMMARIZING, window = parts.size))
            val title = if (withTitle && minutes != null) title(minutes) else null
            Result(minutes, title, parts.size)
        }
    }

    // --- on the lane thread ------------------------------------------------------------------

    private fun openPart() {
        llm.resetCache()
        check(llm.append(headTokens(partStartS)) >= 0) { "one-pass: prompt head refused" }
        open = true
        events(AgentEvent.State(AgentState.LISTENING, window = parts.size + 1, ctxTokens = llm.seqLength(), ctxMax = ctx))
    }

    /** One line, in transcript order: the [OnePass.planParts] rule, applied incrementally. */
    private fun onLine(line: Line) {
        if (!open) openPart()
        val toks = llm.tokenize(line.render() + "\n", false)
        if (run.isNotEmpty() && run.last().first.speaker != line.speaker) commitRun()
        if (committedTokens + runTokens + toks.size > budget && (committed.isNotEmpty() || run.isNotEmpty())) {
            if (committed.isNotEmpty()) {
                closePart(reopen = true)                        // cut at the last speaker change
                if (run.isNotEmpty() && runTokens + toks.size > budget) { commitRun(); closePart(reopen = true) }
            } else {
                commitRun(); closePart(reopen = true)          // a monologue longer than a part
            }
        }
        run += line to toks
        runTokens += toks.size
    }

    /** Prefill the held speaker turn (append-only). */
    private fun commitRun() {
        if (run.isEmpty()) return
        val toks = run.flatMap { it.second.asIterable() }.toIntArray()
        val t0 = System.nanoTime()
        check(llm.append(toks) >= 0) { "one-pass: prefill refused at ${llm.seqLength()} tokens" }
        committed += run.map { it.first }
        committedTokens += runTokens
        run.clear(); runTokens = 0
        events(AgentEvent.Fed(parts.size + 1, "segment", toks.size, (System.nanoTime() - t0) / 1_000_000, llm.seqLength()))
    }

    private fun closePart(reopen: Boolean) {
        events(AgentEvent.State(AgentState.READING, window = parts.size + 1, ctxTokens = llm.seqLength(), ctxMax = ctx))
        check(llm.append(tailTokens) >= 0) { "one-pass: prompt tail refused" }
        val chars = committed.joinToString("\n") { it.render() }.length
        val raw = generatePart(op.minReplyChars(chars))
        raws += raw
        val known = committed.map { ReaderProtocol.formatTs(it.startS) }.toSet()
        val (plan, minutes) = OnePass.cleanPart(raw, known, llm.template.end, op.maxTopics, op.mergeJoin, op.stripLists)
        plan?.let(plans::add)
        minutes.takeIf { it.isNotBlank() }?.let(parts::add)
        partLines += committed.toList()
        partStartS = (run.firstOrNull()?.first ?: committed.lastOrNull())?.startS ?: partStartS
        committed.clear(); committedTokens = 0
        open = false
        if (reopen) openPart()
    }

    /** The plan lines of the parts (kept apart from the minutes, diagnostics). */
    val plans = ArrayList<String>()

    /**
     * One part's reply with the ML07G minimum-length rule (integration note §12 Q8, onepass_summary.py):
     * the reply as the model ends it; while it stopped below [minChars] body characters (anchors and plan
     * excluded), up to [ModelCard.OnePassCard.minRounds] rounds of (1) a continuation with the end-of-turn ids
     * banned for max(48, 1.1 x the missing characters) tokens, `##` banned too once every plan item has its
     * section, (2) a 300-token continuation without the ban. The meta guard cuts an appended self-note and
     * ends the reply.
     */
    private fun generatePart(minChars: Int): String {
        val end = llm.template.end
        val seed0 = card.sampler.seed
        var raw = llm.generateWith(op.maxTokens, end, card.sampler, emptySet(), seed0) {}.substringBefore(end)
        var stopped = llm.lastStop
        if (!stopped || minChars <= 0 || OnePass.bodyChars(raw) >= minChars) return raw
        for (it in 0 until op.minRounds) {
            if (!stopped || OnePass.bodyChars(raw) >= minChars) break
            var cut = false
            for (ban in listOf(true, false)) {
                val full = OnePass.sectionCount(raw) >= OnePass.planItems(raw)
                val ids = (if (ban) op.banUntilMin else emptySet()) + (if (full) op.banSectionAfterPlan else emptySet())
                val n = if (ban) maxOf(48, (1.1 * (minChars - OnePass.bodyChars(raw))).toInt()) else 300
                val new = llm.generateWith(n, end, card.sampler, ids, seed0 + 1000 * it + (if (ban) 1 else 0)) {}.substringBefore(end)
                val (kept, hit) = OnePass.metaGuard(new, op.metaCut)
                if (hit) { raw = OnePass.dropDividers(raw + kept); stopped = true; cut = true; break }
                raw += new
                stopped = !ban && llm.lastStop
            }
            if (cut) break
        }
        return raw
    }

    /** One title call (distill/v5_title.py): the card's title prompt over the minutes' outline (`- 標題：首句`
     *  lines), temperature 0, the title grammar applied after the fact ([OnePass.titleOf]). */
    private fun title(minutes: String): String? {
        val outline = OnePass.titleOutline(minutes).ifBlank { return null }
        llm.resetCache()
        val prompt = card.title.prompt.replace("{outline}", outline).replace("{notes}", outline)
        val toks = llm.tokenize(llm.template.userFirst, true) + llm.tokenize(prompt, false) + llm.tokenize(llm.template.p2, true)
        if (toks.size + card.title.maxTokens + 8 > ctx || llm.append(toks) < 0) return null
        val raw = llm.generateContinue(card.title.maxTokens, llm.template.end, 0f) {}
        return OnePass.titleOf(raw.substringBefore(llm.template.end).trim())
    }

    override fun close() { executor.shutdownNow() }
}
