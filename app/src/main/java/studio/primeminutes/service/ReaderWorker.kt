package studio.primeminutes.service

import studio.primeminutes.core.library.Bookmarks
import studio.primeminutes.core.library.LiveBookmarks
import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import studio.primeminutes.R
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.events.SummaryEngineFlavor
import studio.primeminutes.core.events.SummaryPhase
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.LlmSpec
import studio.primeminutes.core.models.ModelManager
import studio.primeminutes.core.models.failureText
import studio.primeminutes.core.models.isModelUnavailable
import studio.primeminutes.core.power.PowerPause
import studio.primeminutes.core.power.PowerPolicy
import studio.primeminutes.core.reader.AgentEvent
import studio.primeminutes.core.reader.AgentState
import studio.primeminutes.core.reader.ReaderProtocol
import studio.primeminutes.core.text.ZhTidy
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File

/** Total RAM from which ASR + diarization and the reader run concurrently. A 5 GB phone reports
 *  ~4.5 GiB of totalMem, so the gate is 4 GiB: 5 GB phones and up pass, 4 GB phones (~3.6 GiB) do
 *  not. Validated 2026-11-04 on a Galaxy A53 (7.2 GiB) with 2.9 GB of hot ballast (~4.3 GiB left):
 *  a 6 min import ran live to the end (app ~1.25 GB PSS, no kill, guard clean). */
private const val LIVE_READER_MIN_RAM = 4L * 1024 * 1024 * 1024
/** The SWA window of the v6 (Prime6) graphs for the engine's append-only guard: 512, the Prime6 SWA ring (as iOS). */
private const val ONE_PASS_SWA_WINDOW = 512
/** How often a live reading picks up the newest transcript snapshot. */
private const val LIVE_FEED_MS = 400L

/**
 * Whether Stop aborts a reading of generation [gen]. A session's own reading (no library entry: a
 * re-summarize, an import) always; a queue item's ([TranscriptionService.QUEUE_GEN]) when the queue
 * drain is what is stopped ([queueStop]) — it stays queued, paused, like a Stop during its
 * transcription. A finished recording handed to the worker (its own gen, with an entry) keeps going.
 */
internal fun stopAbortsRead(gen: Int, hasEntry: Boolean, queueStop: Boolean): Boolean =
    !hasEntry || (queueStop && gen == TranscriptionService.QUEUE_GEN)

/**
 * The summary worker (core/reader), split out of [TranscriptionService]: ONE summarizer for every
 * meeting, in order.
 *
 * The reader is not bound to a run. Meetings to read (a live recording, a queued talk, an import,
 * a re-summarize) are tasks in one ordered queue; the worker reads ONE meeting to the end — summary,
 * title, library save — before moving to the next, and only an abort cuts it short. A new
 * recording therefore no longer kills the previous meeting's reading: "Next talk" / "Stop & save"
 * hand their final transcript over and the worker finishes it while the next talk is recorded,
 * then catches up on that one with the model still loaded. Below the live-RAM gate the worker
 * never holds the model while a recording runs (it waits, and gives way if one starts).
 */
