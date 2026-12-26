package studio.primeminutes.core.reader

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import studio.primeminutes.core.events.SummaryPhase
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.models.ModelCard
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The one-pass summarization LANE (v6 models, `card.mode == one_pass`, integration note §12)
 * the model reads the transcript of a part (up to its 32k context) in ONE user turn and
 * writes that part's minutes in one reply.
 *
 * Live, the transcript is prefilled while the meeting runs, strictly append-only: [feed] takes only
 * the utterances behind the stabilized watermark ([OnePass.Watermark]), renders them as
 * `[m:ss] Sx: text` lines and appends them (prefill only) on the lane's low-priority thread, one
 * speaker turn at a time — the current turn is held back until the speaker changes (or exceeds
 * `pending_max_tokens`, then it is prefilled line by line), so a part ends at the last speaker change.
 * The prompt assembly and the cuts are a line-for-line port of iOS `OnePassLane.swift` (same tokens
 * fed in the same order). When the held turn would not fit [partLimit], the part is closed: prompt tail, one generation (EOS banned until the reply is
 * min(1500 chars, 7 % of the part) long, then a meta-line guard), timestamps repaired against the
 * part's lines, the cache reset, and the next part starts with the prompt head. [finish] flushes the
 * final transcript's tail, closes the last part, merges the parts (merge6, lists stripped) and
 * writes one title.
 *
 * Post-hoc (queue drain, imports, re-summarize) is the same path fed all at once ([feedAll],
 * [feedText]). Minutes only: no notes, actions or note provenance.
 */
