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
            val minutes = OnePass.mergeParts(parts, op.maxTopics).ifBlank { null }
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
        val chars = committed.sumOf { it.render().length + 1 }
        val raw = llm.generateWith(op.maxTokens, llm.template.end, card.sampler, op.minReplyChars(chars)) {}
        raws += raw
        val known = committed.map { ReaderProtocol.formatTs(it.startS) }.toSet()
        OnePass.cleanPart(raw, known, llm.template.end, op.metaCut, op.stripLists).takeIf { it.isNotBlank() }?.let(parts::add)
        partLines += committed.toList()
        partStartS = (run.firstOrNull()?.first ?: committed.lastOrNull())?.startS ?: partStartS
        committed.clear(); committedTokens = 0
        open = false
        if (reopen) openPart()
    }

    /** One fresh conversation over the merged minutes (the card's title prompt, `{notes}` = minutes). */
    private fun title(minutes: String): String? {
        llm.resetCache()
        var text = minutes
        var toks: IntArray
        while (true) {
            toks = llm.tokenize(llm.template.userFirst, true) + llm.tokenize(card.title.render(text), false) + llm.tokenize(llm.template.p2, true)
            if (toks.size + card.title.maxTokens + 8 <= ctx || text.length <= 400) break
            text = text.take(text.length * 3 / 4)
        }
        if (llm.append(toks) < 0) return null
        val raw = llm.generateContinue(card.title.maxTokens, llm.template.end, card.sampler.temp) {}
        return raw.substringBefore(llm.template.end).lines().firstOrNull { it.isNotBlank() }
            ?.trim()?.trim('「', '」', '"', '*', '#', ' ')
            ?.let { t -> card.title.label?.let { t.replace(it, "") } ?: t }
            ?.trim('「', '」', '"', '*', '#', ' ')?.let(ReaderLane::cutTitle)?.ifBlank { null }
    }

    override fun close() { executor.shutdownNow() }
}
