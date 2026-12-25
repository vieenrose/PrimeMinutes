package studio.primeminutes.service

import studio.primeminutes.core.library.LiveBookmarks
import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import studio.primeminutes.R
import studio.primeminutes.core.alerts.KeywordWatch
import studio.primeminutes.core.asr.AsrEngine
import studio.primeminutes.core.asr.SnapshotConverter
import studio.primeminutes.core.audio.AudioRecorder
import studio.primeminutes.core.audio.CaptureGuard
import studio.primeminutes.core.audio.RecordingRecovery
import studio.primeminutes.core.audio.WavIo
import studio.primeminutes.core.audio.WavNormalizer
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.models.ModelManager
import java.io.File

/**
 * The live recording pipeline, split out of [TranscriptionService]: mic → streaming ASR + speaker
 * tags while the meeting runs, the capture auto-saved into the library however the run ends, then
 * the talk handed to the AI notes worker. One instance per service; it also owns the graceful-stop
 * flags the service's intents set ("Stop & save", "Next talk").
 */
internal class RecordingPipeline(
    private val host: PipelineHost,
    /** The mic (or, in test builds, the file that stands in for it). */
    private val newRecorder: () -> AudioRecorder = { AudioRecorder(feed = devMicFeed(host.context)) },
) {
    private val ctx: Context get() = host.context

    private fun freeBytes(): Long = runCatching { ctx.filesDir.usableSpace.takeIf { it > 0 } }.getOrNull() ?: -1L

    // Held so a stop request can end the capture promptly (the recorder polls it per block).
    @Volatile var stopRequested = false
        private set
    // "Next talk": the graceful stop above, with the next capture to follow at once. The talk is saved,
    // read and summarized like any other; only the speaker count is left out of its Complete event.
    @Volatile var deferRequested = false
        private set
    // The screen's ⏹ Stop & save / ⏭ Next talk: queue the capture once it is saved — done here, not
    // by that screen, which may be gone by then (the notification's Stop & save does not ask).
    @Volatile var queueOnSave = false
        private set

    /** ACTION_STOP_RECORDING (defer = false) / ACTION_STOP_RECORDING_DEFER (defer = true). */
    fun requestStop(defer: Boolean, queueOnSave: Boolean = false) {
        if (defer) deferRequested = true
        if (queueOnSave) this.queueOnSave = true
        stopRequested = true
    }

    /** A new start of any kind clears the flags (they belong to the run that is starting). */
    fun resetStopFlags() {
        stopRequested = false
        deferRequested = false
        queueOnSave = false
    }

    /**
     * Live recording: mic → streaming VAD/ASR (utterances stream in as you speak). On stop the
     * capture is written to a WAV (for the synced player) and the shared finish runs
     * diarization + summarization over the full waveform.
     */
    suspend fun run() {
        // Below the stop floor the capture would end at its first block: say why, and do not start.
        if (CaptureGuard.lowDisk(freeBytes())) {
            val msg = ctx.getString(R.string.capture_no_storage)
            host.notifyCaptureStorage(msg)
            host.emitEvent(TranscriptEvent.Failed(msg))
            return
        }
        val run = kotlin.coroutines.coroutineContext[PipelineRun]
        val cfg = TranscriptionConfig.Holder.config
        val models = ModelManager(ctx)
        // NOT here: ensureEngineModels(). On a first run it downloads ~275 MB, and the mic used to
        // open only after that — minutes of the meeting were lost while the timer ran. The mic
        // starts below first; the download happens while it records (the WAV keeps everything).
        val txtConverter = host.transcriptConverter()
        val snapConv = SnapshotConverter(txtConverter?.let { c -> c::convert })
        val recorder = newRecorder()
        // The capture's start (the mail's meeting time); the file is named after it too.
        val startedAt = System.currentTimeMillis()
        val wav = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "recording_$startedAt.wav")
        LiveBookmarks.begin(wav) { recorder.seconds }
        val utterances = ArrayList<TranscriptEvent.Utterance>()
        var diarized: Pair<List<TranscriptEvent.Utterance>, Int>? = null
        var libEntry: SessionLibrary.Entry? = null
        // Set by the capture coroutine on a mic failure so the post-collect path doesn't ALSO emit
        // 'No audio recorded' (one cause, one terminal event). AtomicBoolean for cross-coroutine visibility.
        val captureFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        // Set when the live recognizer missed audio (its channel overflowed, e.g. while a model was
        // still downloading): its transcript is then incomplete and must not stand in for the queue's.
        val liveDropped = java.util.concurrent.atomic.AtomicBoolean(false)
        // Set when the mic stops feeding the recognizer (any cause): what follows is its drain and final pass.
        val captureEnded = java.util.concurrent.atomic.AtomicBoolean(false)
        // Snapshot of deferRequested taken the moment capture ends: the UI's next-talk flow fires
        // a new ACTION_RECORD (which resets the service-global flag) while THIS run is still
        // finishing — the run must keep the defer decision it stopped under.
        var deferred = false
        var queueIt = false
        var unstopQueue = false   // the same, for queueOnSave
        // Resume checkpoint inputs (see ImportPipeline): frozen prefix length, and whether live ASR ended cleanly.
        var frozenCount = 0
        var asrEnded = false
        var engineReady = true

        // Track this capture so a process kill mid-meeting is recoverable on next launch. The finally
        // below clears it on a clean stop AND on user cancellation (both run finally) — only a hard
        // process kill leaves the marker, which is exactly what signals "recover this recording".
        RecordingRecovery.markStarted(ctx, wav)
        RunRegistry.micLive(true)
        // A call takes the mic: the notification says so (the in-app meter is all that showed it).
        val releaseFocus = CaptureGuard.takeFocus(ctx) { lost ->
            host.updateNotification(run, ctx.getString(when {
                lost -> R.string.svc_paused_mic_in_use
                !engineReady -> R.string.capture_offline_banner
                else -> R.string.status_recording
            }))
        }

        // Set the live-capture status here (the engine no longer emits it), localized; this also
        // restores it after a model-download status was shown above.
        host.emitEvent(TranscriptEvent.Status(ctx.getString(R.string.status_recording)))
        host.updateNotification(run, ctx.getString(R.string.status_recording))

        // Start mic capture IMMEDIATELY, in its own job. The ASR engine below takes ~10 s to
        // construct on slow devices, and the recorder used to start only when the engine first
        // collected its flow — the opening seconds of every talk (and the level meter) were
        // silently lost. Blocks buffer in the channel (~33 s of slack, same anti-overrun sizing
        // as before: the channel keeps draining the mic regardless of decode latency, bounded so
        // a permanently-behind decoder can't OOM) while the engine loads and between decodes.
        // Mic level indicator: peak per mic block, quantized to 5 buckets and emitted only on
        // bucket change — visible proof the mic hears something, cheap enough for e-ink.
        val runGen = kotlin.coroutines.coroutineContext[RunGen]?.gen ?: TranscriptionService.UNTAGGED
        val mic = kotlinx.coroutines.channels.Channel<FloatArray>(MIC_BUFFER_BLOCKS)
        val capture = host.scope.launch(Dispatchers.IO) {
            var lastLevelBucket = -1
            // Polled per block (~128 ms); the free space is looked up every LOW_DISK_EVERY blocks.
            var blocks = 0
            var diskFull = false
            val shouldStop = {
                if (!diskFull && blocks++ % LOW_DISK_EVERY == 0) diskFull = CaptureGuard.lowDisk(freeBytes())
                stopRequested || diskFull
            }
            try {
                recorder.record(wav, shouldStop).collect { chunk ->
                    var pk = 0f
                    for (v in chunk) { val a = if (v < 0f) -v else v; if (a > pk) pk = a }
                    val bucket = micLevelBucket(pk)
                    if (bucket != lastLevelBucket) {
                        lastLevelBucket = bucket
                        TranscriptionService.events.tryEmit(runGen to TranscriptEvent.MicLevel(bucket / 5f))
                    }
                    // trySend, NOT send: the WAV write already happened inside recorder.record()
                    // BEFORE this chunk was emitted, so the saved file is always complete. If the
                    // ASR decode falls &gt;33 s behind (channel full), a suspending send() would stall
                    // the recorder's read loop and DROP mic samples at the hardware buffer — instead
                    // we drop the chunk for the LIVE-PREVIEW recognizer only (the full WAV is
                    // re-transcribable on request) and keep the mic draining + the graceful
                    // stop flag responsive.
                    if (!mic.trySend(chunk).isSuccess) liveDropped.set(true)
                }
                if (diskFull) {
                    val msg = ctx.getString(R.string.capture_stopped_storage)
                    studio.primeminutes.ui.AppSnackbar.show(msg)
                    // Its own notification: the recording's is replaced by "processing" at once.
                    host.notifyCaptureStorage(msg)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // Mic init/read failure (busy device, dead HAL). Surface it — a capture job dying
                // silently produced empty "recordings" the user only discovered much later.
                android.util.Log.w("primeminutes-capture", "capture failed", t)
                captureFailed.set(true)
                // A disk-full write (ENOSPC) mid-recording surfaces here as an IOException — don't
                // mislabel it "microphone failed"; tell the user it's storage so they can free space.
                val msg = if (t is java.io.IOException) R.string.rec_storage_failed else R.string.mic_capture_failed
                TranscriptionService.events.tryEmit(runGen to TranscriptEvent.Failed(ctx.getString(msg)))
            } finally {
                captureEnded.set(true)
                mic.close()   // end-of-stream for transcribeLive (clean stop AND cancellation)
            }
        }
        // Live mode: the reader writes notes while the meeting is still being recorded.
        // No speech model to be had (offline, none installed): there will be no transcript to read, and
        // starting the reader would only report a failed download over the "recording offline" notice.
        val reachable = host.speechModelReachable(models, cfg.asrLatencyMs)
        val live = if (reachable && host.readerReachable(models)) host.reader.startLiveReader() else null
        // Name and keyword alerts (#53), read off each snapshot's settled lines; the recording's start names it.
        val alerts = KeywordWatch(host.keywordAlerts, run = startedAt)
        try {
        // Models after the mic: a first-run download no longer delays the capture. Audio recorded
        // meanwhile is safe in the WAV (the live preview catches up within the channel's slack).
        // With no speech model on the phone and none to be had (offline, disk full), the meeting is
        // still recorded: it waits in the queue for the models.
        if (!reachable) engineReady = false
        else try {
            host.ensureEngineModels(models)
        } catch (e: ModelManager.DownloadFailed) { engineReady = false
        } catch (e: ModelManager.InsufficientStorage) { engineReady = false }
        if (!engineReady) {
            studio.primeminutes.core.models.ModelPrefetch.maybeStart(ctx)
            host.emitEvent(TranscriptEvent.Status(ctx.getString(R.string.capture_offline_banner)))
            host.updateNotification(run, ctx.getString(R.string.capture_offline_banner))
            for (chunk in mic) { /* the WAV has it; drained until the capture ends */ }
            deferred = deferRequested
            queueIt = true
            unstopQueue = queueOnSave
            withContext(Dispatchers.IO) { WavNormalizer.normalizeInPlace(wav) }
        } else {
        host.emitEvent(TranscriptEvent.Status(ctx.getString(R.string.status_recording)))
        host.createEngine(models).use { engine ->
            engine.transcribeLive(mic.consumeAsFlow())
                .flowOn(Dispatchers.Default)
                .collect { e ->
                    when (e) {
                        is TranscriptEvent.UtteranceSnapshot -> {
                            val snap = snapConv.apply(e)
                            utterances.clear(); utterances += snap.utterances
                            frozenCount = snap.stable
                            host.emitEvent(snap)
                            // Once the capture has ended, the engine's last snapshot re-attributes the
                            // whole talk (lines may be re-cut): it must not alert again.
                            alerts.onSnapshot(snap, captureOver = stopRequested || captureEnded.get())
                            host.reader.feedLive(live, snap)
                        }
                        else -> host.emitEvent(e)
                    }
                }
            deferred = deferRequested   // capture just ended — freeze this run's defer decision
            // No summary model to be had yet: the queue writes the summary once it is there.
            unstopQueue = queueOnSave
            queueIt = unstopQueue || live == null
            // Playback-volume normalization for the capture: a too-quiet recording is fixed in
            // the WAV itself (players can only attenuate, never amplify). Imported files don't
            // need this — their work WAV was already normalized at decode.
            withContext(Dispatchers.IO) { WavNormalizer.normalizeInPlace(wav) }
            // Speakers were tagged live, in the same pass — nothing left to run over the WAV.
            if (!deferred) engine.speakerCount?.let { diarized = utterances.toList() to it }
            asrEnded = true
        } } // ASR + mic released here, before the LLM loads.
        } finally {
            // Capture finished (clean stop or user cancel) — the WAV header was finalized in
            // WavWriter.close(); the recovery marker goes once the library has it (below), so next launch
            // doesn't re-offer it. A hard process kill skips this, leaving the marker for RecordingRecovery.pending() to find.
            // Tear down the capture job first (an engine-load failure or a cancellation would
            // otherwise leave the mic running) and WAIT for it: its own finally closes the WAV,
            // which must be finalized before the promote below moves the file. NonCancellable so
            // the join still runs when this very coroutine was cancelled.
            withContext(NonCancellable) { capture.cancelAndJoin() }
            alerts.close()
            RunRegistry.micLive(false)
            releaseFocus()
            LiveBookmarks.end(wav)   // before the promote below takes the marks with the audio
            // Auto-save the finalized capture into the app library immediately — this `finally`
            // runs on a clean stop AND on cancellation (ACTION_STOP), so a recording can no longer
            // be lost by a stray Stop. A hard process kill skips it, but then RecordingRecovery
            // promotes the repaired WAV on next launch. Plain file rename: cheap, non-suspending,
            // safe on a cancelled coroutine.
            if (wav.exists() && wav.length() > WavIo.HEADER + WavIo.SAMPLE_RATE * 2L) {
                libEntry = SessionLibrary.promoteRecording(
                    ctx, wav, (recorder.totalSamples / AsrEngine.SAMPLE_RATE).toInt(), captureStart = startedAt,
                )
                // Not in the library (no room): the marker stays, and the next launch offers the capture again.
                if (libEntry != null) RecordingRecovery.clear(ctx, wav)
                // Cancelled (ACTION_STOP) before the live ASR finished: the capture is saved, so also keep
                // the frozen transcript so far — Resume continues ASR from its end instead of from zero.
                // The normal path below hands the transcript over as the pending sidecar instead.
                val saved = libEntry
                if (!asrEnded && saved != null && frozenCount > 0) {
                    val keep = utterances.take(frozenCount)
                    if (keep.isNotEmpty()) SessionLibrary.saveProgress(saved, SessionLibrary.Progress(
                        host.transcriptFingerprint(cfg), keep, keep.last().endSec, false, ""))
                }
                // Superseded: the cancel may land before the hand-over below, so the talk is queued here.
                if (run?.superseded == true && saved != null) ProcessingQueue.enqueue(ctx, listOf(saved.id))
            } else RecordingRecovery.clear(ctx, wav)
        }

        // Drop the microphone foreground type for the CPU-bound finish. The WAV is already on disk.
        // Refused (the day's processing time is used up): nothing is read now, the queue finishes the meeting later.
        val mayProcess = host.startForegroundTyped(run, recording = false, text = ctx.getString(R.string.svc_processing))
        if (recorder.totalSamples == 0L) { if (!captureFailed.get()) host.emitEvent(TranscriptEvent.Failed(ctx.getString(R.string.svc_no_audio_recorded))); return }
        val savedWav = libEntry?.wavFile ?: wav
        // From here on the talk is finished: queue it, keep its transcript and hand it to the AI
        // notes worker BEFORE saying it is saved, and do all of it NonCancellable. RecordingSaved is
        // what makes the screen roll into the next talk (⏭), and that start cancels this run
        // (previousJob.cancel()). When the announcement came first, the cancel landed in the
        // sidecar write below, the hand-over never ran, and the run's teardown (closeLive) aborted
        // the reading of a finished meeting: it stayed RECORDED, unread, until some later drain or
        // an app restart (Note10+, 2026-10-19).
        val tagged = diarized?.first ?: utterances
        withContext(NonCancellable) {
            // The capture is safe: queue it as a safety net (the worker finishes it below; the service
            // resumes the queue afterwards and drops the item if it is DONE by then).
            if (queueIt || !mayProcess) libEntry?.let { e -> withContext(Dispatchers.IO) { ProcessingQueue.enqueue(ctx, listOf(e.id)) } }
            if (unstopQueue) RunRegistry.queueStopped = false   // the user wants this meeting processed

            // The live pass already transcribed and tagged this talk with the same engine the queue
            // would run; keep it as the item's pending transcript so the queue skips re-recognition
            // (the costliest step, ~ the talk's own length) and only reads + summarizes — also when the
            // live recognizer missed a little audio (see the hand-over below).
            val entry = libEntry
            if (entry != null && utterances.isNotEmpty() && !captureFailed.get()) {
                if (liveDropped.get()) Log.w("primeminutes-rec", "live recognizer missed audio; keeping its transcript")
                withContext(Dispatchers.IO) {
                    SessionLibrary.savePendingTranscript(entry, utterances.toList(), host.transcriptFingerprint(cfg))
                }
            }

            // Hand the talk over to the AI notes worker: the mic and the speech engine are free for
            // the next talk, and the worker finishes THIS meeting first — notes, summary, title,
            // library save (it emits on this run's gen, so an open session sees it). "Next talk" and
            // "Stop & save" differ only in the UI. When the live recognizer missed audio (it fell
            // behind, e.g. during a model download) the summary is still written now from what it
            // heard: a full re-transcription first made a 7-minute meeting wait ~20 min for its
            // summary. The WAV is complete, so "Re-transcribe" can redo it on request.
            if (live != null) {
                // Nothing was recognized without the models: the queue reads it later.
                if (captureFailed.get() || !engineReady || !mayProcess) host.reader.closeLive(live)
                else {
                    libEntry?.let(live::attachEntry) ?: run { live.entry = libEntry }
                    live.complete(tagged.toList())
                    if (host.reader.liveReader === live) host.reader.liveReader = null
                }
            }
            host.emitEvent(TranscriptEvent.RecordingSaved(Uri.fromFile(savedWav).toString()))
            host.emitEvent(TranscriptEvent.Complete(tagged, if (deferred) null else diarized?.second, transcribed = engineReady,
                awaitingModels = libEntry != null && !captureFailed.get()))
        }
    }

    companion object {
        // Mic-capture backpressure slack: how many recorder blocks (~128 ms each) may queue ahead of
        // the ASR decode before the mic loop is throttled. ~33 s absorbs slow segment decodes so live
        // capture never overruns the AudioRecord hardware buffer. See run().
        private const val MIC_BUFFER_BLOCKS = 256
        private const val LOW_DISK_EVERY = 20

        /** Test builds (-PisolatedTestId) only: files/mic_feed.wav stands in for the mic, once. */
        fun devMicFeed(ctx: Context): File? = File(ctx.filesDir, "mic_feed.wav")
            .takeIf { studio.primeminutes.BuildConfig.APPLICATION_ID.endsWith(".androidtest") && it.exists() }
            ?.let { f -> File(ctx.cacheDir, "mic_feed.wav").also { f.renameTo(it) } }
    }
}
