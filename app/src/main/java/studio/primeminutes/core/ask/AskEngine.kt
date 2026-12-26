package studio.primeminutes.core.ask

import android.content.Context
import android.util.Log
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import studio.primeminutes.core.embed.EmbedHost
import studio.primeminutes.core.embed.Embedder
import studio.primeminutes.core.embed.LibrarySearch
import studio.primeminutes.core.embed.SessionIndex
import studio.primeminutes.core.hw.HwInfo
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.llm.MfaEngine
import studio.primeminutes.core.llm.MfaSession
import studio.primeminutes.core.llm.SpTokenizer
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.models.ModelManager
import studio.primeminutes.core.reader.MeetingLanguage
import studio.primeminutes.core.reader.ReaderProtocol
import studio.primeminutes.BuildConfig
import java.io.File

/**
 * Ask (RAG, experimental — plan §6): a question over the whole library, answered by the reader
 * model from the passages ranked highest by meaning (the semantic index) and by keywords (BM25),
 * fused by reciprocal rank. Each passage carries a short tag `[[k]]`, numbered across the
 * conversation, that the model is told to cite; the answer is published with the tags expanded to
 * `[[entryId@sec]]`, which the sheet renders as "title · m:ss" and opens the meeting there.
 *
 * The reader model is not resident (it is unloaded after each summary), so Ask loads it on demand
 * and keeps it while the sheet stays open ([release] frees it). It is refused while a recording, a
 * transcription or a reading runs (memory and CPU), and a job starting mid-answer cancels the
 * answer: the pipeline always wins.
 */
object AskEngine {
    private const val TAG = "primeminutes-ask"
    private const val MAX_PASSAGES = 8
    /** Tokens of excerpts per question: what 8 fused passages used to fill on the median (quality eval
     *  2026-10, "Ask after fixes"); routing makes them count, a larger budget only slowed the prefill. */
    private const val PASSAGE_TOKENS = 800
    private const val NOTE_BONUS = 0.05f      // a passage of a person the question names, at equal score
    private const val RRF_K = 60f
    /** The tokens of an excerpt's header line (`[[k]] title · m:ss`) and spacing. */
    private const val HEADER_TOKENS = 24

    sealed class Phase {
        object Idle : Phase()
        object Busy : Phase()                    // refused: a job is running
        object Retrieving : Phase()
        /** The model loads (when it is not resident) and reads the [excerpts] found: the long wait. */
        data class Reading(val excerpts: Int) : Phase()
        /** From the first token of the answer. */
        object Answering : Phase()
        data class Failed(val error: String, val tooLong: Boolean = false) : Phase()

        /** A question is being worked on (the sheet shows the stage and the seconds since [startedAt]). */
        val working: Boolean get() = this is Retrieving || this is Reading || this is Answering
    }

    /** When the question in progress was asked (SystemClock.elapsedRealtime), for the elapsed seconds. */
    private val _startedAt = MutableStateFlow(0L)
    val startedAt: StateFlow<Long> = _startedAt

    /** One excerpt handed to the model. */
    /** [sec] is the whole second of the citation tag; [at] the passage's exact start, where a tap opens it
     *  (115 for a line starting at 115.4 s opened the line before). */
    /** [k] is the short tag the model sees (`[[k]]`), unique across the conversation. */
    /** [a]..[b]: the transcript utterances a CHUNK excerpt covers (-1 for a note), so neighbours can widen it. */
    /** [prompt]: the text as the model reads it (each utterance with its speaker, [speakerText]), null: [text]. */
    data class Excerpt(
        val entry: SessionLibrary.Entry, val sec: Int, val text: String, val score: Float, val at: Double = sec.toDouble(), val k: Int = 0,
        val a: Int = -1, val b: Int = -1, val prompt: String? = null,
    )

    /**
     * Retrieval knobs, model-agnostic (the token budget is counted with the loaded model's tokenizer).
     * Meeting routing: the [routeMeetings] meetings ranked first by their passages (dense and keyword
     * evidence, see the function [routeMeetings]) give [routeDepth] candidates per list instead of [perMeeting], and their
     * passages lead the ranking — near-duplicate meetings stole the slots of the one asked about.
     * [seeds] best passages are taken, overlapping transcript passages of a meeting merged into one;
     * then each excerpt is widened [widen] times by the transcript chunk after it and the one before it
     * while [budgetTokens] lasts. [rrfK]: the reciprocal-rank constant of the passage fusion.
     */
    data class Retrieval(
        val maxExcerpts: Int = MAX_PASSAGES,
        val budgetTokens: Int = PASSAGE_TOKENS,
        val perMeeting: Int = 4,
        val seeds: Int = MAX_PASSAGES,
        val widen: Int = 0,
        val routeMeetings: Int = 2,
        val routeDepth: Int = 16,
        val rrfK: Float = RRF_K,
        /** Summary notes may take at most this share of [budgetTokens]; null: no cap. */
        val noteShare: Float? = null,
    ) {
        companion object {
            /** The retrieval before meeting routing (8 fused passages, ≤ 1 500 tokens): DEV before/after timings. */
            val LEGACY = Retrieval(budgetTokens = 1500, routeMeetings = 0)
        }
    }

    /** What [select] needs from the library: a meeting's chunk ranges and the text of an utterance range. */
    interface Transcripts {
        fun chunks(e: SessionLibrary.Entry): List<IntRange>
        /** The utterances [a]..[b] as an excerpt (score 0), or null. */
        fun span(e: SessionLibrary.Entry, a: Int, b: Int): Excerpt?
    }

    @Volatile var retrieval = Retrieval()

