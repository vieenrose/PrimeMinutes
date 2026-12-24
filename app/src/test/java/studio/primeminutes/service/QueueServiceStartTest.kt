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
        assertFalse("its talk goes to the queue", host().startForegroundTyped(old, recording = false, text = "late"))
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
        settle()
        assertTrue("cut short", second.isCancelled)
        assertEquals("not beside the stuck run", listOf("a"), ProcessingQueue.ids(ctx))
        native.complete()
        until("then it runs") { ProcessingQueue.size(ctx) == 0 }
    }
    @Test fun aStartAfterTwoTimeoutsWaitsForTheFirstRunToo() = thirdRunWaits {
        service.onTimeout(1, 1); start(null, 2); service.onTimeout(2, 1)
    }
    @Test fun aStartThatSupersedesAWaitingRunWaitsForTheFirstRunToo() = thirdRunWaits {}

    /** The service's pipelines, on test files, a scripted engine and a reader that never reads. */
    private inner class Pipelines(val engine: ScriptedEngine = ScriptedEngine(blockDelayMs = 30)) {
        /** Runs that reached their model check. */
        val begun = java.util.concurrent.atomic.AtomicInteger()
        var onModels: () -> Unit = {}
        /** Runs on the decoder's thread before the first block. */
        @Volatile var onDecode: () -> Unit = {}
        /** Microphones opened. */
        val opened = java.util.concurrent.atomic.AtomicInteger()
        val idle = inertReader(ctx)
        private val real: PipelineHost = this@QueueServiceStartTest.host()
        private val fake = FakePipelineHost(ctx, real.scope, engine, durationSec = 6.0)
        val host: PipelineHost = object : PipelineHost by real {
            override val reader = idle
            override suspend fun ensureEngineModels(models: studio.primeminutes.core.models.ModelManager) { begun.incrementAndGet(); onModels() }
            override fun createEngine(models: studio.primeminutes.core.models.ModelManager) = fake.createEngine(models)
            override fun probeDurationSec(uri: android.net.Uri) = 6.0
            override fun decodeToWav16k(uri: android.net.Uri, dest: java.io.File, onChunk: (FloatArray, Int) -> Unit): Long {
                onDecode()
                return fake.decodeToWav16k(uri, dest, onChunk)
            }
            // The real ones would load the dictionaries, which are not there without the app resources, and
            // leave them cached empty for every later test of the same JVM (OpenCcConverter.s2t).
            override fun outputConverter(cfg: studio.primeminutes.core.config.TranscriptionConfig): studio.primeminutes.core.text.OpenCcConverter? = null
            override fun transcriptConverter(): studio.primeminutes.core.text.OpenCcConverter? = null
            override fun speechModelReachable(models: studio.primeminutes.core.models.ModelManager, latencyMs: Int) = true
            override fun readerReachable(models: studio.primeminutes.core.models.ModelManager) = true
            override val keywordAlerts = RecordingAlerts()
        }
        val recording = RecordingPipeline(host) {
            opened.incrementAndGet()
            studio.primeminutes.core.audio.AudioRecorder(feed = testWav(java.io.File(ctx.cacheDir, "feed.wav"), 2.5))
        }
        init {
            studio.primeminutes.core.library.SessionLibrary.root(ctx).deleteRecursively()
            field("importPipeline").set(service, ImportPipeline(host))
            field("recordingPipeline").set(service, recording)
        }
    }
    /** Every RecordingSaved the service sends out while [body] runs, with the session it is addressed to. */
    private fun saved(body: () -> Unit): List<Pair<Int, String>> {
        val got = java.util.Collections.synchronizedList(ArrayList<Pair<Int, String>>())
        val listen = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            RunRegistry.events.collect { s -> (s.event as? studio.primeminutes.core.events.TranscriptEvent.RecordingSaved)?.let { got += s.gen to it.uri } }
        }
        try { body() } finally { listen.cancel() }
        return got.toList()
    }
    private fun library() = studio.primeminutes.core.library.SessionLibrary.list(ctx)
    private fun importCopy(name: String) = testWav(java.io.File(java.io.File(ctx.filesDir, "audio"), name), 6.0)
    private fun importFile(f: java.io.File, id: Int) = service.onStartCommand(Intent(ctx, TranscriptionService::class.java)
        .putExtra(TranscriptionService.EXTRA_AUDIO_URI, android.net.Uri.fromFile(f).toString())
        .putExtra(TranscriptionService.EXTRA_RUN_GEN, id), 0, id)
    private fun job() = field("pipelineJob").get(service) as kotlinx.coroutines.Job?

    /** Import A transcribes, import B supersedes it and waits; [then] happens while A, cancelled, is still held
     *  in its native engine. Both are over on return. */
    private fun twoImports(then: (a: kotlinx.coroutines.Job, b: kotlinx.coroutines.Job, copyB: java.io.File) -> Unit): Pipelines {
        val gate = java.util.concurrent.CountDownLatch(1)
        val held = java.util.concurrent.atomic.AtomicBoolean()
        val p = Pipelines(ScriptedEngine(blockDelayMs = 60).apply { onClose = { held.set(true); gate.await() } })
        RunRegistry.queueStopped = true   // the queue is only looked at, not drained
        try {
            importFile(importCopy("shared_a"), 1)
            until("A transcribes") { p.engine.fedSamples > 16_000 }
            val a = job()!!
            val copyB = importCopy("shared_b")
            importFile(copyB, 2)
            val b = job()!!
            until("A is held") { held.get() }
            then(a, b, copyB)
            settle()
            assertFalse(a.isCompleted)
            assertFalse("B, though cancelled, waits for A", b.isCompleted)
            gate.countDown()
            until("both are over") { a.isCompleted && b.isCompleted }
        } finally { gate.countDown() }
        return p
    }

    @Test fun threeImportsInARowLoseNone() {
        val p = twoImports { _, _, _ -> importFile(importCopy("shared_c"), 3) }
        until("C runs") { p.begun.get() == 2 }   // A and C: B did no work
        val ids = ProcessingQueue.ids(ctx)
        assertEquals("A and B, once each: $ids", 2, ids.toSet().size); assertEquals(2, ids.size)
        assertTrue(library().map { it.id }.containsAll(ids))
        val c = job()!!
        service.onTimeout(3, 1)
        until("C unwinds") { c.isCompleted }
    }

    @Test fun aStoppedSecondImportDoesNotTakeTheFirstOneWithIt() {
        lateinit var second: java.io.File
        lateinit var p: Pipelines
        val saved = saved {
            p = twoImports { _, _, copyB -> second = copyB; start(TranscriptionService.ACTION_STOP, 3) }
            until("the service stops") { shadowOf(service).isStoppedBySelf }
        }
        val a = android.net.Uri.fromFile(library().single().wavFile).toString()
        assertTrue("A's session follows A", saved.isNotEmpty())
        assertEquals("and B's is told nothing of it", setOf(1 to a), saved.toSet())
        assertEquals("B did no work", 1, p.begun.get())
        assertTrue("B was stopped, not superseded", second.exists())
        assertEquals(listOf(library().single().id), ProcessingQueue.ids(ctx))
        assertFalse(RunRegistry.pipelineActive); assertNull(job())
    }

    /** The second start waits for a stuck run when the third comes: it opens no microphone, and still ends properly. */
    @Test fun aWaitingRecordingThatIsSupersededNeverOpensTheMicrophone() {
        val p = Pipelines()
        val native = stuckRun()
        start(TranscriptionService.ACTION_RECORD, 1)
        val second = job()!!
        start(TranscriptionService.ACTION_RECORD, 2)
        settle()
        assertFalse("it still waits", second.isCompleted)
        start(TranscriptionService.ACTION_STOP, 3)
        settle()
        native.complete()
        until("the runs end") { second.isCompleted && !RunRegistry.pipelineActive }
        assertEquals("no microphone was opened", 0, p.opened.get())
        assertEquals(0, p.begun.get()); assertTrue(library().isEmpty())
        assertNull(currentRun())
    }

    /** Stop & save from the notification asks for no queue: a start that follows at once must not lose the talk. */
    @Test fun aSupersededRecordingWaitsInTheQueue() {
        val p = Pipelines()
        RunRegistry.queueStopped = true
        start(TranscriptionService.ACTION_RECORD, 1)
        until("it transcribes") { p.engine.fedSamples > 32_000 }
        val first = job()!!
        val held = java.util.concurrent.atomic.AtomicBoolean()
        val gate = java.util.concurrent.CountDownLatch(1)
        p.engine.onClose = { held.set(true); gate.await() }
        start(TranscriptionService.ACTION_STOP_RECORDING, 2)
        until("the capture is over") { held.get() }
        assertEquals(1, p.opened.get())
        start(TranscriptionService.ACTION_RECORD, 3)
        gate.countDown()
        until("the first one is over") { first.isCompleted }
        assertEquals(listOf(library().single().id), ProcessingQueue.ids(ctx))
        service.onTimeout(3, 1); settle()
    }

    /** Stop on a run that banks nothing announces no meeting, least of all the one an earlier Stop banked. */
    @Test fun aStopOnALaterRunDoesNotAnnounceTheEarlierImport() {
        val p = Pipelines()
        RunRegistry.queueStopped = true
        val first = saved {
            importFile(importCopy("shared_a"), 1)
            until("A transcribes") { p.engine.fedSamples > 32_000 }
            val a = job()!!
            start(TranscriptionService.ACTION_STOP, 2)
            until("A is over") { a.isCompleted }; settle()
        }
        assertEquals("the Stop is announced to A", setOf(1), first.map { it.first }.toSet())
        val native = stuckRun()
        val later = saved {
            importFile(importCopy("shared_b"), 5)
            start(TranscriptionService.ACTION_STOP, 6)
            native.complete(); settle()
        }
        assertEquals(emptyList<Pair<Int, String>>(), later)
    }

    /** Superseded once its source is open but before a second of it is decoded: nothing is banked, the source is kept. */
    @Test fun anImportSupersededBeforeItsFirstSecondIsKept() {
        val p = Pipelines()
        RunRegistry.queueStopped = true
        val reached = java.util.concurrent.atomic.AtomicBoolean()
        val gate = java.util.concurrent.CountDownLatch(1)
        p.onDecode = { if (reached.compareAndSet(false, true)) { gate.await(); throw kotlinx.coroutines.CancellationException("cut") } }
        val copy = importCopy("shared_a")
        try {
            importFile(copy, 1)
            until("A opens its source") { reached.get() }
            val a = job()!!
            importFile(importCopy("shared_b"), 2)
            gate.countDown()
            until("A is over") { a.isCompleted }
        } finally { gate.countDown() }
        val id = ProcessingQueue.ids(ctx).single()
        val kept = library().single { it.id == id }
        assertNotNull(studio.primeminutes.core.library.SessionLibrary.importSource(kept))
        assertFalse("moved, not left to the next clean-up", copy.exists())
        val b = job()!!
        service.onTimeout(2, 1); until("B unwinds") { b.isCompleted }
    }

    /** What a meeting can be left with, and the file its row starts a run on. */
    private enum class Left { SOURCE, PARTIAL, WHOLE }
    private fun meeting(left: Left): Pair<studio.primeminutes.core.library.SessionLibrary.Entry, java.io.File> {
        val lib = studio.primeminutes.core.library.SessionLibrary
        val e = if (left == Left.SOURCE) lib.promoteImport(ctx, importCopy("shared_m"), "M")!!
            else lib.promoteRecording(ctx, testWav(java.io.File(ctx.cacheDir, "m.wav"), if (left == Left.WHOLE) 6.0 else 2.0), 6)!!
        if (left == Left.PARTIAL) lib.keepImportSource(e, importCopy("shared_m"))
        return e to (if (left == Left.SOURCE) lib.importSource(e)!! else e.wavFile)
    }

    /** A meeting of the library being processed, superseded by [next]; its place in the queue afterwards. */
    private fun supersedeMeeting(left: Left, next: (java.io.File) -> java.io.File): Pair<String, List<String>> {
        val p = Pipelines()
        RunRegistry.queueStopped = true
        ProcessingQueue.clear(ctx)
        val (e, file) = meeting(left)
        importFile(file, 1)
        until("$left transcribes") { p.engine.fedSamples > 48_000 }
        val run = job()!!
        importFile(next(file), 2)
        until("$left is over") { run.isCompleted }
        val ids = ProcessingQueue.ids(ctx)
        assertEquals("$left: no second meeting", 1, library().count { it.id == e.id })
        assertTrue("$left: at most the next one beside it", library().size <= 2)
        val second = job()
        service.onTimeout(2, 1); until("the next one unwinds") { second?.isCompleted != false }
        return e.id to ids
    }

    @Test fun aSupersededMeetingIsQueuedOnceWhateverItIsLeftWith() = Left.entries.forEach { left ->
        val (id, ids) = supersedeMeeting(left) { importCopy("shared_other") }
        assertEquals("$left", listOf(id), ids)
    }

    /** The run that takes over is on the same meeting: that one does it, the queue would do it a second time. */
    @Test fun aMeetingStartedAgainIsNotQueuedBehindItself() = Left.entries.forEach { left ->
        val (_, ids) = supersedeMeeting(left) { it }
        assertEquals("$left", emptyList<String>(), ids)
    }

    /** A meeting whose audio is gone (neither recording.wav nor its source): the run fails, says so, and leaves nothing behind. */
    @Test fun aMeetingWithoutAudioStartedByHandFailsCleanly() {
        val p = Pipelines()
        RunRegistry.queueStopped = true
        val e = meeting(Left.WHOLE).first
        assertTrue(e.wavFile.delete())
        val failed = java.util.Collections.synchronizedList(ArrayList<Int>())
        val listen = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            RunRegistry.events.collect { s -> if (s.event is studio.primeminutes.core.events.TranscriptEvent.Failed) failed += s.gen }
        }
        try {
            importFile(e.wavFile, 1)
            until("the run ends") { !RunRegistry.pipelineActive }; settle()
        } finally { listen.cancel() }
        assertEquals("said once, to its own session", listOf(1), failed.toList())
        assertNull(job()); assertNull(currentRun())
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertEquals("still there, alone", listOf(e.id), library().map { it.id })
        assertFalse("nothing was made up", library().single().wavFile.exists())
        assertTrue("not queued to fail again", ProcessingQueue.ids(ctx).isEmpty())
        // The next run is not affected.
        importFile(importCopy("shared_next"), 2)
        until("the next one transcribes") { p.engine.fedSamples > 16_000 }
        val next = job()!!
        service.onTimeout(2, 1); until("it unwinds") { next.isCompleted }
    }

    @Test fun aStoppedRunThatStillUnwindsDoesNotBringTheForegroundBack() = runBlocking {
        val native = stuckRun()
        start(null, 1)
        val stopped = currentRun()!!
        field("phaseStatus").set(service, "Transcribing")
        start(TranscriptionService.ACTION_STOP, 2)
        val (types, text) = foreground.types.toList() to shown()
        assertFalse(host().startForegroundTyped(stopped, recording = false, text = "late"))
        host().updateNotification(stopped, "late")
        kotlinx.coroutines.withContext(stopped) { service.emitEvent(studio.primeminutes.core.events.TranscriptEvent.Status("late")) }
        assertEquals(types, foreground.types); assertEquals(text, shown())
        assertNull(field("phaseStatus").get(service))
        native.complete(); settle()
    }

    @Test fun aRunThatEndsNormallySpeaksForNobodyAndLetsTheQueueGoOn() = runBlocking {
        modelsAtHand()
        start(null, 1)
        val run = currentRun()!!
        ProcessingQueue.enqueue(ctx, listOf("a"))   // no such meeting: a drain drops it
        until("the run ends") { !RunRegistry.pipelineActive }
        assertEquals("the queue went on", 0, ProcessingQueue.size(ctx))
        assertNull(currentRun())
        val types = foreground.types.toList()
        assertFalse(host().startForegroundTyped(run, recording = false, text = "late"))
        assertEquals(types, foreground.types)
        // The reader has no run: it still speaks.
        service.updateNotification("Summarizing")
        assertEquals("Summarizing", shown())
    }

    @Test fun aNewRunDoesNotInheritThePhaseOfTheOneBefore() {
        val native = stuckRun()
        field("phaseStatus").set(service, "Transcribing"); field("lastNotifPct").set(service, 42)
        start(TranscriptionService.ACTION_RECORD, 1)
        assertNull(field("phaseStatus").get(service)); assertEquals(-1, field("lastNotifPct").get(service))
        service.onTimeout(1, 1); native.complete(); settle()
    }

    /** A superseded run's download ends last, after the reader's beside it painted the percentage of both. */
    @Test fun aSupersededRunsDownloadDoesNotLeaveItsPercentageUp() {
        val native = stuckRun()
        val old = PipelineRun().also { field("currentRun").set(service, it) }
        start(TranscriptionService.ACTION_RECORD, 1)
        service.dlBegin("llm", 100L)
        service.reportDownload(TranscriptionService.UNTAGGED, "llm", studio.primeminutes.R.string.svc_downloading_models_pct, 1f)
        val painted = shown()
        service.dlEnd("llm")
        // Cancelled before the first byte: only the end of its download matters here.
        runBlocking {
            launch(old) {
                coroutineContext[kotlinx.coroutines.Job]!!.cancel()
                host().ensureEngineModels(studio.primeminutes.core.models.ModelManager(ctx))
            }.join()
        }
        assertFalse("the percentage is gone", painted == shown())
        assertEquals("#${studio.primeminutes.R.string.status_recording}", shown())
        service.onTimeout(1, 1); native.complete(); settle()
    }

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