internal class ReaderWorker(
    private val host: Host,
    /** Tests: read with this model instead of loading the real one. */
    private val testLlm: studio.primeminutes.core.reader.ReaderLlm? = null,
    private val loads: Loads = Loads(),
) {
    /** What the worker needs from the service: its context and scope, the status line,
     *  notifications, download progress and the queue's fingerprint. */
    interface Host {
        val context: Context
        val scope: CoroutineScope
        suspend fun emitEvent(e: TranscriptEvent)
        suspend fun emitDownloadStatus(text: String)
        fun updateNotification(text: String)
        fun notifyItemFailed(title: String)
        fun notifySessionReady(title: String)
        fun dlBegin(key: String, totalBytes: Long)
        fun dlEnd(key: String)
        fun reportDownload(gen: Int, key: String, msgRes: Int, frac: Float)
        fun downloadsDone(gen: Int)
        /** The download of a stopped reading ended: it has no word to say, but its percentage must not stay up. */
        fun releaseDownloadLine()
        fun transcriptFingerprint(cfg: TranscriptionConfig): String
        fun outputConverter(cfg: TranscriptionConfig): OpenCcConverter?
        fun threads(): Int
        /** The worker ran out of tasks: the service may stop if nothing else runs. */
        fun onReaderIdle()
    }

    private val ctx get() = host.context

    /** What the summary phase produced — captured so the recording pipeline can auto-save the
     *  finished session into the library ([SessionLibrary.attachResults]). */
    data class SummaryResult(val title: String?, val summary: String?, val paused: Boolean = false)

    /** The loaded model, shared by every task's lane (one lane at a time). */
    internal class ReaderModel(
        /** The LlmRegistry id it was loaded for: a changed setting must not keep reading with it. */
        val specId: String,
        val llm: studio.primeminutes.core.reader.ReaderLlm,
        /** Its card: protocol, sampler and prompts. */
        val card: studio.primeminutes.core.models.ModelCard,
        /** The context the graph was loaded with (tokens): a one-pass lane plans its parts in it. */
        val ctx: Int,
        /** The thread count it was loaded with (capped when the phone is hot or low, PM-25). */
        val threads: Int,
        private val cancelFn: () -> Unit,
        private val resumeFn: () -> Unit,
        private val closeFn: () -> Unit,
    ) : AutoCloseable {
        fun cancel() = cancelFn()
        /** Before each reading: a cancel stays in force until then. */
        fun resume() = resumeFn()
        override fun close() = closeFn()
    }

    /** The slow steps that bring the model in, replaced in tests. */
    internal open class Loads {
        open suspend fun download(spec: LlmSpec, models: ModelManager, report: (Float) -> Unit) { models.ensureLlmModel(spec) { report(it) } }

        /** A load of the engine that only leaves its weight cache behind. */
        open fun buildWeights(spec: LlmSpec, dir: File, cache: File, threads: Int) =
            studio.primeminutes.core.llm.MfaEngine.load(
                File(dir, spec.mainFile).parentFile!!.path, ctx = spec.maxCtx, threads = threads,
                weightCache = cache.path, main = File(dir, spec.mainFile).path, stopIds = spec.template.stopIds,
            ).close()

        open fun open(spec: LlmSpec, models: ModelManager, threads: Int): ReaderModel {
            val dir = models.llmDir(spec)
            // The mobile graphs on the forked LiteRT engine (integration note §13): CPU only, 4k,
            // the XNNPACK weight cache built on the first load next to the weights.
            val main = File(dir, spec.mainFile)
            val engine = studio.primeminutes.core.llm.MfaEngine.load(
                main.parentFile!!.path, ctx = spec.maxCtx, threads = threads,
                weightCache = File(dir, ModelManager.WEIGHT_CACHE).path, main = main.path, stopIds = spec.template.stopIds,
            )
            // One pass (v6, 32k, sliding-window graph): the lane only appends; the guard turns any backward edit into a
            // full re-prefill instead of a corrupt SWA ring (512 = the Prime6 SWA ring, as iOS ReaderFactory).
            engine.setSwaGuard(ONE_PASS_SWA_WINDOW)
            // SWA ring snapshots (card): the title call forks from the minutes' cache instead of a full re-prefill.
            (spec.card.onePass?.swaSnapshots ?: spec.card.brief?.swaSnapshots)?.takeIf { it > 0 }?.let(engine::setSwaSnapshots)
            val tok = studio.primeminutes.core.llm.SpTokenizer.load(File(dir, spec.tokenizerFile).path)
            val session = studio.primeminutes.core.llm.MfaSession(engine, tok, spec.sampler.topK, spec.sampler.topP, template = spec.template)
            return ReaderModel(
                spec.id, session, spec.card, engine.context, threads,
                cancelFn = session::cancel, resumeFn = session::resume, closeFn = { engine.close(); tok.close() },
            )
        }
    }

    /** One meeting for the worker. A live task is fed snapshots while its talk is recorded and
     *  finalized when capture ends; a static task carries its transcript (or formatted text) up front. */
    inner class ReadTask(
        val gen: Int,
        val converter: OpenCcConverter?,
        val withTitle: Boolean,
        /** Library entry the worker saves the results into (null: the caller takes the result). */
        @Volatile var entry: SessionLibrary.Entry? = null,
        val text: String? = null,
        /** The user's marks for a transcript that has no entry at hand (a re-summarize). */
        val marks: List<Double>? = null,
        val fromRecording: Boolean = RunRegistry.recordingActive,
    ) {
        @Volatile var latest: TranscriptEvent.UtteranceSnapshot? = null
        /** The live capture just got its library entry. */
        fun attachEntry(e: SessionLibrary.Entry) { entry = e }
        val final = CompletableDeferred<List<TranscriptEvent.Utterance>>()
        val result = CompletableDeferred<SummaryResult>()
        @Volatile var aborted = false
        /** Small devices: a recording started — stop now, read again from the start later. */
        @Volatile var preempted = false
        /** Nothing more is said of it, though the model may take seconds to let go. */
        val stopped get() = aborted || preempted

        /** Hand over the whole transcript at once (post-hoc reading). */
        fun complete(utterances: List<TranscriptEvent.Utterance>) {
            // A live task keeps its last live snapshot: the reader appends the final transcript's
            // tail after what it already read (index-feeding the re-attributed list would repeat lines).
            if (latest == null) latest = TranscriptEvent.UtteranceSnapshot(utterances, stable = utterances.size)
            final.complete(utterances)
        }
    }

    val readLock = Any()
    val readTasks = ArrayList<ReadTask>()          // guarded by readLock, in reading order
    @Volatile var readCurrent: ReadTask? = null
    @Volatile private var readModel: ReaderModel? = null
    private var readJob: Job? = null                        // guarded by readLock

    fun readerBusy(): Boolean = synchronized(readLock) { readTasks.isNotEmpty() }

    /** The library meetings this worker still has to finish. */
    fun heldEntries(): List<SessionLibrary.Entry> = synchronized(readLock) { readTasks.mapNotNull { it.entry } }

    /** Publish the held tasks' generations to [RunRegistry] (call under [readLock], after a change). */
    private fun publishTasks() = RunRegistry.readerTasks(readTasks.map { it.gen })

    /** Queue [task] (a task for an entry already queued or being read is not read twice). */
    fun submitRead(task: ReadTask): ReadTask = synchronized(readLock) {
        // An aborted reading stays listed until the model lets go (seconds): it is not this one. Taken for it,
        // Resume right after Stop awaited a cancelled result and the queue ended without reading anything.
        val queued = task.entry?.id?.let { id -> readTasks.firstOrNull { !it.aborted && it.entry?.id == id } }
        if (queued == null) { readTasks += task; publishTasks() }
        // Whether the task is new or already listed, the loop must be running: a listed task whose
        // loop had ended was returned here and awaited forever ("Process now" did nothing, the row
        // stayed "Queued").
        if (readJob?.isActive != true) {
            readJob = host.scope.launch(Dispatchers.IO) { readLoop() }
        }
        queued ?: task
    }

    /** Abort every task (the service is going away). */
    fun abortAll() = synchronized(readLock) { readTasks.toList() }.forEach(::abortRead)

    /** Abort [task]: dropped if waiting, cut short if being read. Its entry stays as it was. */
    fun abortRead(task: ReadTask) {
        task.aborted = true
        task.final.complete(emptyList())
        // Decided under readLock, where the loop also claims its task: checked outside it, the loop
        // could take the task between the check and the removal and read an aborted meeting.
        val current = synchronized(readLock) { (readCurrent === task).also { if (!it && readTasks.remove(task)) publishTasks() } }
        if (current) readModel?.cancel()
        task.result.completeExceptionally(CancellationException("reading aborted"))
    }

    /** Stop on the queue drain: its reading is cut short and the item stays queued (paused) with
     *  its transcript, so Resume reads it again without redoing ASR. */
    fun abortQueueRead() {
        synchronized(readLock) { readTasks.filter { stopAbortsRead(it.gen, it.entry != null, queueStop = true) } }.forEach(::abortRead)
    }

    /** A recording is starting on a device that cannot hold both models: give way. */
    fun readerYieldForRecording() {
        if (liveReaderCapable()) return
        readCurrent?.let { it.preempted = true; readModel?.cancel() }
    }

    private suspend fun readLoop() {
        val me = kotlinx.coroutines.currentCoroutineContext()[Job]
        // The loop hands over under readLock: once it finds no task it stops counting as running
        // (readJob = null) in the same critical section, so a task submitted while it winds down
        // starts a new loop instead of waiting forever on this one (seen: the queue's second item
        // stayed queued with nothing reading it). The model goes with the loop that owned it.
        var model: ReaderModel? = null
        try {
            while (true) {
                val task = synchronized(readLock) {
                    readTasks.firstOrNull() ?: run {
                        if (readJob === me) readJob = null
                        model = readModel; readModel = null
                        null
                    }
                } ?: break
                // Small devices never hold the reader beside a running speech engine: wait for the
                // capture to end, and for a live task, for its transcript to be complete.
                if (!liveReaderCapable() && (RunRegistry.recordingActive || (task.text == null && !task.final.isCompleted))) {
                    // Wait for the capture to end; never hold the reader beside it on small devices.
                    if (task.fromRecording) {
                        TranscriptionService.events.tryEmit(
                            task.gen to TranscriptEvent.PhaseChanged(SummaryPhase.DEFERRED_LOW_RAM, readerDeferred = true)
                        )
                    }
                    readModel?.close(); readModel = null
                    delay(1000); continue
                }
                val claimed = synchronized(readLock) {
                    if (task.aborted) { readTasks.remove(task); publishTasks(); false } else { readCurrent = task; true }
                }
                if (!claimed) continue
                RunRegistry.readerReading(task.gen)
                val res = runCatching { withContext(RunGen(task.gen)) { readOnce(task) } }
                readCurrent = null; RunRegistry.readerReading(null)
                if (task.preempted && !task.aborted) { task.preempted = false; continue }   // read again later
                // Save BEFORE leaving the task list: while it is listed the worker counts as busy, so
                // the service does not tear itself down (cancelling this scope) mid-save — that left a
                // finished meeting unsaved, still queued, and read a second time by the queue.
                withContext(NonCancellable) {
                    res.fold(
                        { r ->
                            // Stopped as it ended: nothing is saved, and the meeting keeps its place in the queue.
                            if (task.aborted) return@fold
                            // Saved first, then released: whoever awaits the task (the queue drain,
                            // which then clears its row's 'processing' state) must not see it done
                            // during the seconds the .m4a takes to write.
                            runCatching { readDone(task, r) }.onFailure { Log.w("primeminutes-reader", "read done failed", it) }
                            task.result.complete(r)
                        },
                        { e -> task.result.completeExceptionally(e); runCatching { readFailed(task, e) } },
                    )
                }
                synchronized(readLock) { readTasks.remove(task); publishTasks() }
            }
        } finally {
            synchronized(readLock) {
                if (readJob === me) { readJob = null; if (model == null) { model = readModel; readModel = null } }
            }
            model?.close()
            withContext(NonCancellable + Dispatchers.Main) {
                // The run that started this reading may be long over: the worker brings the service
                // down when it is the last thing running.
                if (!readerBusy()) host.onReaderIdle()
            }
        }
    }

    /** Load (downloading first if needed) the reader model. */
    internal suspend fun loadReaderModel(task: ReadTask, threads: Int): ReaderModel {
        val models = ModelManager(ctx)
        val spec = models.readerSpec(TranscriptionConfig.Holder.config.llmModelId)
        testLlm?.let { return ReaderModel(spec.id, it, spec.card, spec.maxCtx, threads, {}, {}, {}) }
        ensureLlm(task, spec, models)
        // A load holds gigabytes for seconds: none starts for a reading that is over.
        if (task.stopped) throw CancellationException("reading stopped")
        // The chosen model now loads: a model it replaced (still on the phone during a migration) can go.
        runCatching { models.reclaimReplacedLlm() }
        return loads.open(spec, models, threads)
    }

    private fun llmThreads() = PowerPolicy.llmThreads(host.threads(), PowerPolicy.read(ctx))

    /** Read one meeting to the end (runs under the task's RunGen, so its events reach its session). */
    fun readerModelId() = ModelManager(ctx).readerSpec(TranscriptionConfig.Holder.config.llmModelId).id

    internal suspend fun readOnce(task: ReadTask): SummaryResult {
        val gen = task.gen
        if (!summarizerSupported()) {
            // RC2 is the only summarizer, from 7 GiB (owner decision 2026-12-20, no smaller fallback): nothing is
            // downloaded nor loaded, the meeting is saved with its transcript only.
            task.final.await()
            if (!task.stopped) TranscriptionService.events.tryEmit(gen to TranscriptEvent.Status(ctx.getString(R.string.svc_summary_unsupported, LlmRegistry.RC2_MIN_RAM_GB)))
            return SummaryResult(null, null)
        }
        TranscriptionService.events.tryEmit(gen to TranscriptEvent.Agent(AgentEvent.State(AgentState.STARTING)))
        if (task.text != null || task.fromRecording) {
            TranscriptionService.events.tryEmit(gen to TranscriptEvent.Progress(0f, reset = true))
        }
        if (task.fromRecording || task.text != null || task.final.isCompleted) {
            TranscriptionService.events.tryEmit(gen to TranscriptEvent.PhaseChanged(SummaryPhase.LOADING_MODEL))
        }
        // The model setting changed since this one was loaded (E2B ↔ E4B): load the chosen one.
        // A model being replaced keeps reading until its successor is installed (LlmRegistry.runnable).
        val wanted = readerModelId()
        pauseIfBatteryLow(task)
        val threads = llmThreads()
        readModel?.takeIf { it.specId != wanted || it.threads != threads }?.let { it.close(); readModel = null }
        Log.i("primeminutes-reader", "reader model: wanted=$wanted loaded=${readModel?.specId}")
        val model = readModel ?: loadReaderModel(task, threads).also { readModel = it }
        model.resume()
        // Stopped while the model loaded: [resume] just lifted the cancel that would have ended this reading.
        if (task.aborted || task.preempted) throw CancellationException("reading stopped")
        return readOnePass(task, model)
    }

    /** A finished transcript is never read below the battery floor; a live talk is not cut mid-recording. */
    private fun pauseIfBatteryLow(task: ReadTask) {
        if (task.final.isCompleted && PowerPolicy.shouldPause(PowerPolicy.read(ctx))) throw PowerPause()
    }

    /** Between two parts (on the lane thread): pause, or reload the model if the thread cap changed. */
    private fun betweenStages(task: ReadTask): studio.primeminutes.core.reader.ReaderLlm? {
        pauseIfBatteryLow(task)
        val current = readModel ?: return null
        val threads = llmThreads()
        if (current.threads == threads) return null
        if (task.stopped) throw CancellationException("reading stopped")   // no load for a reading that is over
        val models = ModelManager(ctx)
        val spec = models.readerSpec(TranscriptionConfig.Holder.config.llmModelId)
        if (spec.id != current.specId) return null   // a changed model setting waits for the next meeting
        Log.i("primeminutes-reader", "reader threads ${current.threads} -> $threads")
        readModel = null
        current.close()
        val next = loads.open(spec, models, threads)
        readModel = next
        next.resume()
        if (task.aborted || task.preempted) throw CancellationException("reading stopped")
        return next.llm
    }

    /**
     * A one-pass (v6) model's reading: the transcript is prefilled append-only as it becomes final
     * (live), parts are summarized at their budget and at the end, then merged and titled
     * ([studio.primeminutes.core.reader.OnePassLane]). Minutes only, no checkpoint (an interrupted reading
     * starts again).
     */
    private suspend fun readOnePass(task: ReadTask, model: ReaderModel): SummaryResult {
        val entryPath = when {
            task.text != null -> studio.primeminutes.core.reader.JobProgressAllocator.EntryPath.RESUMMARIZE
            task.fromRecording -> studio.primeminutes.core.reader.JobProgressAllocator.EntryPath.POST_STOP_LIVE
            !liveReaderCapable() -> studio.primeminutes.core.reader.JobProgressAllocator.EntryPath.IMPORT_LOW_RAM
            else -> studio.primeminutes.core.reader.JobProgressAllocator.EntryPath.IMPORT_NORMAL
        }
        val totalChars = task.text?.length
            ?: if (task.final.isCompleted) task.final.getCompleted().sumOf { it.text.length } else 0
        val allocator = studio.primeminutes.core.reader.JobProgressAllocator(
            entryPath = entryPath,
            engineFlavor = SummaryEngineFlavor.PRIME6,
            totalTokens = totalChars / 2,
            partBudget = model.ctx.coerceAtLeast(1024),
            targetReplyChars = model.card.onePass?.minReplyChars(totalChars) ?: 750,
        )
        /** To the screen, unless the reading was stopped: the model may take seconds to let go. */
        fun say(e: TranscriptEvent) {
            // The bar only ever goes up: while a file is still transcribed it is the transcription's to move.
            if (e is TranscriptEvent.Progress && !task.final.isCompleted) return
            if (!task.stopped) TranscriptionService.events.tryEmit(task.gen to e)
        }
        /** [say], for what the whole service hears. */
        suspend fun tell(e: TranscriptEvent) { if (!task.stopped) host.emitEvent(e) }
        say(TranscriptEvent.Progress(allocator.onModelWarm(1f)))
        val isEink = studio.primeminutes.core.config.ThemeStore.load(ctx) == studio.primeminutes.core.config.ThemeMode.EINK
        // Script of the generated text: the user's setting, or Simplified for a zh-CN transcript (issue #11).
        val scriptPolicy = studio.primeminutes.core.reader.SummaryScriptPolicy(
            configured = task.converter?.let { c -> { s: String -> c.convert(s) } },
            simplified = {
                studio.primeminutes.core.text.OpenCcConverter
                    .get(ctx, studio.primeminutes.core.text.ChineseScript.SIMPLIFIED).let { c -> { s: String -> c.convert(s) } }
            },
        )
        val convFn: (String) -> String = scriptPolicy::convert
        val lane = studio.primeminutes.core.reader.OnePassLane(
            model.llm,
            model.card,
            model.ctx,
            { ev -> say(TranscriptEvent.Agent(ev)) },
            // {len} as iOS: live = unknown (live_assumed_s); a finished recording / file = its duration.
            expectedSeconds = if (!task.final.isCompleted) null else task.entry?.durationSec?.takeIf { it > 0 }
                ?: task.final.getCompleted().lastOrNull()?.endSec?.toInt()
                ?: task.text?.lines()?.mapNotNull(ReaderProtocol::parseLine)?.lastOrNull()?.startS,
            convertSimplified = convFn,
            partConverter = scriptPolicy::converter,
            isEink = isEink,
            totalPartsEst = allocator.estimatedParts,
            onStage = { betweenStages(task) },
            highlights = {
                task.entry?.let { Bookmarks.of(it.dir) } ?: task.marks
                    ?: if (task.fromRecording) LiveBookmarks.marks.value else emptyList()
            },
            onPhase = { p, part, total ->
                val clampedTotal = maxOf(total, part)
                say(TranscriptEvent.PhaseChanged(p, part, clampedTotal))
                when (p) {
                    SummaryPhase.GENERATING_TITLE -> say(TranscriptEvent.Progress(allocator.onTitleProgress(0.5f)))
                    SummaryPhase.FINALIZING -> say(TranscriptEvent.Progress(allocator.onFinalizing()))
                    else -> Unit
                }
            },
            onPartialBlock = { part, settled, tail, decodedChars ->
                val clampedTotal = maxOf(allocator.estimatedParts, part)
                say(TranscriptEvent.PartialBlock(part, settled, tail))
                say(TranscriptEvent.Progress(allocator.onDecodeProgress(part, decodedChars, clampedTotal)))
            },
            onPartCompleted = { part, total, clean ->
                val clampedTotal = maxOf(total, part)
                say(TranscriptEvent.PartCompleted(part, clampedTotal, clean))
                say(TranscriptEvent.Progress(allocator.onPartCompleted(part, clampedTotal)))
            },
            onPrefillTokens = { partIdx, toks ->
                val clampedTotal = maxOf(allocator.estimatedParts, partIdx)
                say(
                    TranscriptEvent.PhaseChanged(
                        SummaryPhase.PREFILLING,
                        partIndex = partIdx,
                        totalPartsEst = clampedTotal,
                        prefillTokens = toks,
                    )
                )
            },
        )
        // The v6 prompt and training data are Traditional Chinese: a Simplified (zh-CN) transcript is converted
        // before the model (OpenCC s2t); the minutes go back to the user's script after merge6 + the meta guard
        // (task.converter, below).
        val s2t = studio.primeminutes.core.text.OpenCcConverter.get(ctx, studio.primeminutes.core.text.ChineseScript.TRADITIONAL)
        fun trad(u: List<TranscriptEvent.Utterance>) = u.map { it.copy(text = s2t.convert(it.text)) }
        try {
            lane.start()
            val fin: List<TranscriptEvent.Utterance>
            if (task.text != null) {
                scriptPolicy.observe(task.text.lines())
                lane.feedText(s2t.convert(task.text))
                fin = emptyList()
            } else {
                if (task.fromRecording) {
                    say(TranscriptEvent.PhaseChanged(SummaryPhase.LISTENING_LIVE))
                }
                while (!task.final.isCompleted) {
                    if (task.aborted || task.preempted) throw CancellationException("reading stopped")
                    task.latest?.let {
                        scriptPolicy.observeLive(it)
                        lane.feed(it.copy(utterances = trad(it.utterances)))
                    }
                    delay(LIVE_FEED_MS)
                }
                task.latest?.let { scriptPolicy.observeLive(it); lane.feed(it.copy(utterances = trad(it.utterances))) }
                val rawFinal = task.final.await()
                scriptPolicy.observe(rawFinal.map { it.text })
                fin = trad(rawFinal)
                if (task.aborted || task.preempted) throw CancellationException("reading stopped")
                if (!studio.primeminutes.core.library.SpeechCheck.hasSpeech(fin.map { it.text })) return SummaryResult(null, null)
            }
            if (!task.stopped) host.updateNotification(ctx.getString(R.string.svc_summarizing))
            tell(TranscriptEvent.Status(ctx.getString(R.string.svc_summarizing)))
            say(TranscriptEvent.PhaseChanged(SummaryPhase.PREFILLING))
            say(TranscriptEvent.Progress(allocator.onPrefillProgress(1, 1)))
            val t0 = android.os.SystemClock.elapsedRealtime()
            val res = lane.finish(fin, task.withTitle)
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - t0
            Log.i("primeminutes-reader", "one-pass: ${res.parts} part(s), $elapsedMs ms after the end")
            if (task.aborted || task.preempted) throw CancellationException("reading stopped")
            // ZhTidy + cross-section dedup after post-processing (Gate A unaffected), OpenCC, then TW lexicon + 「」 quotes (item 243/245).
            val isTradOutput = scriptPolicy.language != studio.primeminutes.core.reader.TranscriptLanguage.ZH_CN &&
                task.converter !== OpenCcConverter.get(ctx, studio.primeminutes.core.text.ChineseScript.SIMPLIFIED)
            fun polishTw(s: String): String =
                if (isTradOutput) studio.primeminutes.core.text.MinutesTidy.quotes(
                    studio.primeminutes.core.text.MinutesTidy.twLexicon(s)
                ) else s
            val minutes = res.minutes?.let {
                polishTw(convFn(studio.primeminutes.core.text.MinutesTidy.dedup(ZhTidy.prose(it))))
            } ?: ctx.getString(R.string.summary_no_notes)
            val title = res.title?.let {
                polishTw(convFn(ZhTidy.title(it, res.minutes.orEmpty())))
            }
            title?.let {
                tell(TranscriptEvent.TitleReady(it))
                tell(TranscriptEvent.Title(it))
            }
            tell(
                TranscriptEvent.SummaryComplete(
                    summary = minutes,
                    elapsedMs = elapsedMs,
                    partsCount = res.parts,
                    modelLabel = model.specId,
                )
            )
            say(TranscriptEvent.PhaseChanged(SummaryPhase.DONE, partIndex = res.parts, totalPartsEst = res.parts))
            say(TranscriptEvent.Progress(allocator.onDone()))
            if (!task.stopped) TranscriptionService.events.emit(task.gen to TranscriptEvent.Agent(AgentEvent.State(AgentState.DONE)))
            return SummaryResult(title, minutes)
        } finally {
            lane.close()
        }
    }

    /** A task read to the end: save it into its library entry (when it has one). */
    private suspend fun readDone(task: ReadTask, r: SummaryResult) {
        val entry = task.entry ?: run { Log.i("primeminutes-reader", "read done: no library entry (gen ${task.gen})"); return }
        val fin = task.final.getCompleted()
        // A talk with no live speech stays as recorded; the queue's own pass decides about it —
        // unless that pass already ran: its read was merged into this task (one task per entry),
        // so if its own transcript of the audio is empty too, this is the queue's answer. Without
        // this the item stayed queued until the next app start.
        if (fin.isEmpty() && task.gen != TranscriptionService.QUEUE_GEN) {
            val queueSaw = SessionLibrary.loadPendingTranscript(entry, host.transcriptFingerprint(TranscriptionConfig.Holder.config))
            if (queueSaw == null || queueSaw.isNotEmpty()) { Log.i("primeminutes-reader", "read done: ${entry.id} has no transcript"); return }
            Log.i("primeminutes-reader", "read done: ${entry.id} has no speech (confirmed by the queue)")
        }
        if (SessionLibrary.byId(ctx, entry.id) == null) { ProcessingQueue.remove(ctx, entry.id); return }   // deleted meanwhile
        val cfg = TranscriptionConfig.Holder.config
        val updated = SessionLibrary.attachResults(
            ctx, entry, fin, emptyMap(), r.summary, null, r.title, null,
            // No summarizer on this phone: no model named in the meeting's provenance.
            cfg.asrModelId, cfg.asrBackend, if (summarizerSupported()) readModel?.specId ?: readerModelId() else null,
        )
        if (updated == null) {
            Log.w("primeminutes-reader", "read done: could not save ${entry.id} (gen ${task.gen})")
            // Could not be written (unreadable/truncated audio, disk full): say so, don't spin on it.
            if (task.gen == TranscriptionService.QUEUE_GEN) {
                host.notifyItemFailed(entry.title ?: SessionLibrary.defaultTitle(ctx, entry.createdAt))
                ProcessingQueue.remove(ctx, entry.id)
            }
            return
        }
        SessionLibrary.clearPendingTranscript(entry)
        ProcessingQueue.remove(ctx, entry.id)
        Log.i("primeminutes-reader", "read done: saved ${entry.id} (gen ${task.gen})")
        studio.primeminutes.core.embed.LibraryIndexer.request(ctx, entry.id)   // semantic index, after the worker is free
        val saved = TranscriptEvent.LibrarySaved(Uri.fromFile(updated.sessionFile).toString(), updated.title)
        TranscriptionService.events.emit(task.gen to saved)
        if (task.gen != TranscriptionService.UNTAGGED) TranscriptionService.events.emit(TranscriptionService.UNTAGGED to saved)   // the library list, whatever is open
        if (task.gen == TranscriptionService.QUEUE_GEN) host.notifySessionReady(updated.title ?: SessionLibrary.defaultTitle(ctx, updated.createdAt))
    }

    /** PM-25: not a failure. A meeting with a library entry keeps its transcript and waits in the queue. */
    private fun pausedForPower(task: ReadTask) {
        Log.i("primeminutes-reader", "reading paused: battery low (gen ${task.gen})")
        TranscriptionService.events.tryEmit(task.gen to TranscriptEvent.Status(ctx.getString(R.string.svc_paused_battery)))
        PowerNotice.post(ctx)
        val entry = task.entry ?: return
        val fin = task.final.getCompleted()
        if (fin.isNotEmpty()) SessionLibrary.savePendingTranscript(entry, fin, host.transcriptFingerprint(TranscriptionConfig.Holder.config))
        ProcessingQueue.enqueue(ctx, listOf(entry.id))
    }

    internal fun readFailed(task: ReadTask, e: Throwable) {
        if (task.aborted) return
        if (e is PowerPause) { pausedForPower(task); return }
        Log.w("primeminutes-reader", "reading failed", e)
        // A model that could not be had says nothing about the engine: no thread cap, and the meeting stays queued.
        val unavailable = e.isModelUnavailable
        if (!unavailable) studio.primeminutes.core.hw.HwInfo.reportReadFailure(ctx)
        // The cause rides on the status line (screenshots are what users send with a bug report).
        val why = if (unavailable) failureText(e, ctx.resources)
            else (e.message ?: e.javaClass.simpleName).lineSequence().first().take(120)
        TranscriptionService.events.tryEmit(task.gen to TranscriptEvent.Status("${ctx.getString(R.string.svc_summary_failed)} [$why]"))
        val entry = task.entry ?: return
        if (task.gen == TranscriptionService.QUEUE_GEN && !unavailable) {
            host.notifyItemFailed(entry.title ?: SessionLibrary.defaultTitle(ctx, entry.createdAt))
            ProcessingQueue.remove(ctx, entry.id)
        }
        // A recording keeps its queued safety-net item: the next drain retries it.
    }

    /**
     * Live mode: ASR + diarization and the reader run at the same time, so the minutes are ready
     * about a minute after the meeting ends (integration note §2). It holds both models resident,
     * so it needs the RAM (the model's own live gate): below it the summary is written after transcription.
     */
    /** Whether this phone runs a summarizer at all ([LlmRegistry.summarizerSupported]). */
    fun summarizerSupported(): Boolean = LlmRegistry.summarizerSupported(studio.primeminutes.core.config.ConfigStore.totalMem(ctx))

    fun liveReaderCapable(): Boolean {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        // A one-pass model holds a 32k cache beside the speech engine: its own live gate (LlmSpec.liveMinRam).
        val spec = runCatching { ModelManager(ctx).readerSpec(TranscriptionConfig.Holder.config.llmModelId) }.getOrNull()
        val gate = maxOf(LIVE_READER_MIN_RAM, spec?.liveMinRam ?: 0L)
        return mi.totalMem >= gate && studio.primeminutes.core.hw.HwInfo.liveCapable()
    }

    /** The current run's live reading task: queued now, fed as the transcript grows. */
    suspend fun startLiveReader(marks: List<Double>? = null): ReadTask =
        submitRead(ReadTask(currentGen(), host.outputConverter(TranscriptionConfig.Holder.config), withTitle = true, marks = marks))
            .also { liveReader = it }

    /** The live reading task of the current run, if any. */
    @Volatile var liveReader: ReadTask? = null

    fun feedLive(live: ReadTask?, snap: TranscriptEvent.UtteranceSnapshot) { live?.latest = snap }

    /** A run ended without handing its talk over: drop its reading. */
    fun closeLive(live: ReadTask?) {
        if (live == null) return
        if (liveReader === live) liveReader = null
        if (!live.final.isCompleted) abortRead(live)
    }

    /** Wait for [task]'s result. A caller that is cancelled aborts a task it owns (no library entry);
     *  a task with an entry is finished by the worker whatever happens to the caller. */
    suspend fun awaitRead(task: ReadTask): SummaryResult = try {
        task.result.await()
    } catch (ce: CancellationException) {
        if (task.entry == null && !task.result.isCompleted) abortRead(task)
        throw ce
    }

    /** Download the reader model if needed (progress → notification/UI, tagged with the run gen). */
    private suspend fun ensureLlm(task: ReadTask, spec: LlmSpec, models: ModelManager) {
        if (!models.llmReady(spec)) {
            fetchModel(task, spec, models.llmDownloadBytes(spec)) { report ->
                loads.download(spec, models, report)
                studio.primeminutes.core.models.ModelPrefetch.dismissError()   // an earlier failure is behind us
            }
        }
        val dir = models.llmDir(spec)
        prepareWeights(task, spec, File(dir, ModelManager.WEIGHT_CACHE)) { cache -> loads.buildWeights(spec, dir, cache, llmThreads()) }
    }

    /** Run [fetch] and say how it advances, until [task] is stopped: the screen then keeps the word of its Stop. */
    internal suspend fun fetchModel(task: ReadTask, spec: LlmSpec, bytes: Long, fetch: suspend (report: (Float) -> Unit) -> Unit) {
        val gen = currentGen()
        if (!task.stopped) host.emitDownloadStatus(ctx.getString(R.string.svc_downloading_named, spec.displayName))
        host.dlBegin("llm", bytes)
        // Once: at its end, or at the first news after a Stop. The file still comes in, but nobody waits for it, and
        // its last percentage must not stay up meanwhile.
        var counted = true
        fun over() { if (counted) { counted = false; host.dlEnd("llm"); downloadOver(task, gen) } }
        try {
            fetch { frac -> if (task.stopped) over() else host.reportDownload(gen, "llm", R.string.svc_summarization_model_pct, frac) }
        } finally {
            over()
            // The download took the bar to its end: give it back to the work under way.
            if (!task.stopped) TranscriptionService.events.tryEmit(gen to TranscriptEvent.Progress(0f, reset = true))
        }
    }

    private fun downloadOver(task: ReadTask, gen: Int) = if (task.stopped) host.releaseDownloadLine() else host.downloadsDone(gen)

    /**
     * Build the XNNPACK weight cache once, right after the download and on its own (integration
     * note §13.2): the first load of a mobile graph repacks every weight — seconds for E2B, longer
     * for E4B, with a memory peak — so it is not left to the load that starts the reading. A
     * failed build leaves no partial cache behind.
     */
    internal suspend fun prepareWeights(task: ReadTask, spec: LlmSpec, cache: File, build: (File) -> Unit) {
        if (cache.exists() || task.stopped) return
        host.emitDownloadStatus(ctx.getString(R.string.svc_preparing_named, spec.displayName))
        try {
            withContext(Dispatchers.Default) { build(cache) }
        } catch (e: Throwable) {
            cache.delete(); throw e
        } finally { downloadOver(task, currentGen()) }
    }

    /** Re-summarize an existing transcript (no re-decode / re-ASR). Keeps the existing title unless
     *  asked — a re-run shouldn't churn a title the user likes. */
    suspend fun runSummarizeOnly(transcript: String, withTitle: Boolean = false, marks: List<Double> = emptyList()): SummaryResult {
        val cfg = TranscriptionConfig.Holder.config
        if (transcript.isBlank()) return SummaryResult(null, null)
        val task = ReadTask(currentGen(), host.outputConverter(cfg), withTitle, text = transcript, marks = marks)
        task.final.complete(emptyList())
        return awaitRead(submitRead(task))
    }
}
