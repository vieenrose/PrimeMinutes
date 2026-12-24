package studio.primeminutes.service

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.models.DownloadPlan
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelPrefetch
import studio.primeminutes.core.models.wifiWithConsent

/** The real service around the queue: a refused startForeground, a start asked for while a run ends, a Stop. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(shadows = [PickyForeground::class])
class QueueServiceStartTest {
    private lateinit var ctx: Context
    private lateinit var c: ServiceController<TranscriptionService>
    private val service get() = c.get()

    @Before fun setUp() = runBlocking {
        ctx = stringlessContext(ApplicationProvider.getApplicationContext())
        RunRegistry.resetForTest()
        ProcessingQueue.clear(ctx)
        ModelPrefetch.resetForTest()
        ModelPrefetch.startQueue = { _, _ -> }
        ModelPrefetch.askStep = { _, _ -> }
        c = Robolectric.buildService(TranscriptionService::class.java)
        ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }.set(service, ctx)
        c.create()
        Unit
    }
    @After fun tearDown() = runBlocking {
        c.destroy()
        QueueStarter.startService = QueueStarter.defaultStartService
        ModelPrefetch.resetForTest()
        ModelPrefetch.setConsent(ctx, DownloadPlan.Consent.UNSET)
        ProcessingQueue.clear(ctx)
        RunRegistry.resetForTest()
    }

    private fun queueStart(modelsIn: Boolean = false) = Intent(ctx, TranscriptionService::class.java)
        .setAction(TranscriptionService.ACTION_PROCESS_QUEUE)
        .putExtra(TranscriptionService.EXTRA_ONLY_IF_IDLE, true)
        .putExtra(TranscriptionService.EXTRA_MODELS_IN, modelsIn)
    private fun field(name: String) = TranscriptionService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun until(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("timed out: $what", System.currentTimeMillis() < end)
            shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10)
        }
    }
    private fun wakeLockHeld() = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()?.isHeld == true

    @Test fun aRefusedForegroundLeavesTheMeetingQueuedAndSaysSo() {
        ProcessingQueue.enqueue(ctx, listOf("a"))
        shadowOf(service).setThrowInStartForeground(IllegalStateException("Time limit already exhausted"))
        service.onStartCommand(queueStart(modelsIn = true), 0, 1)
        assertNull(field("pipelineJob").get(service))
        assertFalse(RunRegistry.pipelineActive); assertFalse(RunRegistry.queueDraining)
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
        assertNotNull(shadowOf(ctx.getSystemService(NotificationManager::class.java)).getNotification(4211))
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(wakeLockHeld())
    }

    @Test fun aRefusedRecordingDoesNotLeaveTheServiceAsAMicrophoneOne() {
        shadowOf(service).setThrowInStartForeground(SecurityException("microphone"))
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_RECORD), 0, 1)
        assertEquals(false, field("notifRecording").get(service))
        assertFalse(RunRegistry.pipelineActive); assertFalse(RunRegistry.recordingJobActive)
    }

    @Test fun aRunThatEndsHandsTheMicrophoneBack() {
        // The drain ends at once (empty queue); the flag is what a recording cut short left.
        service.onStartCommand(queueStart(), 0, 1)
        field("notifRecording").set(service, true)
        until("the drain ends") { !RunRegistry.pipelineActive }
        assertEquals(false, field("notifRecording").get(service))
    }

    /** A drain that waits for the download, then ends with the meeting still queued. */
    private fun drainThatWaits() {
        wifiWithConsent(ctx)
        ModelPrefetch.speechFetch = { _, _, _, _ -> awaitCancellation() }
        ModelPrefetch.start(ctx, DownloadPlan.Pending(100L, 0L), 480, LlmRegistry.byId("prime6-v2-rc2"))
        ProcessingQueue.enqueue(ctx, listOf("a"))   // no such meeting: a drain that goes on drops it
        QueueStarter.startService = { _, i -> service.onStartCommand(i, 0, 2) }
        QueueStarter.start(ctx, modelsIn = false)
        assertTrue(RunRegistry.queueDraining)
        Thread.sleep(300)
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
    }

    @Test fun aStartAskedForWhileTheDrainEndsIsNotLost() {
        drainThatWaits()
        QueueStarter.start(ctx, modelsIn = true)
        ModelPrefetch.cancel()   // the wait ends without the models: that drain gives up
        until("a second drain takes the queue") { ProcessingQueue.size(ctx) == 0 }
        until("and ends") { !RunRegistry.pipelineActive }
    }

    @Test fun aStopOnTheQueueWinsOverAStartAskedFor() {
        drainThatWaits()
        QueueStarter.start(ctx, modelsIn = true)
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_STOP), 0, 3)
        until("the drain ends") { !RunRegistry.pipelineActive }
        QueueStarter.start(ctx, modelsIn = true)
        service.onStartCommand(queueStart(modelsIn = true), 0, 4)   // one already on its way
        repeat(30) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertFalse(RunRegistry.pipelineActive)
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
        // "Process now" lifts it.
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_PROCESS_QUEUE), 0, 5)
        assertFalse(RunRegistry.queueStopped)
        assertTrue(RunRegistry.queueDraining)
    }

    /** Android 15's dataSync budget runs out during the wait. */
    @Test fun aTimeoutDuringTheWaitEndsCleanlyAndKeepsTheMeeting() {
        drainThatWaits()
        QueueStarter.start(ctx, modelsIn = false)
        service.onTimeout(1, 1)
        repeat(30) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertFalse(RunRegistry.pipelineActive); assertFalse(RunRegistry.queueDraining)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
    }

    private val foreground get() = org.robolectric.shadow.api.Shadow.extract<PickyForeground>(service)
    private val dataSync = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    private val microphone = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    private fun settle() = repeat(30) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }

    /** An import without a source: it fails at once, and its end is what is looked at. */
    private fun shortRun(before: () -> Unit = {}) {
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java), 0, 1)
        before()
        until("the run ends") { !RunRegistry.pipelineActive }
        settle()
    }

    /** The models can be had: a drain goes on. */
    private fun modelsAtHand() {
        wifiWithConsent(ctx)
        ModelPrefetch.speechFetch = { _, _, _, _ -> }
        ModelPrefetch.readerFetch = { _, _, _, _ -> }
    }

    @Test fun aRunThatEndsLeavesAQueueTheUserStoppedAlone() {
        modelsAtHand()
        ProcessingQueue.enqueue(ctx, listOf("a"))   // no such meeting: a drain drops it
        RunRegistry.queueStopped = true
        shortRun()
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx)); assertTrue(RunRegistry.queueStopped)
        RunRegistry.queueStopped = false
        shortRun()
        assertEquals(0, ProcessingQueue.size(ctx))
    }

    /** A run going on, with a notification of its own. */
    private fun runWithProgress() = kotlinx.coroutines.Job().also {
        field("pipelineJob").set(service, it)
        RunRegistry.runStarting(recording = false, queue = false)
        RunRegistry.pipelineStarted(RunRegistry.Run(RunRegistry.Kind.IMPORT, 5, "content://x/a.mp3", 1L))
        field("notifText").set(service, "Transcribing"); field("notifPct").set(service, 42); field("notifSince").set(service, 1234L)
    }

    private fun assertProgressKept(run: kotlinx.coroutines.Job) {
        assertEquals("foreground again, as it was", listOf(dataSync), foreground.types)
        assertEquals("Transcribing", field("notifText").get(service)); assertEquals(42, field("notifPct").get(service))
        assertEquals(1234L, field("notifSince").get(service)); assertEquals(false, field("notifRecording").get(service))
        assertTrue(run.isActive); assertFalse(shadowOf(service).isStoppedBySelf)
        assertEquals(RunRegistry.Kind.IMPORT, RunRegistry.jobs.value.pipeline?.kind)
    }

    @Test fun aStartRefusedBesideARunKeepsTheServiceForegroundWithItsNotification() {
        val run = runWithProgress()
        foreground.refused += microphone
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_RECORD), 0, 2)
        assertProgressKept(run)
    }

    @Test fun aTileTapRefusedBesideARunKeepsItsNotification() {
        val run = runWithProgress()
        foreground.refused += microphone
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_TOGGLE_RECORDING), 0, 2)
        assertProgressKept(run)
    }

    @Test fun aRefusedForegroundLeavesTheNotificationFieldsAlone() {
        val run = runWithProgress()
        foreground.refused += listOf(microphone, dataSync)
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_RECORD), 0, 2)
        foreground.refused.clear()
        service.onStartCommand(queueStart(), 0, 3)
        assertProgressKept(run)
    }

    /** The capture is over and data sync is refused: nothing goes on processing as a microphone service. */
    @Test fun processingRefusedAfterACaptureStopsAndTheMeetingWaitsInTheQueue() {
        val reader = field("reader").get(service) as ReaderWorker
        val entry = studio.primeminutes.core.library.SessionLibrary.promoteRecording(ctx, testWav(java.io.File(ctx.cacheDir, "cap.wav"), 3.0), 3)!!
        val task = reader.ReadTask(7, null, withTitle = true, entry = entry)
        shortRun {
            synchronized(reader.readLock) { reader.readTasks.add(task) }
            field("notifRecording").set(service, true); foreground.refused += dataSync
        }
        assertTrue("the reading stopped", task.aborted)
        assertEquals(listOf(entry.id), ProcessingQueue.ids(ctx)); assertTrue(entry.wavFile.exists())
        assertEquals(false, field("notifRecording").get(service)); assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun theQueueDoesNotGoOnAsAMicrophoneService() {
        ProcessingQueue.enqueue(ctx, listOf("a"))
        modelsAtHand()
        shortRun { field("notifRecording").set(service, true); foreground.refused += dataSync }
        assertEquals("not drained", listOf("a"), ProcessingQueue.ids(ctx))
        assertFalse(RunRegistry.queueDraining); assertTrue(shadowOf(service).isStoppedBySelf)
    }

    /** The teardown's own start is refused: the notice is only shown when the models are in. */
    private fun modelsInSurvives(ask: () -> Unit) {
        drainThatWaits()
        ask()
        foreground.refused += dataSync
        ModelPrefetch.cancel()
        until("the drain ends") { !RunRegistry.pipelineActive }
        settle()
        assertNotNull(shadowOf(ctx.getSystemService(NotificationManager::class.java)).getNotification(4211))
    }
    @Test fun modelsInIsKeptThroughARememberedStart() = modelsInSurvives { QueueStarter.start(ctx, modelsIn = true) }
    @Test fun modelsInIsKeptThroughAStartThatYields() = modelsInSurvives { service.onStartCommand(queueStart(modelsIn = true), 0, 3) }

    @Test fun nothingIsRelaunchedAfterATimeout() {
        drainThatWaits()
        val before = foreground.types.size
        service.onTimeout(1, 1)
        RunRegistry.wantQueue(modelsIn = true)   // asked for just before the run was declared over
        settle()
        assertEquals("no new start", before, foreground.types.size)
        assertFalse(RunRegistry.pipelineActive)
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
    }

    @Test fun aStartAfterATimeoutWaitsForTheRunThatUnwinds() {
        modelsAtHand()
        val unwound = kotlinx.coroutines.CompletableDeferred<Unit>()
        val unwinding = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { unwound.await() }   // a native call deaf to it
        }
        field("windingDown").set(service, listOf(unwinding))
        ProcessingQueue.enqueue(ctx, listOf("a"))
        service.onStartCommand(queueStart(), 0, 2)
        settle()
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
        unwound.complete(Unit)
        until("then it runs") { ProcessingQueue.size(ctx) == 0 }
    }

    private fun start(action: String?, id: Int) =
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(action), 0, id)
    private fun currentRun() = field("currentRun").get(service) as PipelineRun?
    private fun host() = field("pipelineHost").get(service) as PipelineHost
    private fun shown() = field("notifText").get(service)

    /** A run stuck in a native call deaf to cancellation, until [CompletableJob.complete][kotlinx.coroutines.CompletableJob]. */
    private fun stuckRun(): kotlinx.coroutines.CompletableJob {
        val native = kotlinx.coroutines.Job()
        field("pipelineJob").set(service, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            .launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { native.join() }
            })
        return native
    }

    @Test fun aSupersededRunLeavesTheNewRecordingsForegroundAlone() = runBlocking {
        val native = stuckRun()
        val old = PipelineRun().also { field("currentRun").set(service, it) }
        start(TranscriptionService.ACTION_RECORD, 1)   // waits for the stuck run
        assertEquals(listOf(microphone), foreground.types)
        val text = shown()
        assertTrue("its talk may still be read: the service is up", host().startForegroundTyped(old, recording = false, text = "late"))
        host().updateNotification(old, "late")
        kotlinx.coroutines.withContext(old) { service.emitEvent(studio.primeminutes.core.events.TranscriptEvent.Status("late")) }
        assertEquals("still a microphone service", listOf(microphone), foreground.types)
        assertEquals(true, field("notifRecording").get(service)); assertEquals(text, shown())
        // The current run does change them.
        assertTrue(host().startForegroundTyped(currentRun(), recording = false, text = "mine"))
        assertEquals(listOf(microphone, dataSync), foreground.types); assertEquals("mine", shown())
        service.onTimeout(1, 1)
        native.complete(); settle()
    }

    @Test fun aRunCutShortByATimeoutDoesNotBringTheForegroundBack() = runBlocking {
        val native = stuckRun()
        start(null, 1)
        val cut = currentRun()
        service.onTimeout(1, 1)
        val (types, text) = foreground.types.toList() to shown()
        assertFalse("nothing may process: its talk goes to the queue", host().startForegroundTyped(cut, recording = false, text = "late"))
        host().updateNotification(cut, "late")
        kotlinx.coroutines.withContext(cut!!) { service.emitEvent(studio.primeminutes.core.events.TranscriptEvent.Status("late")) }
        assertEquals(types, foreground.types); assertEquals(text, shown())
        native.complete(); settle()
    }

    /** [cut] ends the run that waits for the stuck one: the next start must still wait for the stuck one. */
    private fun thirdRunWaits(cut: () -> Unit) {
        modelsAtHand()
        val native = stuckRun()
        start(null, 1)
        val second = field("pipelineJob").get(service) as kotlinx.coroutines.Job
        cut()
        ProcessingQueue.enqueue(ctx, listOf("a"))   // no such meeting: a drain that runs drops it
        start(TranscriptionService.ACTION_PROCESS_QUEUE, 3)
        until("the second run is over") { second.isCompleted }
        settle()
        assertEquals("not beside the stuck run", listOf("a"), ProcessingQueue.ids(ctx))
        native.complete()
        until("then it runs") { ProcessingQueue.size(ctx) == 0 }
    }
    @Test fun aStartAfterTwoTimeoutsWaitsForTheFirstRunToo() = thirdRunWaits {
        service.onTimeout(1, 1); start(null, 2); service.onTimeout(2, 1)
    }
    @Test fun aStartThatSupersedesAWaitingRunWaitsForTheFirstRunToo() = thirdRunWaits {}

    @Test fun onlyTheUsersProcessNowForgetsAFailedDownload() {
        modelsAtHand()
        ModelPrefetch.speechFetch = { _, _, _, _ -> throw studio.primeminutes.core.models.ModelManager.ModelNotFound("gone") }
        val cfg = studio.primeminutes.core.config.ConfigStore.load(ctx)
        runBlocking { ModelPrefetch.start(ctx, DownloadPlan.Pending(100L, 0L), cfg.asrLatencyMs, LlmRegistry.byId(cfg.llmModelId))!!.join() }
        ProcessingQueue.enqueue(ctx, listOf("a"))
        ModelPrefetch.speechFetch = { _, _, _, _ -> }
        service.onStartCommand(queueStart(), 0, 1)
        until("the drain gives up") { !RunRegistry.pipelineActive }
        assertEquals(listOf("a"), ProcessingQueue.ids(ctx))
        service.onStartCommand(Intent(ctx, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_PROCESS_QUEUE), 0, 2)
        until("the queue is processed") { ProcessingQueue.size(ctx) == 0 }
    }
}
