package studio.primeminutes.service

import studio.primeminutes.core.power.PowerPause
import studio.primeminutes.core.power.PowerPolicy
import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import studio.primeminutes.R
import studio.primeminutes.core.audio.UndecodableMediaException
import studio.primeminutes.core.config.ConfigStore
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelPrefetch
import studio.primeminutes.core.models.isModelUnavailable
import java.io.File

/**
 * The processing-queue drain, split out of [TranscriptionService] behind the same [PipelineHost]:
 * pass 1 runs [ImportPipeline] over each queued library entry (ASR + speaker tags only, transcript
 * kept in a sidecar), pass 2 hands every transcribed entry to the AI notes worker, which saves and
 * dequeues it. One instance per service; it runs inside the service's QUEUE_GEN-tagged job.
 */
internal class QueueRunner(
    private val host: PipelineHost,
    private val importPipeline: ImportPipeline,
) {
    private val ctx: Context get() = host.context

    /** PM-25: below the battery floor nothing new starts; the items stay queued. */
    private fun pausedForBattery(): Boolean =
        PowerPolicy.shouldPause(PowerPolicy.read(ctx)).also { if (it) PowerNotice.post(ctx) }

    /** Nothing left to do for [entry]: already done, or neither its audio nor its import source is there. */
    private fun isStale(entry: SessionLibrary.Entry) = entry.status == SessionLibrary.Status.DONE || entry.corrupt ||
        !entry.wavFile.exists() && SessionLibrary.importSource(entry) == null

    /**
     * Drain the [ProcessingQueue]: run the full pipeline over each queued library entry, embed the
     * results ([SessionLibrary.attachResults]), and remove it. Serial by design (the models are the
     * bottleneck). An item is removed only after it finished (or failed terminally), so a kill
     * mid-item resumes it on the next drain; a cancellation (new run superseding this one) leaves
     * the remainder queued for later.
     */
    suspend fun run() {
        // The Holder contract is "the UI sets the config when it starts a run" — but a queue drain
        // can start with no UI run ever having happened in this process (fresh process, auto-start
        // after ⏹). Load the persisted settings so target language / script conversion / model
        // choices apply to queue items exactly like foreground runs. (Regression: queue transcripts
        // ignored the user's zh-Hant target and came out simplified with default-locale summaries.)
        TranscriptionConfig.Holder.config = ConfigStore.load(ctx)
        QueueStarter.clearNotice(ctx)   // "open the app": it runs, resumed after another run included
        // NOTE: queueDraining is main-owned — set in onStartCommand / the resume hop, cleared in
        // the teardown hop — so the main-thread guard can never race a Default-thread write. (The
        // old set-it-here had a window: a second ACTION_PROCESS_QUEUE arriving before this line ran
        // passed the guard and superseded the first drain, redoing its in-flight item.)
        try {
        // Two-pass drain: pass 1 transcribes+diarizes EVERY queued item (ASR models only), pass 2
        // loads the LLM ONCE and summarizes them all — one LLM load per drain instead of one per
        // item (~10s each on Boox), still never co-residing the ASR models with the LLM. Between
        // the passes each item's transcript is durable in a library sidecar, so a process kill
        // resumes summarize-only. The outer loop catches items enqueued mid-drain.
        var lastLap: List<String>? = null
        while (true) {
            val ids = ProcessingQueue.ids(ctx)
            if (ids.isEmpty()) break
            // No item left the queue AND nothing new arrived since the last lap → every remaining
            // item is stuck (e.g. sidecar write failing on a full disk). Break instead of spinning.
            if (ids == lastLap) break
            lastLap = ids
            // Missing models that may not be fetched now (no consent, offline): the items wait.
            val models = studio.primeminutes.core.models.ModelManager(ctx)
            // Being fetched by the prefetch: wait for it here rather than fetch them a second time.
            if (!ModelPrefetch.awaitModels(ctx) { models.asrReady(ConfigStore.load(ctx).asrLatencyMs) }) break
            RunRegistry.takeQueueWanted()   // "the models are in": this drain has them
            // Read after the wait, which can last a whole download: the settings may have changed meanwhile.
            val cfgAll = ConfigStore.load(ctx)
            TranscriptionConfig.Holder.config = cfgAll
            // Anything transcription-affecting invalidates a leftover sidecar from an older drain.
            val fingerprint = host.transcriptFingerprint(cfgAll)
            if (!host.speechModelReachable(models, cfgAll.asrLatencyMs)) break

            // --- Pass 1: ASR + diarization per item; transcript → sidecar; item stays queued. ---
            for (id in ids) {
                val entry = SessionLibrary.byId(ctx, id)
                if (entry == null || isStale(entry)) {
                    ProcessingQueue.remove(ctx, id)   // stale/already-done → drop and move on
                    continue
                }
                if (SessionLibrary.loadPendingTranscript(entry, fingerprint) != null) continue   // resume: ASR already done
                if (pausedForBattery()) break
                RunRegistry.queueItem(id)
                host.updateNotification(kotlin.coroutines.coroutineContext[PipelineRun], ctx.getString(R.string.svc_processing_queue, entry.title ?: SessionLibrary.defaultTitle(ctx, entry.createdAt), ProcessingQueue.size(ctx)))
                // Track decode temp files this item creates so they're reclaimed per-item (a long
                // queue would otherwise stack one decoded WAV copy per entry in filesDir/audio).
                val audioDir = File(ctx.filesDir, "audio")
                val before = audioDir.listFiles()?.map { it.name }?.toSet() ?: emptySet()
                try {
                    // An import queued before its models arrived holds only its source: decode that.
                    val audio = entry.wavFile.takeIf { it.exists() } ?: SessionLibrary.importSource(entry)!!
                    val res = importPipeline.run(Uri.fromFile(audio).toString(), summarizeAfter = false)
                    if (res == null) {
                        ProcessingQueue.remove(ctx, id)   // terminal (no source / corrupt model) — parity with the old drain
                        continue
                    }
                    // The user may have DELETED this entry while it processed — don't resurrect it.
                    if (SessionLibrary.byId(ctx, id) != null) {
                        if (!SessionLibrary.savePendingTranscript(entry, res.first, fingerprint)) {
                            // Unserializable transcript (e.g. out-of-range ASR timestamps): a
                            // terminal failure, like the catch below — notify + dequeue instead
                            // of wedging silently in the queue on a sidecar that never lands.
                            Log.w("TranscriptionService", "queue item $id: could not persist transcript, failing it")
                            host.notifyItemFailed(entry.title ?: SessionLibrary.defaultTitle(ctx, entry.createdAt))
                            ProcessingQueue.remove(ctx, id)
                        }
                    } else ProcessingQueue.remove(ctx, id)
                } catch (ce: CancellationException) {
                    throw ce   // superseded/stopped: keep the item queued for the next drain
                } catch (t: Throwable) {
                    // A terminally failed item must not wedge the queue — drop it and continue; its
                    // capture stays safe (RECORDED) in the library for a manual retry. Surface it
                    // via a NOTIFICATION (the user may be elsewhere), not an UNTAGGED Status.
                    // The speech models could not be had (offline, disk full): every item waits for them.
                    if (t.isModelUnavailable) break
                    Log.w("TranscriptionService", "queue item $id failed terminally", t)
                    if (t is UndecodableMediaException) SessionLibrary.markCorrupt(ctx, File(entry.dir, SessionLibrary.IMPORT_SOURCE))
                    host.notifyItemFailed(entry.title ?: SessionLibrary.defaultTitle(ctx, entry.createdAt))
                    ProcessingQueue.remove(ctx, id)
                } finally {
                    RunRegistry.queueItem(null)
                    // Only its own: an import shared meanwhile has its copy (shared_*) there too, still to be read.
                    audioDir.listFiles()?.forEach { if (it.name.startsWith("decoded_") && it.name !in before) runCatching { it.delete() } }
                }
            }

            // --- Pass 2: the AI notes worker reads each item with a sidecar, in order, and saves +
            // dequeues it. Awaited one by one; a superseding run cancels only this wait — the worker
            // still finishes the item it is reading. Stop aborts that reading (ACTION_STOP →
            // abortQueueRead): the item stays queued with its sidecar, so Resume is reader-only. ---
            val toSummarize = ProcessingQueue.ids(ctx)
            if (toSummarize.isEmpty()) continue
            // Too little memory for a summary: there is no reader to wait for.
            val summarizes = LlmRegistry.summarizerSupported(ConfigStore.totalMem(ctx))
            val readerReady = { !summarizes || models.llmReady(models.readerSpec(ConfigStore.load(ctx).llmModelId)) }
            if (!readerReady()) {
                if (!ModelPrefetch.awaitModels(ctx, readerReady)) break
                RunRegistry.takeQueueWanted()
            }
            // Read again whether it waited or not: pass 1 can last hours.
            val cfgRead = ConfigStore.load(ctx)
            TranscriptionConfig.Holder.config = cfgRead
            // Another recognizer or script chosen meanwhile: these transcripts are redone, like at any new drain.
            if (host.transcriptFingerprint(cfgRead) != fingerprint) { lastLap = null; continue }
            if (!host.readerReachable(models)) break
            var modelUnavailable = false
            var powerPaused = false
            for (id in toSummarize) {
                val entry = SessionLibrary.byId(ctx, id)
                if (entry == null || isStale(entry)) {
                    ProcessingQueue.remove(ctx, id)
                    continue
                }
                val utterances = SessionLibrary.loadPendingTranscript(entry, fingerprint)
                    ?: continue   // no sidecar (its pass-1 was cut short): leave queued, next outer lap redoes ASR
                RunRegistry.queueItem(id)
                host.updateNotification(kotlin.coroutines.coroutineContext[PipelineRun], ctx.getString(R.string.svc_processing_queue, entry.title ?: SessionLibrary.defaultTitle(ctx, entry.createdAt), ProcessingQueue.size(ctx)))
                try {
                    val task = host.reader.ReadTask(TranscriptionService.QUEUE_GEN, host.outputConverter(cfgRead), withTitle = true, entry = entry)
                    task.complete(utterances)
                    runCatching { host.reader.awaitRead(host.reader.submitRead(task)) }
                        .onFailure {
                            if (it is CancellationException) throw it
                            modelUnavailable = it.isModelUnavailable
                            powerPaused = it is PowerPause
                        }
                } finally {
                    RunRegistry.queueItem(null)
                }
                // Like pass 1: the summary model could not be had, every item waits for it (queued, sidecar kept).
                if (modelUnavailable || powerPaused) break
            }
            if (modelUnavailable || powerPaused) break
        }
        } finally {
            // Drain over (queue empty, last item failed terminally, or superseded): nudge the UI's
            // QUEUE_GEN branch so it re-reads currentQueueItemId (null by now — the per-item finally
            // ran first) and clears the Studio row's "Processing" chip. The success path's
            // LibrarySaved already does this, but the failure and cancellation paths emit nothing
            // else, leaving the row stuck "Processing" with no worker running. tryEmit because this
            // must also fire from a CANCELLED coroutine (supersede); the flow has a 256 buffer.
            // (queueDraining itself is cleared on MAIN in the teardown hop.)
            TranscriptionService.events.tryEmit(TranscriptionService.QUEUE_GEN to TranscriptEvent.Progress(0f, reset = true))
        }
    }
}
