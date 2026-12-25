package studio.primeminutes.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.audio.AudioRecorder
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.models.DownloadFailure
import studio.primeminutes.core.models.DownloadFailureReason
import studio.primeminutes.core.models.ModelManager
import java.io.File

/** The recording pipeline against a file-fed recorder, a scripted engine and an inert reader. */
@RunWith(RobolectricTestRunner::class)
class RecordingPipelineTest {
    private lateinit var ctx: Context
    private lateinit var scope: CoroutineScope

    @Before fun setUp() {
        ctx = stringlessContext(ApplicationProvider.getApplicationContext())
        SessionLibrary.root(ctx).deleteRecursively()
        studio.primeminutes.core.library.ProcessingQueue.clear(ctx)
        RunRegistry.resetForTest()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
    @After fun tearDown() { scope.cancel(); SessionLibrary.root(ctx).deleteRecursively() }

    private fun pipeline(host: FakePipelineHost) =
        RecordingPipeline(host) { AudioRecorder(feed = testWav(File(ctx.cacheDir, "feed.wav"), 2.5)) }

    /** Run until [until] holds, then ask for a graceful stop; returns the host. */
    private fun record(
        defer: Boolean,
        queueOnSave: Boolean = false,
        host: FakePipelineHost = FakePipelineHost(ctx, scope),
        until: (FakePipelineHost) -> Boolean = { it.of<TranscriptEvent.UtteranceSnapshot>().size >= 3 },
    ) = runBlocking {
        val p = pipeline(host)
        val run = scope.async(RunGen(7)) { p.run() }
        withTimeout(20_000) {
            while (!until(host)) delay(20)
            assertTrue("the mic is live while recording", RunRegistry.recordingActive)
            p.requestStop(defer, queueOnSave)
            run.await()
        }
        host
    }

    @Test fun stopAndSaveSavesTheCaptureAndHandsTheTalkToTheReader() {
        val host = record(defer = false)
        val entry = SessionLibrary.list(ctx).single()
        assertEquals(SessionLibrary.Status.RECORDED, entry.status)
        assertTrue(entry.wavFile.exists())
        // Player repointed to the library copy, then the full tagged transcript.
        assertEquals(android.net.Uri.fromFile(entry.wavFile).toString(), host.of<TranscriptEvent.RecordingSaved>().single().uri)
        val complete = host.of<TranscriptEvent.Complete>().single()
        assertEquals(2, complete.speakerCount)
        assertTrue(complete.utterances.isNotEmpty())
        // The live transcript is kept as the queue's pending transcript (no re-recognition).
        assertEquals(complete.utterances, SessionLibrary.loadPendingTranscript(entry, FakePipelineHost.FP))
        // The reader got the talk, with its entry, and no longer counts as this run's live task.
        val task = host.reader.readTasks.single()
        assertTrue(task.final.isCompleted)
        assertEquals(entry.id, task.entry?.id)
        assertNull(host.reader.liveReader)
        // Mic released, foreground back to data sync for the finish, engine closed.
        assertFalse(RunRegistry.recordingActive)
        assertEquals(listOf(false), host.foreground)
        assertTrue((host.engine as ScriptedEngine).closed)
        assertNull(SessionLibrary.loadProgress(entry))
    }

    /**
     * Name and keyword alerts (#53) on a real run: a word alerts once its line has settled, the
     * provisional tail never does, nor the final re-cut once the capture is over (it settles "budget").
     */
    @Test fun aRecordingTheLibraryCannotTakeIsOfferedAgainAtTheNextLaunch() {
        SessionLibrary.beforeMeta = { throw java.io.IOException("No space left on device") }
        try { record(defer = false, until = { it.of<TranscriptEvent.UtteranceSnapshot>().size >= 5 }) } finally { SessionLibrary.beforeMeta = {} }
        assertTrue(SessionLibrary.list(ctx).isEmpty())
        val wav = studio.primeminutes.core.audio.RecordingRecovery.pending(ctx).singleOrNull()
        assertNotNull(wav)
        assertNotNull(studio.primeminutes.core.audio.RecordingRecovery.intoLibrary(ctx, wav!!))
    }

    @Test fun aRecordingAlertsOnItsSettledLinesOnly() {
        val host = FakePipelineHost(ctx, scope, engine = KeywordTalkEngine())
        host.keywordAlerts.words = listOf("luigi", "budget")
        // The 4th snapshot is emitted after the 3rd (where "Luigi" settles) was watched.
        record(defer = false, host = host) { it.of<TranscriptEvent.UtteranceSnapshot>().size >= 4 }
        val alerts = host.keywordAlerts
        val run = alerts.begun.single()
        val (hitRun, hit) = alerts.hits.single()
        assertEquals(run, hitRun)
        assertEquals(listOf("luigi"), hit.keywords)
        assertEquals(1, hit.index)
        assertEquals(1.0, hit.startSec, 0.0)
        assertEquals("the recording's end closes its alerts", listOf(run), alerts.ended)
        val final = host.of<TranscriptEvent.UtteranceSnapshot>().last()
        assertTrue("the final settled a budget line", final.stable == final.utterances.size && final.utterances.any { "budget" in it.text })
    }

    @Test fun withoutWordsARecordingRaisesNoAlert() {
        val host = FakePipelineHost(ctx, scope, engine = KeywordTalkEngine())
        record(defer = false, host = host) { it.of<TranscriptEvent.UtteranceSnapshot>().size >= 4 }
        assertTrue(host.keywordAlerts.hits.isEmpty())
        assertEquals(host.keywordAlerts.begun, host.keywordAlerts.ended)
    }

    /** The service ignores a run that is no longer its current one: the recording must say which it is. */
    @Test fun aRecordingSignsItsForegroundAndNotificationChanges() = runBlocking {
        val host = FakePipelineHost(ctx, scope)
        val me = PipelineRun()
        val p = pipeline(host)
        val run = scope.async(RunGen(7) + me) { p.run() }
        withTimeout(20_000) {
            while (host.of<TranscriptEvent.UtteranceSnapshot>().size < 3) delay(20)
            p.requestStop(defer = false)
            run.await()
        }
        assertEquals(listOf(false), host.foreground)
        assertTrue(host.speakers.size >= 2 && host.speakers.all { it === me })
    }

    @Test fun nextTalkDefersTheSpeakerCount() {
        val host = record(defer = true)
        val complete = host.of<TranscriptEvent.Complete>().single()
        assertNull("deferred: no diarization result", complete.speakerCount)
        assertEquals(1, SessionLibrary.list(ctx).size)
    }

    @Test fun theScreensStopQueuesTheCaptureBeforeSayingItIsSaved() {
        // The screen may be gone by the time the capture is saved: the service queues it itself.
        val host = record(defer = true, queueOnSave = true)
        val entry = SessionLibrary.list(ctx).single()
        assertEquals(listOf(entry.id), studio.primeminutes.core.library.ProcessingQueue.ids(ctx))
        assertEquals(1, host.of<TranscriptEvent.RecordingSaved>().size)
    }

    @Test fun aMeetingSavedForProcessingLiftsAnEarlierStopOfTheQueue() {
        RunRegistry.queueStopped = true
        record(defer = true)
        assertTrue("nothing was asked for", RunRegistry.queueStopped)
        record(defer = true, queueOnSave = true)
        assertFalse(RunRegistry.queueStopped)
    }

    /** The day's processing time is used up: nothing is read as a microphone service, nothing is lost. */
    @Test fun whenProcessingIsRefusedTheMeetingIsSavedWithItsTranscriptAndQueued() {
        val host = record(defer = false, host = FakePipelineHost(ctx, scope).apply { refuseProcessing = true })
        val entry = SessionLibrary.list(ctx).single()
        assertTrue(entry.wavFile.exists())
        assertEquals(listOf(entry.id), studio.primeminutes.core.library.ProcessingQueue.ids(ctx))
        assertNotNull(SessionLibrary.loadPendingTranscript(entry, FakePipelineHost.FP))
        assertTrue("not handed to the reader", host.reader.readTasks.none { it.entry != null })
        assertNull(host.reader.liveReader)
        assertEquals(1, host.of<TranscriptEvent.RecordingSaved>().size)
        assertEquals(1, host.of<TranscriptEvent.Complete>().size)
    }

    @Test fun withoutSpeechModelsTheRecordingIsQueuedUntranscribed() {
        val host = FakePipelineHost(ctx, scope)
        host.onEnsureModels = {
            throw ModelManager.DownloadFailed(DownloadFailure(DownloadFailureReason.NETWORK), "offline", java.io.IOException())
        }
        // No snapshots to wait for: record past the 2 s under which a capture is not kept.
        val t0 = System.nanoTime()
        record(defer = false, host = host) { System.nanoTime() - t0 > 2_600_000_000L }
        val complete = host.of<TranscriptEvent.Complete>().single()
        assertFalse(complete.transcribed)
        assertTrue(complete.utterances.isEmpty())
        val entry = SessionLibrary.list(ctx).single()
        assertEquals(SessionLibrary.Status.RECORDED, entry.status)
        assertFalse(entry.noSpeech)
        assertEquals(listOf(entry.id), studio.primeminutes.core.library.ProcessingQueue.ids(ctx))
    }

    @Test fun aCaptureTooShortToKeepDoesNotClaimToAwaitTheModels() {
        val host = FakePipelineHost(ctx, scope)
        host.onEnsureModels = {
            throw ModelManager.DownloadFailed(DownloadFailure(DownloadFailureReason.NETWORK), "offline", java.io.IOException())
        }
        val t0 = System.nanoTime()
        record(defer = false, host = host) { System.nanoTime() - t0 > 500_000_000L }
        assertTrue(SessionLibrary.list(ctx).isEmpty())
        val complete = host.of<TranscriptEvent.Complete>().single()
        assertFalse(complete.awaitingModels)
    }

    @Test fun theNotificationsStopAndSaveQueuesTheTalk() {
        val i = TranscriptionService.stopAndSaveIntent(ctx)
        assertEquals(TranscriptionService.ACTION_STOP_RECORDING, i.action)
        assertTrue(i.getBooleanExtra(TranscriptionService.EXTRA_QUEUE_ON_SAVE, false))
    }

    /** What the recording notification's button really sends, not just the intent builder. */
    @Test fun theRecordingNotificationCarriesStopAndSave() {
        val sent = org.robolectric.Shadows.shadowOf(TranscriptionService.notificationStopAction(ctx, recording = true)).savedIntent
        assertEquals(TranscriptionService.ACTION_STOP_RECORDING, sent.action)
        assertTrue(sent.getBooleanExtra(TranscriptionService.EXTRA_QUEUE_ON_SAVE, false))
    }

    @Test fun aStopWithoutQueueOnSaveQueuesNothing() {
        record(defer = false)
        assertTrue(studio.primeminutes.core.library.ProcessingQueue.ids(ctx).isEmpty())
    }

    /** The next start cancels a stopped recording in its final pass: the hand-over never comes, the queue has it. */
    private fun cancelledInTheFinalPass(superseded: Boolean): List<String> = runBlocking {
        val inFinal = kotlinx.coroutines.CompletableDeferred<Unit>()
        val engine = ScriptedEngine().apply { onFinal = { inFinal.complete(Unit); kotlinx.coroutines.awaitCancellation() } }
        val host = FakePipelineHost(ctx, scope, engine)
        val me = PipelineRun()
        val p = pipeline(host)
        val run = scope.async(RunGen(7) + me) { p.run() }
        withTimeout(20_000) {
            while (host.of<TranscriptEvent.UtteranceSnapshot>().size < 4) delay(20)
            p.requestStop(defer = false)
            inFinal.await()
            me.superseded = superseded
            run.cancelAndJoin()
        }
        studio.primeminutes.core.library.ProcessingQueue.ids(ctx)
    }
    @Test fun aRecordingSupersededInItsFinalPassIsQueued() =
        assertEquals(cancelledInTheFinalPass(superseded = true), listOf(SessionLibrary.list(ctx).single().id))
    @Test fun aRecordingStoppedInItsFinalPassIsOnlySaved() {
        assertTrue(cancelledInTheFinalPass(superseded = false).isEmpty())
        assertEquals(1, SessionLibrary.list(ctx).size)
    }

    /** The next start clears the flags while this run still finishes: it keeps what it was asked. */
    @Test fun aStartRightAfterTheCaptureDoesNotUndoItsQueueRequest() {
        RunRegistry.queueStopped = true
        val engine = ScriptedEngine()
        val host = FakePipelineHost(ctx, scope, engine)
        val p = pipeline(host)
        engine.onClose = { p.resetStopFlags() }
        runBlocking {
            val run = scope.async(RunGen(7)) { p.run() }
            withTimeout(20_000) {
                while (host.of<TranscriptEvent.UtteranceSnapshot>().size < 3) delay(20)
                p.requestStop(defer = true, queueOnSave = true)
                run.await()
            }
        }
        assertEquals(listOf(SessionLibrary.list(ctx).single().id), studio.primeminutes.core.library.ProcessingQueue.ids(ctx))
        assertFalse(RunRegistry.queueStopped)
    }

    @Test fun aNewStartClearsTheStopFlags() {
        val p = RecordingPipeline(FakePipelineHost(ctx, scope))
        p.requestStop(defer = true, queueOnSave = true)
        assertTrue(p.stopRequested && p.deferRequested && p.queueOnSave)
        p.resetStopFlags()
        assertFalse(p.stopRequested || p.deferRequested || p.queueOnSave)
    }

    @Test fun cancellingKeepsTheCaptureAndTheFrozenTranscript() = runBlocking {
        val host = FakePipelineHost(ctx, scope)
        val p = pipeline(host)
        val run = scope.async(RunGen(7)) { p.run() }
        withTimeout(20_000) {
            while (host.of<TranscriptEvent.UtteranceSnapshot>().size < 4) delay(20)
            run.cancelAndJoin()
        }
        val entry = SessionLibrary.list(ctx).single()
        val progress = SessionLibrary.loadProgress(entry)!!   // the frozen prefix, for Resume
        assertFalse(progress.asrComplete)
        assertEquals(FakePipelineHost.FP, progress.fingerprint)
        assertTrue(progress.utterances.isNotEmpty())
        assertTrue("no terminal events after a cancel", host.of<TranscriptEvent.Complete>().isEmpty())
        assertFalse(RunRegistry.recordingActive)
    }

    /**
     * ⏭ Next talk: the screen answers RecordingSaved by starting the next recording, and the
     * service's start cancels the previous run (previousJob.cancel()). That cancel used to land
     * in the sidecar write that followed RecordingSaved, before the talk was handed to the reader:
     * the run's teardown (closeLive) then aborted the reading of a finished meeting, which stayed
     * RECORDED until some later drain (Note10+, 2026-10-19). The hand-over must precede the
     * announcement and survive the cancel.
     */
    @Test fun nextTalksCancelRightAfterRecordingSavedStillHandsTheTalkOver() = runBlocking {
        val host = FakePipelineHost(ctx, scope)
        val p = pipeline(host)
        val run = scope.async(RunGen(7), start = kotlinx.coroutines.CoroutineStart.LAZY) { p.run() }
        host.onEvent = { if (it is TranscriptEvent.RecordingSaved) run.cancel() }
        run.start()
        withTimeout(20_000) {
            while (host.of<TranscriptEvent.UtteranceSnapshot>().size < 3) delay(20)
            p.requestStop(defer = true, queueOnSave = true)
            runCatching { run.await() }
        }
        // What the service does after every run: drop a live task that was never handed over.
        host.reader.closeLive(host.reader.liveReader)
        val entry = SessionLibrary.list(ctx).single()
        val task = host.reader.readTasks.single()
        assertFalse("the finished talk's reading was aborted", task.aborted)
        assertTrue(task.final.isCompleted)
        assertTrue(task.final.getCompleted().isNotEmpty())
        assertEquals(entry.id, task.entry?.id)
        assertTrue(SessionLibrary.loadPendingTranscript(entry, FakePipelineHost.FP)!!.isNotEmpty())
        assertEquals(listOf(entry.id), studio.primeminutes.core.library.ProcessingQueue.ids(ctx))
    }
}

/**
 * A short talk in the live engine's replace-all shape: "Luigi" settles on the 3rd snapshot, "budget"
 * stays in the provisional tail; the final pass re-cuts the lines and settles everything.
 */
private class KeywordTalkEngine : studio.primeminutes.core.asr.LiveAsrEngine {
    override var speakerCount: Int? = null
    private fun u(i: Int, text: String, start: Double, end: Double) = TranscriptEvent.Utterance(i, text, start, end, i % 2)
    private val a = u(0, "Hello all", 0.0, 1.0)
    private val b = u(1, "Luigi, what do you think", 1.0, 2.5)
    private fun live(sec: Double) = when {
        sec < 0.5 -> TranscriptEvent.UtteranceSnapshot(listOf(a), stable = 0)
        sec < 1.0 -> TranscriptEvent.UtteranceSnapshot(listOf(a, b), stable = 1)
        sec < 1.5 -> TranscriptEvent.UtteranceSnapshot(listOf(a, b, u(2, "about the budget", 2.5, 3.0)), stable = 2)
        else -> TranscriptEvent.UtteranceSnapshot(listOf(a, b, u(2, "about the budget plan", 2.5, 3.5)), stable = 2)
    }

    override fun transcribeLive(chunks: kotlinx.coroutines.flow.Flow<FloatArray>) = kotlinx.coroutines.flow.flow<TranscriptEvent> {
        var fed = 0L
        var last: TranscriptEvent.UtteranceSnapshot? = null
        chunks.collect { c ->
            fed += c.size
            val s = live(fed / 16_000.0)
            if (s != last) { last = s; emit(s) }
        }
        speakerCount = 2
        val final = listOf(u(0, "Hello all, Luigi", 0.0, 1.5), u(1, "what do you think about the budget plan", 1.5, 3.5))
        emit(TranscriptEvent.UtteranceSnapshot(final, stable = final.size))
    }

    override fun close() {}
}