    /** Tokens of the last question's prompt (this turn's part of the conversation), for logs and the eval harness. */
    @Volatile var lastPromptTokens = 0
        private set

    /** [pool]: every excerpt of the conversation so far, this turn's included — what a citation may point to. */
    data class Turn(val question: String, val answer: String, val excerpts: List<Excerpt>, val done: Boolean, val pool: List<Excerpt> = excerpts)

    private val SHORT_TAG = Regex("""\[{1,2}(\d{1,3})]{1,2}""")
    private val ANY_TAG = Regex("""\[\[[^\[\]]+]]""")

    /** The model's `[[k]]` tags rewritten `[[entryId@sec]]`; a number no excerpt carries reads `[k]`. */
    fun expandTags(answer: String, pool: List<Excerpt>, pattern: Regex = SHORT_TAG): String = dedupeTags(pattern.replace(answer) { m ->
        pool.firstOrNull { it.k == m.groupValues[1].toInt() }?.let { "[[${it.entry.id}@${it.sec}]]" } ?: "[${m.groupValues[1]}]"
    })

    /** Applies Traditional-to-Simplified conversion when [targetKey] is `"zh-Hans"`, leaving every
     *  `[[...]]` citation tag (`[[k]]` or `[[entryId@sec]]`) verbatim so cross-script Traditional
     *  excerpts or `answer_in["zh-Hans"]` switches never leak Traditional characters. */
    internal fun polishAnswer(text: String, targetKey: String, toSimplified: ((String) -> String)?): String {
        if (targetKey != "zh-Hans" || toSimplified == null || text.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var pos = 0
        for (m in ANY_TAG.findAll(text)) {
            if (m.range.first > pos) sb.append(toSimplified(text.substring(pos, m.range.first)))
            sb.append(m.value)
            pos = m.range.last + 1
        }
        if (pos < text.length) sb.append(toSimplified(text.substring(pos)))
        return sb.toString()
    }

    private val LONG_TAG = Regex("""\[\[[^\[\]@]+@\d+]]""")
    private val TAG_RUN = Regex("""\[\[[^\[\]@]+@\d+]](?:[ \t]*[,，、;；]?[ \t]*\[\[[^\[\]@]+@\d+]])+""")

    /** A run of citations naming the same passage twice (`[[x@879]], [[x@879]]`) keeps it once. */
    fun dedupeTags(text: String): String = TAG_RUN.replace(text) { m ->
        val tags = LONG_TAG.findAll(m.value).map { it.value }.toList()
        val distinct = tags.distinct()
        if (distinct.size == tags.size) m.value
        else distinct.joinToString(m.value.substring(LONG_TAG.find(m.value)!!.range.last + 1, LONG_TAG.findAll(m.value).elementAt(1).range.first))
    }

    /** Whole seconds since [startedAt] (both SystemClock.elapsedRealtime), never negative. */
    fun elapsedSec(startedAt: Long, now: Long): Int = if (startedAt <= 0L) 0 else ((now - startedAt) / 1000L).toInt().coerceAtLeast(0)

    /** A follow-up continues the conversation only if its prompt and a whole answer still fit the cache. */
    fun followUpFits(seqLength: Int, promptTokens: Int, answerTokens: Int, context: Int): Boolean =
        seqLength + promptTokens + answerTokens < context

    /**
     * Reciprocal-rank fusion of the dense and keyword passages (meeting summaries left out), one
     * score per passage: 1/(k+rank) in each list it appears in. No note bonus (v6 writes no notes);
     * a named speaker's passage gets [NOTE_BONUS] in the dense list; the keyword list keeps the BM25 order.
     */
    fun fuse(
        dense: List<LibrarySearch.Hit>, keyword: List<LibrarySearch.Hit>, k: Float = RRF_K,
        /** A transcript passage of a person the question names (entry id, speaker id): the note bonus too. */
        speaks: (String, Int?) -> Boolean = { _, _ -> false },
    ): List<Excerpt> {
        data class Key(val id: String, val kind: SessionIndex.Kind, val a: Int)
        val score = LinkedHashMap<Key, Float>()
        val first = HashMap<Key, Excerpt>()
        fun add(hits: List<LibrarySearch.Hit>, bonus: Boolean) {
            hits.flatMap { h -> h.passages.filter { it.kind != SessionIndex.Kind.MEETING }.map { h.entry to it } }
                .sortedByDescending { (e, p) ->
                    p.score + (if (bonus && p.kind == SessionIndex.Kind.CHUNK && speaks(e.id, p.speakerId)) NOTE_BONUS else 0f)
                }
                .forEachIndexed { rank, (e, p) ->
                    val key = Key(e.id, p.kind, p.uttIndex)
                    score[key] = (score[key] ?: 0f) + 1f / (k + rank + 1)
                    first.getOrPut(key) {
                        if (p.kind == SessionIndex.Kind.CHUNK) Excerpt(e, p.timeSec.toInt(), p.snippet, 0f, p.timeSec, a = p.uttIndex, b = p.uttEnd)
                        else Excerpt(e, p.timeSec.toInt(), p.snippet, 0f, p.timeSec)
                    }
                }
        }
        add(dense, bonus = true)
        add(keyword, bonus = false)
        return score.entries.sortedByDescending { it.value }.map { (key, v) -> first.getValue(key).copy(score = v) }
    }

    /**
     * The excerpts handed to the model, from the ranking [ranked] (routed meetings first, [retrieve]): seeds,
     * overlapping transcript passages merged, then widening by neighbour chunks while the budget lasts.
     * [tokens] counts an excerpt's text.
     */
    fun select(ranked: List<Excerpt>, p: Retrieval, tokens: (String) -> Int, src: Transcripts?, prompt: (Excerpt) -> String = { it.text }): List<Excerpt> {
        val out = ArrayList<Excerpt>()
        val cost = HashMap<Excerpt, Int>()
        var used = 0
        // The budget counts the text the model reads ([prompt]: speaker labels included).
        fun price(x: Excerpt) = tokens(prompt(x)) + HEADER_TOKENS
        /** Puts [x] (a widened or merged excerpt) in place of [olds], if the budget allows. */
        fun replace(olds: List<Excerpt>, x: Excerpt): Boolean {
            val n = price(x); val freed = olds.sumOf { cost.getValue(it) }
            if (used - freed + n > p.budgetTokens) return false
            val at = olds.minOf { out.indexOf(it) }   // where the earliest of them stood
            olds.forEach { out.remove(it); cost.remove(it) }
            out.add(at.coerceIn(0, out.size), x); cost[x] = n; used += n - freed
            return true
        }
        fun widened(x: Excerpt, a: Int, b: Int): Excerpt? = src?.span(x.entry, a, b)?.copy(score = x.score)
        /** Excerpts of [x]'s meeting overlapping or touching the utterances [a]..[b]. */
        fun touching(x: Excerpt, a: Int, b: Int) = out.filter { it.entry.id == x.entry.id && it.a >= 0 && it.a <= b + 1 && it.b >= a - 1 }
        val cappedNotes = ArrayList<Excerpt>()
        for (c in ranked) {
            if (out.size >= minOf(p.seeds, p.maxExcerpts)) break
            // A note and its transcript chunk, or a meeting imported twice, can carry the same words: one excerpt is enough.
            if (out.any { it.text == c.text }) continue
            val near = if (c.a >= 0) touching(c, c.a, c.b) else emptyList()
            if (near.isNotEmpty()) {
                val a = minOf(c.a, near.minOf { it.a }); val b = maxOf(c.b, near.maxOf { it.b })
                if (near.size == 1 && near[0].a <= c.a && near[0].b >= c.b) continue   // already inside
                widened(c, a, b)?.let { replace(near, it.copy(score = near.maxOf { n -> n.score })) }
                continue
            }
            val n = price(c)
            if (used + n > p.budgetTokens) continue
            if (c.a < 0 && p.noteShare != null && out.filter { it.a < 0 }.sumOf { cost.getValue(it) } + n > p.budgetTokens * p.noteShare) { cappedNotes += c; continue }
            out += c; cost[c] = n; used += n
        }
        if (src != null) repeat(p.widen) {
            for (dir in intArrayOf(1, -1)) {
                for (x in out.toList()) {
                    if (x !in out || x.a < 0) continue
                    val cs = src.chunks(x.entry)
                    val r = if (dir > 0) cs.firstOrNull { it.last > x.b && it.first <= x.b + 1 } else cs.lastOrNull { it.first < x.a && it.last >= x.a - 1 }
                    if (r == null) continue
                    val a = minOf(x.a, r.first); val b = maxOf(x.b, r.last)
                    val olds = listOf(x) + touching(x, a, b).filter { it !== x }
                    val a2 = minOf(a, olds.minOf { it.a }); val b2 = maxOf(b, olds.maxOf { it.b })
                    widened(x, a2, b2)?.let { replace(olds, it) }
                }
            }
        }
        // The cap only gives the transcript first call: budget it left unused goes back to the skipped notes.
        for (c in cappedNotes) {
            if (out.size >= minOf(p.seeds, p.maxExcerpts)) break
            if (out.any { it.text == c.text }) continue
            val n = price(c)
            if (used + n > p.budgetTokens) continue
            out += c; cost[c] = n; used += n
        }
        return out
    }

    /**
     * Meeting routing: the [n] meetings ranked first by reciprocal-rank fusion of two meeting scores —
     * the mean cosine of its 3 best passages (dense, summaries left out) and the sum of its 3 best BM25
     * scores (keyword). Empty when [n] ≤ 0.
     */
    fun routeMeetings(dense: List<LibrarySearch.Hit>, keyword: List<LibrarySearch.Hit>, n: Int): Set<String> {
        if (n <= 0) return emptySet()
        val score = LinkedHashMap<String, Float>()
        fun add(per: List<Pair<String, Float>>) = per.sortedByDescending { it.second }.forEachIndexed { r, (id, _) ->
            score[id] = (score[id] ?: 0f) + 1f / (RRF_K + r + 1)
        }
        add(dense.mapNotNull { h ->
            val top = h.passages.filter { it.kind != SessionIndex.Kind.MEETING }.map { it.score }.sortedDescending().take(3)
            if (top.isEmpty()) null else h.entry.id to top.sum() / 3f
        })
        add(keyword.map { h -> h.entry.id to h.passages.map { it.score }.sortedDescending().take(3).sum() })
        return score.entries.sortedByDescending { it.value }.take(n).map { it.key }.toSet()
    }

    /** A citation checked against the excerpts the model was given for THIS answer: the exact tag, else the
     *  nearest excerpt of the same meeting (a mistyped second), else null — a meeting it was never shown,
     *  or an id it invented. */
    fun cite(id: String, sec: Int, excerpts: List<Excerpt>): Excerpt? {
        val same = excerpts.filter { it.entry.id == id }
        return same.firstOrNull { it.sec == sec } ?: same.minByOrNull { kotlin.math.abs(it.sec - sec) }
    }

    private val _phase = MutableStateFlow<Phase>(Phase.Idle)
    val phase: StateFlow<Phase> = _phase
    private val _turns = MutableStateFlow<List<Turn>>(emptyList())
    val turns: StateFlow<List<Turn>> = _turns

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private var engine: MfaEngine? = null
    private var tok: SpTokenizer? = null
    private var session: MfaSession? = null
    private var modelId: String? = null
    private var job: Job? = null
    private var nextK = 1
    /** The language of the conversation's system prompt: the first question's ([answerLanguage]). */
    @Volatile private var convLang: String? = null

    /** Ask is ready once the phone supports the summarizer (RAM >= 7 GiB) and both the search
     *  embedding model and the installed summarizer (Prime6 v2 RC2) are present. */
    fun available(context: Context): Boolean =
        LlmRegistry.summarizerSupported(studio.primeminutes.core.config.ConfigStore.totalMem(context)) &&
            EmbedHost.ready(context) && ModelManager(context).llmReady(askSpec(context))

    /** The model Ask runs on: directly the installed summarizer (Prime6 v2 RC2, loaded at its 4k auxCtx). */
    fun askSpec(context: Context): studio.primeminutes.core.models.LlmSpec =
        ModelManager(context).readerSpec(studio.primeminutes.core.config.TranscriptionConfig.Holder.config.llmModelId)

    fun busy(): Boolean = studio.primeminutes.service.RunRegistry.busy

    /** DEV (debug builds, `--ei vox_ask_repeat N`): asks the same question again N times once answered,
     *  to time the warm path (embedder and reader resident). */
    @Volatile var devRepeat = 0

    /** Milliseconds the last question's retrieval took (logs, the eval harness, the latency report). */
    @Volatile var lastRetrievalMs = 0L
        private set

    /**
     * Asks [question] over [entries]. A follow-up question keeps the conversation (the model's KV
     * cache holds the earlier turns); [reset] starts over. Streams into [turns].
     * [meeting]: the in-meeting Ask (docs/design/in-session-search-ask.md) — retrieval over that one
     * meeting only, no meeting routing, and the answered question kept in its [AskHistory].
     */
    fun ask(context: Context, entries: List<SessionLibrary.Entry>, question: String, uiLanguage: String, meeting: SessionLibrary.Entry? = null) {
        val app = context.applicationContext
        job?.cancel()
        job = scope.launch {
            if (busy()) { Log.i(TAG, "refused: a job is running"); _phase.value = Phase.Busy; return@launch }
            try {
                _startedAt.value = android.os.SystemClock.elapsedRealtime()
                _phase.value = Phase.Retrieving
                val tRetrieve = System.nanoTime()
                val excerpts = (if (meeting != null) retrieveIn(app, meeting, question, uiLanguage) else retrieve(app, entries, question, uiLanguage)).map { it.copy(k = nextK++) }
                lastRetrievalMs = (System.nanoTime() - tRetrieve) / 1_000_000
                Log.i(TAG, "retrieved ${excerpts.size} excerpts in $lastRetrievalMs ms (${if (meeting != null) "this meeting" else "${entries.size} meetings"})")
                val pool = _turns.value.flatMap { it.excerpts } + excerpts
                _turns.value = _turns.value + Turn(question, "", excerpts, false, pool)
                _phase.value = Phase.Reading(excerpts.size)
                // The model is opened, prompted and run under the lock: release() cannot close the
                // engine under a running generate (cancel() makes that generate return first).
                mutex.withLock {
                    val s = open(app)
                    s.resume()
                    val sb = StringBuilder()
                    val first = _turns.value.size == 1
                    val answerLang = answerLanguage(question, uiLanguage)
                    // The system prompt is the first question's language; a follow-up in another language
                    // gets the card's word for its own (the conversation's cached prefix stays as it is).
                    if (first || convLang == null) convLang = answerLang
                    val sysLang = convLang ?: answerLang
                    val t = s.template
                    val c = card(app)
                    val prompt = buildString {
                        if (first) { append(t.p0); append(system(sysLang, c)); append(t.p1) }
                        else append(t.p3)
                        append(excerptsAndQuestion(c, excerpts, answerLang, asked(c, question, uiLanguage, sysLang))); append(t.p2)
                    }
                    val tPrompt = System.nanoTime()
                    val card = c
                    val toks = s.tokenize(prompt, special = true)
                    lastPromptTokens = toks.size
                    // A follow-up that would leave no room for a whole answer, or that the cache refuses,
                    // starts a fresh conversation with this question only (the answer was cut short before).
                    if (!first && !followUpFits(s.seqLength(), toks.size, card.ask.answerTokens, engine?.context ?: 0)
                        || s.append(toks) < 0) {
                        Log.i(TAG, "prompt does not fit the conversation (${s.seqLength()} + ${toks.size} + ${card.ask.answerTokens}): fresh conversation")
                        s.reset()
                        convLang = answerLang
                        val fresh = t.p0 + system(answerLang, card) + t.p1 + excerptsAndQuestion(card, excerpts, answerLang, asked(card, question, uiLanguage, answerLang)) + t.p2
                        val freshToks = s.tokenize(fresh, special = true)
                        if (s.append(freshToks) < 0) {
                            // A cancel also refuses the append: that is no error to show.
                            kotlin.coroutines.coroutineContext.ensureActive()
                            if (AskCitations.overflows(freshToks.size, engine?.context ?: 0)) throw PromptTooLong()
                            error("the model refused the prompt")
                        }
                    }
                    val pre = engine?.lastStats   // the prompt's prefill (append runs its own generate call)
                    val t0 = System.nanoTime()
                    var tFirst = 0L
                    var cut = false
                    val targetKey = answerKey(answerLang)
                    val toSimplified: ((String) -> String)? =
                        if (targetKey == "zh-Hans") runCatching {
                            studio.primeminutes.core.text.OpenCcConverter.get(app, studio.primeminutes.core.text.ChineseScript.SIMPLIFIED)::convert
                        }.getOrNull() else null
                    // Prime6's vocabulary has no `[[` / `]]` tokens: `[` breaks DRY sequences so the [[k]] tags can repeat.
                    // generateWith passes controls=null (minProse=0, ban=emptySet()), so Ask never triggers summary-only
                    // min-length <eos> bans or `# 計畫：` continuation.
                    val askSampler = askSamplerFor(card)
                    s.generateWith(card.ask.answerTokens, "", askSampler) { piece ->
                        if (busy()) { cut = true; s.cancel() }   // a job started: the pipeline wins
                        if (tFirst == 0L) { tFirst = System.nanoTime(); _phase.value = Phase.Answering }
                        sb.append(piece)
                        publish(polishAnswer(expandTags(sb.toString(), pool, card.ask.citationPattern), targetKey, toSimplified), done = false)
                    }
                    val st = engine?.lastStats
                    Log.i(TAG, "answered in ${(System.nanoTime() - tPrompt) / 1_000_000} ms: prefill ${pre?.prefilled} tok (${pre?.reused} reused) ${pre?.prefillSec}s, first token ${(tFirst - t0) / 1_000_000} ms, ${st?.generated} tok ${st?.decodeSec}s${if (cut) ", cut by a job" else ""}")
                    val answer = polishAnswer(expandTags(sb.toString().trim(), pool, card.ask.citationPattern), targetKey, toSimplified)
                    if (BuildConfig.DEBUG) {
                        // DEV: the answer and the excerpt tags, so a device run can be checked from logcat.
                        Log.d(TAG, "excerpts: " + excerpts.joinToString(" ") { "[[${it.k}]]=[[${it.entry.id}@${it.sec}]]" })
                        if (System.getProperty("vox.askdump") != null || android.util.Log.isLoggable("primeminutes-askdump", Log.DEBUG))
                            render(excerpts, answerLang).lines().forEach { Log.d("primeminutes-askdump", it) }
                        Log.d(TAG, "answer: " + answer.replace("\n", " ⏎ "))
                    }
                    publish(answer, done = true)
                    if (meeting != null && answer.isNotBlank() && !cut) withContext(Dispatchers.IO) {
                        AskHistory.append(meeting.dir, AskHistory.Item(question.trim(), answer, System.currentTimeMillis(), excerpts.map { it.sec to it.at }))
                    }
                    _phase.value = if (busy() && sb.isBlank()) Phase.Busy else Phase.Idle
                    if (BuildConfig.DEBUG && devRepeat > 0) { devRepeat--; scope.launch { kotlinx.coroutines.delay(500); ask(app, entries, question, uiLanguage, meeting) } }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                publish(currentAnswer(), done = true); _phase.value = Phase.Idle; throw e
            } catch (e: Exception) {
                Log.w(TAG, "ask failed", e)
                publish(currentAnswer(), done = true)
                _phase.value = Phase.Failed(e.message ?: e.javaClass.simpleName, tooLong = e is PromptTooLong)
            }
        }
    }

    private class PromptTooLong : IllegalStateException("prompt does not fit")

    /** Stops the answer in progress (the model stays loaded for a follow-up). */
    fun cancel() { session?.cancel(); job?.cancel(); job = null }

    /** Forgets the conversation and frees the reader model (the sheet closed). */
    fun release() {
        cancel()
        _turns.value = emptyList(); nextK = 1; convLang = null
        _phase.value = Phase.Idle
        scope.launch { mutex.withLock { close() } }
    }

    /** Frees the reader model under memory pressure, after any answer in progress; the next
     *  question reloads it (it only loses the prompt-prefix reuse). */
    fun trim() {
        scope.launch { mutex.withLock { if (engine != null) { close(); Log.i(TAG, "reader unloaded (memory pressure)") } } }
    }

    fun reset() {
        cancel(); _turns.value = emptyList(); nextK = 1; convLang = null; _phase.value = Phase.Idle
        // Under the lock, after the cancelled answer has left the model: resetting the session from
        // the caller's thread raced the native generate still unwinding on the worker.
        scope.launch { mutex.withLock { session?.reset(); session?.resume() } }
    }

    private fun currentAnswer() = _turns.value.lastOrNull()?.answer ?: ""

    private fun publish(answer: String, done: Boolean) {
        val ts = _turns.value
        if (ts.isEmpty()) return
        _turns.value = ts.dropLast(1) + ts.last().copy(answer = answer, done = done)
    }

    /** Hybrid retrieval: dense (when the embedder is there) and keyword passages, meeting routing
     *  ([routeMeetings]), [fuse], then [select] with [retrieval]. */
    internal suspend fun retrieve(app: Context, entries: List<SessionLibrary.Entry>, question: String, uiLanguage: String = "en"): List<Excerpt> {
        val p = cardRetrieval(app, retrieval)
        LibrarySearch.refresh(app, entries)
        val depth = if (p.routeMeetings > 0) maxOf(p.perMeeting, p.routeDepth) else p.perMeeting
        val t0 = System.nanoTime()
        val qv = EmbedHost.use(app, 2) { it.embed(Embedder.Prompts.query(question)) }
        val t1 = System.nanoTime()
        val dense = if (qv != null) LibrarySearch.dense(app, entries, qv, maxPassages = depth, snippetChars = 1200) else emptyList()
        val english = AskRanking.englishQuestion(question)
        val keyword = lexical(english, dense, LibrarySearch.keyword(app, entries, question, maxPassages = depth, snippetChars = 1200))
        Log.d(TAG, "library: embed ${(t1 - t0) / 1_000_000} ms, passes ${(System.nanoTime() - t1) / 1_000_000} ms")
        // "What did Mark say": the meetings Mark is linked in are routed first, and his lines get the
        // note bonus (retrieval only: the excerpts already carry "Mark:", the prompt is unchanged).
        val named = studio.primeminutes.core.people.PeopleRouting.mentioned(
            question, studio.primeminutes.core.people.PeopleStore.doc.value, studio.primeminutes.core.people.PeopleStore.fold(app))
        val personMeetings = studio.primeminutes.core.people.PeopleRouting.meetingsOf(
            if (named.isEmpty()) emptyMap() else studio.primeminutes.core.people.PeopleStore.allLinks(app), named)
        val routed = personMeetings.keys.takeIf { it.isNotEmpty() }?.let { ids ->
            routeMeetings(dense.filter { it.entry.id in ids }, keyword.filter { it.entry.id in ids }, maxOf(p.routeMeetings, 1)).ifEmpty { null }
        } ?: routeMeetings(dense, keyword, p.routeMeetings)
        // The other meetings keep perMeeting candidates per list (the passages are in score order).
        fun trim(hs: List<LibrarySearch.Hit>) = hs.map { h -> if (h.entry.id in routed) h else h.copy(passages = h.passages.take(p.perMeeting)) }
        val trimmed = trim(keyword)
        val fused = fuse(trim(dense), trimmed, p.rrfK) { id, sid -> sid != null && personMeetings[id]?.contains(sid) == true }
        val routedFirst = fused.filter { it.entry.id in routed } + fused.filter { it.entry.id !in routed }
        val t = mutex.withLock { tok ?: tokenizer(app) }
        val src = object : Transcripts {
            override fun chunks(e: SessionLibrary.Entry) = LibrarySearch.chunkRanges(e)
            override fun span(e: SessionLibrary.Entry, a: Int, b: Int) = LibrarySearch.span(e, a, b)?.let { x ->
                Excerpt(e, x.timeSec.toInt(), x.snippet, 0f, x.timeSec, a = x.uttIndex, b = x.uttEnd)
            }
        }
        if (routed.isNotEmpty()) Log.d(TAG, "routed to ${routed.joinToString()}" + if (named.isNotEmpty()) " (people ${named.size})" else "")
        val speak = speakerText(app, uiLanguage)
        val inScope = if (routed.isEmpty()) entries else entries.filter { it.id in routed }
        val ranked = calibrate(app, inScope, question, routedFirst, trimmed, p, { t.encode(speak(it)).size }, src, { it in routed || routed.isEmpty() }, personMeetings)
        val q = if (english) p.copy(noteShare = AskRanking.EN_NOTE_SHARE) else p
        return withContext(Dispatchers.Default) { select(ranked, q, { t.encode(it).size }, src, speak).map { it.copy(prompt = speak(it)) } }
    }

    /**
     * The in-meeting retrieval: dense (when the meeting is indexed and the embedder is there) and keyword
     * passages of [e] only, [routeDepth][Retrieval.routeDepth] candidates per list (what a routed meeting
     * gets in [retrieve]), no routing, [fuse], then [select]. A meeting not indexed yet is cut on the fly
     * for the keyword half (the index is requested meanwhile).
     */
    internal suspend fun retrieveIn(app: Context, e: SessionLibrary.Entry, question: String, uiLanguage: String = "en"): List<Excerpt> {
        val p = cardRetrieval(app, retrieval)
        LibrarySearch.load(app, e)
        val depth = maxOf(p.perMeeting, p.routeDepth)
        val indexed = withContext(Dispatchers.IO) { LibrarySearch.indexed(e) }
        if (!indexed && EmbedHost.ready(app)) studio.primeminutes.core.embed.LibraryIndexer.request(app, e.id)
        val t0 = System.nanoTime()
        val qv = if (indexed) EmbedHost.use(app, 2) { it.embed(Embedder.Prompts.query(question)) } else null
        val t1 = System.nanoTime()
        val dense = if (qv != null) LibrarySearch.dense(app, listOf(e), qv, maxPassages = depth, snippetChars = 1200) else emptyList()
        val english = AskRanking.englishQuestion(question)
        val keyword = lexical(english, dense, LibrarySearch.keyword(app, listOf(e), question, maxPassages = depth, snippetChars = 1200, unindexed = true))
        Log.d(TAG, "this meeting: embed ${(t1 - t0) / 1_000_000} ms, passes ${(System.nanoTime() - t1) / 1_000_000} ms, indexed $indexed")
        val named = studio.primeminutes.core.people.PeopleRouting.mentioned(
            question, studio.primeminutes.core.people.PeopleStore.doc.value, studio.primeminutes.core.people.PeopleStore.fold(app))
        val speakers = if (named.isEmpty()) emptySet() else studio.primeminutes.core.people.PeopleRouting.meetingsOf(
            studio.primeminutes.core.people.PeopleStore.allLinks(app), named)[e.id].orEmpty()
        val fused = fuse(dense, keyword, p.rrfK) { _, sid -> sid != null && sid in speakers }
        val t = mutex.withLock { tok ?: tokenizer(app) }
        val src = object : Transcripts {
            override fun chunks(e: SessionLibrary.Entry) = LibrarySearch.chunkRanges(e, unindexed = true)
            override fun span(e: SessionLibrary.Entry, a: Int, b: Int) = LibrarySearch.span(e, a, b)?.let { x ->
                Excerpt(e, x.timeSec.toInt(), x.snippet, 0f, x.timeSec, a = x.uttIndex, b = x.uttEnd)
            }
        }
        val speak = speakerText(app, uiLanguage)
        val ranked = calibrate(app, listOf(e), question, fused, keyword, p, { t.encode(speak(it)).size }, src, { true }, mapOf(e.id to speakers))
        val q = if (english) p.copy(noteShare = AskRanking.EN_NOTE_SHARE) else p
        return withContext(Dispatchers.Default) { select(ranked, q, { t.encode(it).size }, src, speak).map { it.copy(prompt = speak(it)) } }
    }

    private fun lexical(english: Boolean, dense: List<LibrarySearch.Hit>, keyword: List<LibrarySearch.Hit>): List<LibrarySearch.Hit> =
        if (AskRanking.usesKeywords(english, dense.flatMap { h -> h.passages.filter { it.kind == SessionIndex.Kind.CHUNK }.map { it.snippet } })) keyword else emptyList()

    /**
     * [AskRanking]'s two corrections of the fused ranking [fused]: under an English question the
     * English transcripts among [scope] (the routed meetings) lead with their own matching utterances,
     * a named person's ([people]: meeting id to speaker ids) first; the passages with the question's
     * rare name or identifier lead the rest, those of [routed] meetings first.
     */
    private suspend fun calibrate(
        app: Context, scope: List<SessionLibrary.Entry>, question: String, fused: List<Excerpt>,
        keyword: List<LibrarySearch.Hit>, p: Retrieval, price: (Excerpt) -> Int, src: Transcripts,
        routed: (String) -> Boolean, people: Map<String, Set<Int>>,
    ): List<Excerpt> = withContext(Dispatchers.Default) {
        val table = studio.primeminutes.core.text.OpenCcConverter.simplifiedChars(app)
        val kw = keyword.flatMap { h -> h.passages.map { h.entry to it } }.sortedByDescending { it.second.score }
            .map { (e, x) -> Excerpt(e, x.timeSec.toInt(), x.snippet, x.score, x.timeSec) }
        val anchored = AskRanking.anchored(
            question, fused, kw, { studio.primeminutes.core.embed.Keywords.fold(it, table) }, { routed(it.entry.id) },
        )
        if (!AskRanking.englishQuestion(question)) return@withContext anchored
        val meetings = scope.mapNotNull { e ->
            LibrarySearch.speakerLines(e)?.second?.takeIf { us -> AskRanking.englishTranscript(us.map { it.text }) }?.let { e to it }
        }
        val named: ((Int, Int) -> Boolean)? = if (people.values.all { it.isEmpty() }) null else { m, i ->
            meetings[m].second[i].speaker?.let { people[meetings[m].first.id]?.contains(it) } == true
        }
        val hits = AskRanking.englishSpans(question, meetings.map { (_, us) -> us.map { it.text } }, named)
            .mapNotNull { s -> src.span(meetings[s.meeting].first, s.a, s.b)?.copy(score = s.score) }
        if (hits.isEmpty()) anchored
        else AskRanking.lead(hits, anchored, p.budgetTokens, AskRanking.EN_SHARE) { price(it) + HEADER_TOKENS }
    }

    /**
     * An excerpt's text as the model reads it, when the card asks for speakers ([ModelCard.AskCard.speakerLine]):
     * a transcript excerpt line by line, each utterance with its speaker as the meeting shows it (the user's name,
     * else the interface's "語者 N" / "Speaker N"); a note's S-numbers resolved the same way. Without the card's
     * format, or the meeting not loaded, the text as indexed.
     */
    private fun speakerText(app: Context, uiLanguage: String): (Excerpt) -> String {
        val c = card(app).ask
        if (c.speakerLine == null) return { it.text }
        val res = runCatching {
            val conf = android.content.res.Configuration(app.resources.configuration).apply { setLocale(java.util.Locale.forLanguageTag(uiLanguage)) }
            app.createConfigurationContext(conf).resources
        }.getOrDefault(app.resources)
        val unnamed = HashMap<Int, String>()
        fun unnamedLabel(id: Int) = unnamed.getOrPut(id) { res.getString(studio.primeminutes.R.string.speaker_n, id + 1) }
        return { x -> speakerTextOf(x, c, ::unnamedLabel) ?: x.text }
    }

    /** [speakerText] for one excerpt over the meeting [LibrarySearch] holds; null when it is not loaded. */
    internal fun speakerTextOf(x: Excerpt, c: ModelCard.AskCard, unnamed: (Int) -> String): String? {
        val (names, utts) = LibrarySearch.speakerLines(x.entry) ?: return null
        fun label(id: Int) = names[id]?.takeIf { it.isNotBlank() } ?: unnamed(id)
        if (x.a < 0) return studio.primeminutes.core.reader.SpeakerRefs.resolve(x.text, ::label, utts.mapNotNull { it.speaker }.toSet())
        val us = utts.subList(x.a.coerceAtMost(utts.size), (x.b + 1).coerceIn(x.a.coerceAtMost(utts.size), utts.size))
        // One line per speaker turn: consecutive utterances of the same speaker are joined under one label.
        val out = ArrayList<String>(); var cur: Int? = null; val sb = StringBuilder()
        fun flush() { if (sb.isNotEmpty()) out += c.line(cur?.let(::label), sb.toString()); sb.setLength(0) }
        for (u in us) { if (sb.isNotEmpty() && u.speaker != cur) flush(); if (sb.isNotEmpty()) sb.append(' '); sb.append(u.text); cur = u.speaker }
        flush()
        return out.joinToString("\n").ifEmpty { null }
    }

    /** The excerpts as the reader sees them. Outside Chinese, amounts are written in digits (ChineseAmounts). */
    internal fun render(xs: List<Excerpt>, lang: String, ask: ModelCard.AskCard = card().ask): String = buildString {
        if (xs.isEmpty()) { append(ask.noExcerpts + "\n"); return@buildString }
        ask.ordered(xs).forEachIndexed { i, x ->
            append(ask.tag(x.k)); append(' '); append(x.entry.title ?: ""); append(" · "); append(ReaderProtocol.formatTs(x.sec))
            append('\n'); append((x.prompt ?: x.text).trim().let { if (lang.startsWith("zh")) it else ChineseAmounts.toDigits(it) }); append("\n\n")
        }
    }

    /** The card's system prompt for a language tag (Simplified Chinese, Traditional Chinese or English). */
    private fun system(lang: String, c: ModelCard = card()): String = c.let { it.withHeader(it.ask.system(answerKey(lang))) }

    /** The user turn's body: the question first when the card asks for it (`question_before`), the excerpts (in the
     *  card's order, with its tags), then the question in the card's `question_after` template. Without those
     *  fields: excerpts, a blank line, the question (unchanged). */
    internal fun excerptsAndQuestion(card: ModelCard, xs: List<Excerpt>, lang: String, question: String): String = buildString {
        card.ask.before(question)?.let { append(it); append("\n") }
        append(render(xs, lang, card.ask)); append("\n\n"); append(card.ask.after(question))
    }

    /** [r] with the card's K and excerpt budget when it sets them. */
    private fun cardRetrieval(app: Context, r: Retrieval): Retrieval {
        val a = runCatching { card(app).ask }.getOrNull() ?: return r
        return r.copy(maxExcerpts = a.maxExcerpts ?: r.maxExcerpts, budgetTokens = a.excerptTokens ?: r.budgetTokens)
    }

    /** The card's answer-language key (`zh-Hans`, `zh-Hant`, `en`) of a language tag. */
    internal fun answerKey(lang: String): String = when {
        lang.startsWith("zh") && (lang.contains("Hans") || lang.endsWith("CN") || lang.endsWith("SG")) -> "zh-Hans"
        lang.startsWith("zh") -> "zh-Hant"
        else -> "en"
    }

    /** The answer follows the QUESTION's language ([MeetingLanguage] on the question: an English
     *  question on a Chinese interface is answered in English); a question too short or too mixed to
     *  tell, or Chinese on a Chinese interface, follows the interface (and its script). */
    internal fun answerLanguage(question: String, uiLanguage: String): String {
        val q = MeetingLanguage.detect(listOf(question), MeetingLanguage.QUESTION_UNITS)
        return when {
            q == null -> uiLanguage
            q == "zh" && uiLanguage.startsWith("zh") -> uiLanguage
            q == "zh" -> "zh-TW"
            else -> q
        }
    }

    /** The question as the model reads it in a conversation whose system prompt is [systemLang]'s:
     *  followed by the card's word for the answer's language when that differs (`ask.answer_in`). */
    internal fun asked(card: ModelCard, question: String, uiLanguage: String, systemLang: String): String {
        val want = answerKey(answerLanguage(question, uiLanguage))
        val tail = if (want != answerKey(systemLang)) card.ask.answerIn[want].orEmpty() else ""
        return question.trim() + tail
    }

    /** The sampler Ask passes to [MfaSession.generateWith]: the card's Ask sampler (or default sampler)
     *  with `[` always preserved as a DRY breaker so `[[k]]` citations are never penalized. */
    internal fun askSamplerFor(card: ModelCard): studio.primeminutes.core.models.SamplerProfile {
        val base = card.ask.sampler ?: card.sampler
        return base.copy(dryBreakers = (base.dryBreakers + "[").distinct())
    }

    /** The card of the model loaded for Ask (else the active summarizer). */
    internal fun card(app: Context? = null) =
        modelId?.let(LlmRegistry::byId)?.card
            ?: app?.let { askSpec(it).card }
            ?: LlmRegistry.runnable(studio.primeminutes.core.config.TranscriptionConfig.Holder.config.llmModelId) { false }.card

    private fun tokenizer(app: Context): SpTokenizer {
        tok?.let { return it }
        val spec = askSpec(app)
        return SpTokenizer.load(ModelManager(app).llmTokenizer(spec).path).also { tok = it }
    }

    /** Loads the summarizer model at `spec.auxCtx` (4096) on CPU, reusing its XNNPACK weight cache. */
    private fun open(app: Context): MfaSession {
        val spec = askSpec(app)
        session?.takeIf { modelId == spec.id }?.let { return it }
        close()
        val mm = ModelManager(app)
        check(mm.llmReady(spec)) { "Ask model not downloaded" }
        val dir = mm.llmDir(spec)
        val t0 = System.nanoTime()
        // The engine wants the directory of the main graph (e.g. v2-rc2/), while the weight cache sits at the spec root.
        val e = MfaEngine.load(
            File(dir, spec.mainFile).parentFile!!.path, ctx = spec.auxCtx, threads = HwInfo.threads(app),
            weightCache = File(dir, ModelManager.WEIGHT_CACHE).path, main = File(dir, spec.mainFile).path, stopIds = spec.template.stopIds,
        )
        Log.i(TAG, "reader loaded for Ask in ${(System.nanoTime() - t0) / 1_000_000} ms")
        val t = tokenizer(app)
        return MfaSession(e, t, spec.sampler.topK, spec.sampler.topP, template = spec.template).also { engine = e; session = it; modelId = spec.id }
    }

    private fun close() {
        session = null; modelId = null
        engine?.close(); engine = null
        tok?.close(); tok = null
    }
}