class OnePassLane(
    private var llm: ReaderLlm,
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
    private val speakerRefs: Map<Int, String> = emptyMap(),
    private val convertSimplified: ((String) -> String)? = null,
    /** The script converter in force, asked ONCE per part at the start of [closePart] and used for that part's streamed
     *  blocks and its completed minutes alike, so a part never mixes scripts; null = [convertSimplified]. */
    private val partConverter: (() -> ((String) -> String)?)? = null,
    private val isEink: Boolean = false,
    private val totalPartsEst: Int = 1,
    private val onPhase: (SummaryPhase, Int, Int) -> Unit = { _, _, _ -> },
    private val onPartialBlock: (Int, List<String>, String, Int) -> Unit = { _, _, _, _ -> },
    private val onPartCompleted: (Int, Int, String) -> Unit = { _, _, _ -> },
    private val onPrefillTokens: (Int, Int) -> Unit = { _, _ -> },
    /** SamplerProfile v2.1 only: run the restart guard on the whole reply after it ends (the reference's order, the on-device
     *  parity run) instead of as its lines complete. */
    private val postHocGuard: Boolean = false,
    /** Asked on the lane thread between two parts: a reloaded model to go on with, or null; it may throw to stop. */
    private val onStage: () -> ReaderLlm? = { null },
    /** The moments the user marked (seconds): the part that holds them is told to keep them. */
    private val highlights: () -> List<Double> = { emptyList() },
) : AutoCloseable {
    private val op = checkNotNull(card.onePass) { "${card.name} is not a one-pass card" }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val watermark = OnePass.Watermark(provisionalSec)
    private var failure: Throwable? = null

    // --- lane-thread state (the prompt assembly and part cuts mirror iOS `OnePassLane.swift` exactly) ---
    private fun len(fromS: Int) = op.lengthRange(expectedSeconds?.let { maxOf(0, it - fromS) } ?: op.liveAssumedS)
    /** Tail + generation prompt, built once at [start] with `{len}` from the meeting's start (as iOS). */
    private var tailTokens = IntArray(0)
    /** Tokens of the current part's head (its `{len}` is fixed for the whole part). */
    private var headLen = 0
    /** Tokens a part may hold (head + transcript) before its tail and reply: context − reply − slack − tail,
     *  and at most the head plus the card's `part_tokens` of transcript when it sets one (iOS `partLimit`). */
    val partLimit: Int get() {
        val room = ctx - op.maxTokens - op.slackTokens - tailTokens.size
        return if (op.partTokens > 0) minOf(room, headLen + op.partTokens) else room
    }
    /** Start time of the newest line taken: a line starting more than [REVISION_WINDOW_S] before it is dropped. */
    private var watermarkS = Int.MIN_VALUE / 2
    var dropped = 0
        private set
    /** The current speaker turn, not prefilled yet, and its tokens. */
    private val pending = ArrayList<Pair<Line, IntArray>>()
    /** Lines prefilled into the current part. */
    private val cur = ArrayList<Line>()
    private var started = false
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
    fun start() = post {
        tailTokens = llm.tokenize(op.tail.replace("{len}", len(0)), false) + llm.tokenize(llm.template.p2, true)
        started = true
        openPart(0)
    }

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
        val lines = utts.mapNotNull { ReaderProtocol.toLine(it) }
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
            check(started) { "one-pass: start() first" }
            flush()
            val keepCacheForTitle = withTitle && card.title.source == ModelCard.TitleCard.Source.TRANSCRIPT
            if (cur.isNotEmpty()) closePart(last = true, keepCache = keepCacheForTitle)
            failure?.let { throw it }
            val minutes = (if (op.postProc == ModelCard.PostProc.V2_NOCAP && parts.isNotEmpty()) PostProcV2.mergeMeeting(parts).trim() else OnePass.mergeParts(parts)).ifBlank { null }
            events(AgentEvent.State(AgentState.SUMMARIZING, window = parts.size))
            val title = if (withTitle && minutes != null) {
                onPhase(SummaryPhase.GENERATING_TITLE, parts.size.coerceAtLeast(1), totalPartsEst)
                title(minutes)
            } else null
            onPhase(SummaryPhase.FINALIZING, parts.size.coerceAtLeast(1), totalPartsEst)
            if (keepCacheForTitle && title == null) llm.resetCache()
            Result(minutes, title, parts.size)
        }
    }

    // --- on the lane thread ------------------------------------------------------------------

    /** A fresh cache with the prompt head (its `{len}` is fixed for the whole part: the cached prefix stays valid). */
    private fun openPart(fromS: Int) {
        if (parts.isNotEmpty()) onStage()?.let { llm = it }   // the cache starts over here anyway
        llm.resetCache()
        slice.clear()
        val head = llm.tokenize(llm.template.userFirst, true) + llm.tokenize(op.head.replace("{len}", len(fromS)), false)
        head.forEach(slice::add)
        headLen = head.size
        cur.clear()
        events(AgentEvent.State(AgentState.LISTENING, window = parts.size + 1, ctxTokens = llm.seqLength(), ctxMax = ctx))
    }

    /** One line, in transcript order (iOS `offer`): held until its speaker's turn ends. */
    private fun onLine(line: Line) {
        check(started) { "one-pass: start() first" }
        // A line starting more than the provisional window before the newest one taken is settled content offered
        // again: never fed twice. Overlapping speakers may start a little out of order, hence the window.
        if (line.startS + REVISION_WINDOW_S < watermarkS) { dropped++; return }
        watermarkS = maxOf(watermarkS, line.startS)
        if (pending.isNotEmpty() && pending.last().first.speaker != line.speaker) flush()   // the previous turn is over
        pending += line to llm.tokenize(line.render() + "\n", false)
        if (pending.sumOf { it.second.size } > op.pendingMaxTokens) flush()
    }

    /** Prefill the held turn, closing the part first when it does not fit (cut at the last speaker change). */
    private fun flush() {
        if (pending.isEmpty()) return
        val turn = pending.toList(); pending.clear()
        val n = turn.sumOf { it.second.size }
        if (used() + n > partLimit && cur.isNotEmpty()) { closePart(last = false); openPart(turn[0].first.startS) }
        if (used() + n <= partLimit) {
            take(turn.map { it.first }, turn.flatMap { it.second.asIterable() }.toIntArray())
            return
        }
        // One turn longer than a whole part: line by line, a part ending between two lines of the same speaker.
        for ((l, t) in turn) {
            if (used() + t.size > partLimit && cur.isNotEmpty()) { closePart(last = false); openPart(l.startS) }
            take(listOf(l), t.copyOf(minOf(t.size, maxOf(0, partLimit - used()))))
        }
    }

    /** Settled tokens not prefilled yet: appended once they reach [ModelCard.OnePass.feedSliceTokens]. */
    private val slice = ArrayList<Int>()

    /** Tokens in the part so far, prefilled or held in [slice]. */
    private fun used() = llm.seqLength() + slice.size

    private fun take(lines: List<Line>, toks: IntArray) {
        toks.forEach(slice::add)
        cur += lines
        val step = op.feedSliceTokens
        if (step <= 0) { feedSlice(); return }
        while (slice.size >= step) {
            val chunk = IntArray(step) { slice[it] }
            slice.subList(0, step).clear()
            feed(chunk, "segment")
        }
    }

    private fun feedSlice() {
        if (slice.isEmpty()) return
        val t = slice.toIntArray(); slice.clear()
        feed(t, "segment")
    }

    private fun feed(toks: IntArray, what: String) {
        if (toks.isEmpty()) return
        val t0 = System.nanoTime()
        check(llm.append(toks) >= 0) { "one-pass prefill failed ($what, ${llm.seqLength()} + ${toks.size} tokens)" }
        events(AgentEvent.Fed(parts.size + 1, what, toks.size, (System.nanoTime() - t0) / 1_000_000, llm.seqLength()))
    }

    /** A short priority note after the transcript, only when the user marked moments of this part and it fits. */
    private fun highlightNote() {
        val note = OnePass.highlightNote(cur, highlights()) ?: return
        val toks = llm.tokenize(note, false)
        if (llm.seqLength() + toks.size + tailTokens.size + op.maxTokens <= ctx) feed(toks, "highlights")
    }

    /** The part's tail, then its reply with the min-length rule, cleaned. */
    private fun closePart(last: Boolean, keepCache: Boolean = false) {
        val partIdx = parts.size + 1
        val total = maxOf(totalPartsEst, partIdx)
        val conv = partConverter?.invoke() ?: convertSimplified
        onPhase(SummaryPhase.PREFILLING, partIdx, total)
        feedSlice()
        highlightNote()
        feed(tailTokens, "tail")
        onPrefillTokens(partIdx, llm.seqLength())
        events(AgentEvent.State(AgentState.READING, window = partIdx, ctxTokens = llm.seqLength(), ctxMax = ctx))
        val chars = cur.joinToString("\n") { it.render() }.length
        val sanitizer = SummaryStreamSanitizer(
            partIndex = partIdx,
            totalPartsEst = total,
            speakerRefs = speakerRefs,
            convertSimplified = conv,
            isEink = isEink,
            stopToken = llm.template.end,
            onPhase = { p -> onPhase(p, partIdx, total) },
            onPartialBlock = onPartialBlock,
        )
        val known = cur.map { ReaderProtocol.formatTs(it.startS) }.toSet()
        val optionC = op.restartGuard == RestartGuard.Mode.V2_1
        val raw = if (optionC) generatePartV21(cur.joinToString("\n") { it.render() }, known, sanitizer) else generatePart(op.minReplyChars(chars), sanitizer)
        sanitizer.flush()
        raws += raw
        restartCuts += lastRestartCut
        // Before merge6, which moves a section's lines and weighs their length.
        val reply = OnePass.stripSelfNotes(raw.substringBefore(llm.template.end))
        val (plan, minutes) = if (op.postProc == ModelCard.PostProc.V2_NOCAP) PostProcV2.partProse(reply, op.maxTopics, op.mergeJoin)
        else OnePass.cleanPart(reply, known, llm.template.end, op.maxTopics, op.mergeJoin, op.stripLists)
        plan?.let(plans::add)
        minutes.takeIf { it.isNotBlank() }?.let { clean ->
            parts += clean
            onPartCompleted(partIdx, total, conv?.invoke(clean) ?: clean)
        }
        partLines += cur.toList()
        cur.clear()
        if (last && !keepCache) llm.resetCache()
    }

    /** The plan lines of the parts (kept apart from the minutes, diagnostics). */
    val plans = ArrayList<String>()

    /** Per closed part, where the restart guard cut its reply (`pass1:<reason>` / `ext:<reason>`), or null
     *  (no cut, or the guard is off). Diagnostics and tests. */
    val restartCuts = ArrayList<String?>()
    private var lastRestartCut: String? = null

    /** What [OptionCDecoder] did for each closed part (SamplerProfile v2.1 cards; diagnostics, the parity run). */
    val optionCInfo = ArrayList<OptionCDecoder.Info>()

    /** The part's reply under SamplerProfile v2.1 ([OptionCDecoder]); the session's cache holds the part's prompt. */
    private fun generatePartV21(partText: String, known: Collection<String>, sanitizer: SummaryStreamSanitizer): String {
        val d = OptionCDecoder(llm, card, op, postHocGuard)
        lastRestartCut = null
        val raw = d.decode(partText, known, onToken = { sanitizer.onToken(it) }, beforeRound = { sanitizer.resumeContinuation() })
        d.info?.let { optionCInfo += it; lastRestartCut = it.cut }
        return raw
    }

    /**
     * One part's reply with the ML07G minimum-length rule (integration note §12 Q8, onepass_summary.py):
     * the reply as the model ends it; while it stopped below [minChars] body characters (anchors and plan
     * excluded), up to [ModelCard.OnePassCard.minRounds] rounds of (1) a continuation with the end-of-turn ids
     * banned for max(48, 1.1 x the missing characters) tokens, `##` banned too once every plan item has its
     * section, (2) a 300-token continuation without the ban. The meta guard cuts an appended self-note and
     * ends the reply.
     *
     * With the card's restart guard on ([RestartGuard], onepass_v6_guard.py `RD_RESTART_GUARD=v1`): the first reply
     * ends at its first restart line (checked as each line completes: the cut is the post-hoc one) and is not
     * extended; in a round, after the meta guard (as upstream: it takes precedence), the reply plus the round's text
     * is cut at its first restart, which ends the part.
     */
    private fun generatePart(minChars: Int, sanitizer: SummaryStreamSanitizer): String {
        val end = llm.template.end
        val seed0 = card.sampler.seed
        val guarded = op.restartGuard == RestartGuard.Mode.V1
        lastRestartCut = null
        var raw = if (guarded) {
            val g = RestartGuard.Online()
            llm.generateGuarded(op.maxTokens, end, card.sampler, g, seed0) { piece -> sanitizer.onToken(piece) }.substringBefore(end)
                .also { g.cut?.let { c -> lastRestartCut = "pass1:${c.reason}" } }
        } else {
            llm.generateWith(op.maxTokens, end, card.sampler, emptySet(), seed0) { piece ->
                sanitizer.onToken(piece)
            }.substringBefore(end)
        }
        if (lastRestartCut != null) return raw
        var stopped = llm.lastStop
        if (!stopped || minChars <= 0 || OnePass.bodyChars(raw) >= minChars) return raw
        for (it in 0 until op.minRounds) {
            if (!stopped || OnePass.bodyChars(raw) >= minChars) break
            var cut = false
            for (ban in listOf(true, false)) {
                val full = OnePass.sectionCount(raw) >= OnePass.planItems(raw)
                val ids = (if (ban) op.banUntilMin else emptySet()) + (if (full) op.banSectionAfterPlan else emptySet())
                val n = if (ban) maxOf(48, (1.1 * (minChars - OnePass.bodyChars(raw))).toInt()) else 300
                sanitizer.resumeContinuation()
                val new = llm.generateWith(n, end, card.sampler, ids, seed0 + 1000 * it + (if (ban) 1 else 0)) { piece ->
                    sanitizer.onToken(piece)
                }.substringBefore(end)
                val (kept, hit) = OnePass.metaGuard(new, op.metaCut)
                if (hit) { raw = OnePass.dropDividers(raw + kept); stopped = true; cut = true; break }
                if (guarded) {
                    val c = RestartGuard.apply(raw + new)
                    if (c.reason != null) {
                        raw = RestartGuard.pyRstrip(c.text); stopped = true; cut = true; lastRestartCut = "ext:${c.reason}"
                        break
                    }
                }
                raw += new
                stopped = !ban && llm.lastStop
            }
            if (cut) break
        }
        return raw
    }

    /** One title call (distill/v5_title.py): the card's title prompt over the minutes' outline (`- 標題：首句`
     *  lines) or, for a card titling from the transcript, over every line read; temperature 0, the title grammar
     *  from the card ([BriefWriter.titleCall]). */
    private fun title(minutes: String): String? {
        val isTranscript = card.title.source == ModelCard.TitleCard.Source.TRANSCRIPT
        val transcript = if (isTranscript) partLines.flatten().joinToString("\n") { it.render() } else null
        val outline = if (isTranscript) BriefWriter.briefOutline(minutes) else OnePass.titleOutline(minutes)
        return BriefWriter.titleCall(llm, card, ctx, transcript, outline)
    }

    companion object {
        /** The streaming engine's provisional live edge (s): lines inside it may still be revised (iOS `revisionWindowS`). */
        const val REVISION_WINDOW_S = 10
    }

    override fun close() { executor.shutdownNow() }
}
