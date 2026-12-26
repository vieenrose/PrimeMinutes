package studio.primeminutes.service

import android.content.Context
import android.net.Uri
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
import kotlinx.coroutines.withTimeoutOrNull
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
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import java.io.File

/** The file pipeline over one of our own work WAVs (no MediaCodec), a scripted engine, an inert reader. */
@RunWith(RobolectricTestRunner::class)
class ImportPipelineTest {
    private lateinit var ctx: Context
    private lateinit var scope: CoroutineScope

    @Before fun setUp() {
        ctx = stringlessContext(ApplicationProvider.getApplicationContext())
        SessionLibrary.root(ctx).deleteRecursively()
        RunRegistry.resetForTest()
        TranscriptionService.resumeRequested = false
        TranscriptionService.importResumeRequested = false
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
    @After fun tearDown() { scope.cancel(); SessionLibrary.root(ctx).deleteRecursively() }

    /** A decoded work WAV under files/audio: streamed as is, not decoded again. */
    private fun workWav(seconds: Double) =
        testWav(File(File(ctx.filesDir, "audio"), "decoded_${System.nanoTime()}.wav"), seconds)

    @Test fun queuePassOneTranscribesWithoutTheReaderOrTheLibrary() = runBlocking {
        val host = FakePipelineHost(ctx, scope, durationSec = 3.0)
        val wav = workWav(3.0)
        val res = scope.async(RunGen(TranscriptionService.QUEUE_GEN)) {
            ImportPipeline(host).run(Uri.fromFile(wav).toString(), summarizeAfter = false)
        }.await()!!
        val complete = host.of<TranscriptEvent.Complete>().single()
        assertEquals(2, complete.speakerCount)
        assertEquals(complete.utterances, res.first)
        assertNull(res.second.summary)
        // The queue owns its row: nothing promoted, the work WAV stays the player source.
        assertTrue(SessionLibrary.list(ctx).isEmpty())
        assertEquals(Uri.fromFile(wav).toString(), host.of<TranscriptEvent.RecordingSaved>().single().uri)
        assertTrue(host.reader.readTasks.isEmpty())
        assertTrue(host.of<TranscriptEvent.Progress>().last().fraction > 0.9f)
        assertTrue((host.engine as ScriptedEngine).closed)
    }

    @Test fun anImportIsSavedReadAndAttached() = runBlocking {
        val host = FakePipelineHost(ctx, scope, durationSec = 3.0)
        val p = ImportPipeline(host)
        val wav = workWav(3.0)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(wav).toString()) }
        // The live reading task gets the final transcript; the worker's result finishes the run.
        val task = withTimeout(20_000) {
            while (host.reader.readTasks.firstOrNull()?.final?.isCompleted != true) delay(20)
            host.reader.readTasks.single()
        }
        val entry = SessionLibrary.list(ctx).single()
        assertEquals("promoted from the ASR phase's finally", Uri.fromFile(entry.wavFile).toString(),
            host.of<TranscriptEvent.RecordingSaved>().single().uri)
        assertEquals(2, host.of<TranscriptEvent.Complete>().single().speakerCount)
        assertEquals("a new import takes no marks, not even a live capture's", emptyList<Double>(), task.marks)
        task.result.complete(ReaderWorker.SummaryResult("Title", "Summary"))
        val res = withTimeout(20_000) { run.await() }!!
        assertEquals("Summary", res.second.summary)
        assertEquals(host.of<TranscriptEvent.Complete>().single().utterances, res.first)
        assertTrue("the whole transcript is the checkpoint", SessionLibrary.loadProgress(entry)!!.asrComplete)
        assertNull(p.inFlight.wav)
        assertNull(host.reader.liveReader)
    }

    @Test fun aReRunOfAMeetingKeepsItsBookmarksInTheSummary() = runBlocking {
        val host = FakePipelineHost(ctx, scope, durationSec = 3.0)
        val p = ImportPipeline(host)
        suspend fun runToSummary(uri: String): ReaderWorker.ReadTask {
            val before = host.reader.readTasks.toList()
            val run = scope.async(RunGen(3)) { p.run(uri) }
            val task = withTimeout(20_000) {
                var t: ReaderWorker.ReadTask? = null
                while (t?.final?.isCompleted != true) { delay(20); t = host.reader.readTasks.firstOrNull { it !in before } }
                t!!
            }
            task.result.complete(ReaderWorker.SummaryResult("Title", "Summary"))
            withTimeout(20_000) { run.await() }
            return task
        }
        runToSummary(Uri.fromFile(workWav(3.0)).toString())
        val entry = SessionLibrary.list(ctx).single()
        File(entry.dir, "bookmarks.json").writeText("[1.5]")
        assertEquals(listOf(1.5), runToSummary(Uri.fromFile(entry.wavFile).toString()).marks)
    }

    @Test fun stopMidTranscriptionBanksTheAudioAndTheFrozenPrefixOnce() = runBlocking {
        val host = FakePipelineHost(ctx, scope, ScriptedEngine(blockDelayMs = 15), durationSec = 6.0)
        val p = ImportPipeline(host)
        val wav = workWav(6.0)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(wav).toString()) }
        withTimeout(20_000) { while (p.inFlight.checkpoint == null || host.of<TranscriptEvent.UtteranceSnapshot>().size < 3) delay(10) }
        // ACTION_STOP: bank first (the run may never unwind), then cancel and wait.
        p.inFlight.bankOnStop()
        val entry = SessionLibrary.list(ctx).single()
        val banked = SessionLibrary.loadProgress(entry)
        assertNotNull(banked)
        assertFalse(banked!!.asrComplete)
        run.cancelAndJoin()
        assertEquals("the pipeline's finally does not promote twice", 1, SessionLibrary.list(ctx).size)
        val kept = SessionLibrary.loadProgress(entry)!!
        assertFalse(kept.asrComplete)
        assertTrue(kept.utterances.isNotEmpty())
        assertTrue(host.of<TranscriptEvent.Complete>().isEmpty())
        assertFalse(wav.exists())
    }

    /** An import copy (filesDir/audio/shared_*, no extension): decoded, never streamed as is. */
    private fun importCopy(seconds: Double) =
        testWav(File(File(ctx.filesDir, "audio"), "shared_${System.nanoTime()}"), seconds)

    /** Stop while the file's length is read: no engine and no reader load for it, and the file is kept. */
    @Test fun aStopDuringTheMetadataReadsLoadsNothing() = runBlocking {
        val host = FakePipelineHost(ctx, scope, durationSec = 3.0)
        val src = importCopy(3.0)
        val probing = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
        host.onProbe = { probing.countDown(); go.await() }
        val run = scope.async(RunGen(3)) { ImportPipeline(host).run(Uri.fromFile(src).toString()) }
        assertTrue(probing.await(20, java.util.concurrent.TimeUnit.SECONDS))
        run.cancel(); go.countDown(); run.join()
        assertEquals(0, host.enginesCreated)
        assertNull(host.reader.liveReader)
        assertTrue(host.reader.readTasks.isEmpty())
        assertNotNull("the shared file is in the library", SessionLibrary.importSource(SessionLibrary.list(ctx).single()))
    }

    /**
     * Stop during the DECODE of a 12 s import, then Resume: the entry first holds only the decoded
     * prefix plus the kept source; the resume decodes the whole source and the meeting covers all of
     * it, once (field bug: 192 s of a 460 s file kept, Resume finished only those 192 s).
     */
    @Test fun aStopMidDecodeResumesToTheEndOfTheSource() = runBlocking {
        val host = FakePipelineHost(ctx, scope, ScriptedEngine(blockDelayMs = 5), durationSec = 12.0)
        host.decodeDelayMs = 25
        val p = ImportPipeline(host)
        val src = importCopy(12.0)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(src).toString()) }
        withTimeout(20_000) { while (p.inFlight.checkpoint == null || host.of<TranscriptEvent.UtteranceSnapshot>().size < 4) delay(10) }
        assertFalse("still decoding", p.inFlight.decoded)
        p.inFlight.bankOnStop()
        run.cancelAndJoin()
        val stopped = SessionLibrary.list(ctx).single()
        assertTrue("only a prefix was decoded", InFlightImport.bankedSeconds(stopped.wavFile, 0) in 1..10)
        assertEquals("the row lists the meeting's length, not the prefix", 12, stopped.durationSec)
        val source = SessionLibrary.importSource(stopped)
        assertNotNull("the source stays with the entry", source)
        assertFalse(src.exists())
        val prefix = SessionLibrary.loadProgress(stopped)!!
        assertFalse(prefix.asrComplete)

        // Resume ("繼續處理"): the library row re-runs its recording.wav with resumeRequested.
        val host2 = FakePipelineHost(ctx, scope, ScriptedEngine(), durationSec = 12.0)
        val p2 = ImportPipeline(host2)
        TranscriptionService.resumeRequested = true
        val run2 = scope.async(RunGen(4)) { p2.run(Uri.fromFile(stopped.wavFile).toString()) }
        val task = withTimeout(20_000) {
            while (host2.reader.readTasks.firstOrNull()?.final?.isCompleted != true) delay(20)
            host2.reader.readTasks.single()
        }
        assertEquals(listOf(Uri.fromFile(source).toString()), host2.decoded)
        task.result.complete(ReaderWorker.SummaryResult("Title", "Summary"))
        val (utts, _) = withTimeout(20_000) { run2.await() }!!
        val done = SessionLibrary.list(ctx).single()
        assertEquals("the whole file", 12, done.durationSec)
        assertEquals(12.0, (done.wavFile.length() - 44) / 32_000.0, 0.01)
        assertNull("the source is no longer needed", SessionLibrary.importSource(done))
        assertTrue("lines reach the end of the file", utts.last().endSec > 11.0)
        assertEquals("the saved prefix is kept as is", prefix.utterances, utts.take(prefix.utterances.size))
        utts.zipWithNext().forEach { (a, b) -> assertTrue("no duplicate or overlapping line: $a / $b", b.startSec >= a.endSec - 1e-6) }
    }

    /** A downloaded podcast / YouTube item: its kept source, in the item's own directory. */
    private fun downloadedItem(seconds: Double, title: String = "Episode 7"): SessionLibrary.Entry {
        val e = SessionLibrary.createDownloadEntry(ctx, title,
            SessionLibrary.PendingDownload(SessionLibrary.PendingDownload.PODCAST, "https://example.com/e7.mp3"))!!
        val f = testWav(File(e.dir, "download.mp3"), seconds)
        return SessionLibrary.downloadDone(e, f, seconds.toInt())!!
    }

    @Test fun aDownloadedItemIsProcessedIntoItselfNotANewEntry() = runBlocking {
        val item = downloadedItem(4.0)
        val host = FakePipelineHost(ctx, scope, durationSec = 4.0)
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(SessionLibrary.importSource(item)!!).toString()) }
        val task = withTimeout(20_000) {
            while (host.reader.readTasks.firstOrNull()?.final?.isCompleted != true) delay(20)
            host.reader.readTasks.single()
        }
        val e = SessionLibrary.list(ctx).single()
        assertEquals(item.id, e.id)
        assertEquals("the player follows the audio into the item", Uri.fromFile(e.wavFile).toString(),
            host.of<TranscriptEvent.RecordingSaved>().single().uri)
        task.result.complete(ReaderWorker.SummaryResult("Model title", "Summary"))
        withTimeout(20_000) { run.await() }!!
        val done = SessionLibrary.list(ctx).single()
        assertEquals(item.id, done.id)
        assertEquals("the episode title stays", "Episode 7", done.title)
        assertNull("decoded whole: the source is gone", SessionLibrary.importSource(done))
        assertFalse(done.sourceOnly)
    }

    /** The meeting an unread import was turned into has no recording.wav, only its source: "Process now" on its row
     *  runs in the foreground, into that same meeting, and the queue then has nothing left to do. */
    @Test fun aRequeuedUnreadImportStartedByHandStaysOneMeeting() = runBlocking {
        ProcessingQueue.clear(ctx)
        assertTrue(SupersedeRequeue.requeueUnread(ctx, Uri.fromFile(importCopy(4.0)).toString()))
        val item = SessionLibrary.list(ctx).single()
        assertTrue(item.sourceOnly)
        val host = FakePipelineHost(ctx, scope, durationSec = 4.0)
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(SessionLibrary.importSource(item)!!).toString()) }
        val task = withTimeout(20_000) {
            while (host.reader.readTasks.firstOrNull()?.final?.isCompleted != true) delay(20)
            host.reader.readTasks.single()
        }
        assertEquals("the audio is in it", listOf(item.id), SessionLibrary.list(ctx).map { it.id })
        assertTrue(SessionLibrary.list(ctx).single().wavFile.exists())
        assertEquals("queued once at most", listOf(item.id), ProcessingQueue.ids(ctx))
        task.result.complete(ReaderWorker.SummaryResult("T", "S"))
        assertTrue(withTimeout(20_000) { run.await() }!!.first.last().endSec > 3.0)
        assertEquals(listOf(item.id), SessionLibrary.list(ctx).map { it.id })
        ProcessingQueue.clear(ctx)
    }

    /** The one second an import must have to become a meeting does not count for one that already is: with less, it
     *  stayed "ready to process" after every run. */
    @Test fun aMeetingOfASecondOrLessStartedByHandIsProcessed() = runBlocking {
        ProcessingQueue.clear(ctx)
        val item = downloadedItem(0.8)
        val host = FakePipelineHost(ctx, scope, durationSec = 0.8)
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(SessionLibrary.importSource(item)!!).toString()) }
        withTimeout(20_000) { while (host.reader.readTasks.firstOrNull()?.final?.isCompleted != true && !run.isCompleted) delay(20) }
        host.reader.readTasks.firstOrNull()?.result?.complete(ReaderWorker.SummaryResult("T", "S"))
        withTimeout(20_000) { run.await() }
        val e = SessionLibrary.list(ctx).single()
        assertEquals(item.id, e.id)
        assertTrue("the audio is in it", e.wavFile.exists())
        assertNull("its source is done with", SessionLibrary.importSource(e))
        assertFalse(e.sourceOnly)
        ProcessingQueue.clear(ctx)
    }

    /** A meeting stopped in its first second, then a Stop while the queue is on another one: the end of that other
     *  decode must not turn the first second into the whole meeting. */
    @Test fun aStopOnTheQueueLeavesTheMeetingStoppedBeforeItAlone() = runBlocking {
        val audio = File(ctx.filesDir, "audio").apply { deleteRecursively(); mkdirs() }
        val item = downloadedItem(12.0)
        val host = FakePipelineHost(ctx, scope)   // the length of the source is not known
        host.decodeDelayMs = 300
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(SessionLibrary.importSource(item)!!).toString()) }
        withTimeout(20_000) { while (host.decoded.isEmpty()) delay(5) }
        delay(500)   // a block or two of 0.128 s
        assertNull(p.inFlight.bankOnStop())
        run.cancelAndJoin()
        val first = audio.listFiles()!!.single().length()
        assertTrue("some audio, a second at most: $first", first > 44 && first <= 32_044)

        val other = downloadedItem(4.0, "Episode 8")
        host.decodeDelayMs = 0
        withTimeout(20_000) {
            scope.async(RunGen(TranscriptionService.QUEUE_GEN)) {
                p.run(Uri.fromFile(SessionLibrary.importSource(other)!!).toString(), summarizeAfter = false)
            }.await()
        }
        assertTrue("the queue decoded the other one", other.wavFile.exists())
        assertNull(p.inFlight.bankOnStop())
        val kept = SessionLibrary.byId(ctx, item.id)!!
        assertTrue("still all to do", kept.sourceOnly)
        assertNotNull(SessionLibrary.importSource(kept))
    }

    @Test fun aStopWhileADownloadedItemDecodesKeepsItResumable() = runBlocking {
        val item = downloadedItem(12.0)
        val host = FakePipelineHost(ctx, scope, ScriptedEngine(blockDelayMs = 5), durationSec = 12.0)
        host.decodeDelayMs = 25
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(SessionLibrary.importSource(item)!!).toString()) }
        withTimeout(20_000) { while (p.inFlight.checkpoint == null || host.of<TranscriptEvent.UtteranceSnapshot>().size < 4) delay(10) }
        assertFalse("still decoding", p.inFlight.decoded)
        p.inFlight.bankOnStop()
        run.cancelAndJoin()
        val stopped = SessionLibrary.list(ctx).single()
        assertEquals(item.id, stopped.id)
        assertNotNull("the source stays for Resume", SessionLibrary.importSource(stopped))
        assertEquals("the row lists the episode's length", 12, stopped.durationSec)
        assertTrue(SessionLibrary.hasProgress(stopped))
        // Resume: the library row re-runs its recording.wav, which decodes the kept source to the end.
        val host2 = FakePipelineHost(ctx, scope, ScriptedEngine(), durationSec = 12.0)
        TranscriptionService.resumeRequested = true
        val run2 = scope.async(RunGen(4)) { ImportPipeline(host2).run(Uri.fromFile(stopped.wavFile).toString()) }
        val task = withTimeout(20_000) {
            while (host2.reader.readTasks.firstOrNull()?.final?.isCompleted != true) delay(20)
            host2.reader.readTasks.single()
        }
        task.result.complete(ReaderWorker.SummaryResult("T", "S"))
        withTimeout(20_000) { run2.await() }!!
        val done = SessionLibrary.list(ctx).single()
        assertEquals(item.id, done.id)
        assertEquals(12, done.durationSec)
        assertNull(SessionLibrary.importSource(done))
    }

    /** An import of 12 s, [end]ed before its first second is decoded: kept as a meeting to process, its file whole. */
    private fun anImportEndedAtOnce(end: suspend (ImportPipeline, kotlinx.coroutines.Deferred<*>) -> Unit) = runBlocking {
        val host = FakePipelineHost(ctx, scope, durationSec = 12.0)
        host.decodeDelayMs = 400
        val p = ImportPipeline(host)
        val src = importCopy(12.0)
        val bytes = src.length()
        studio.primeminutes.core.audio.ImportRecovery.markStarted(ctx, src, "talk.m4a")
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(src).toString()) }
        withTimeout(20_000) { while (host.decoded.isEmpty()) delay(5) }
        end(p, run)
        val e = SessionLibrary.list(ctx).single()
        assertTrue(e.sourceOnly)
        assertEquals(12, e.durationSec)
        assertEquals("listed under the name it was shared with", "talk.m4a", e.title)
        val kept = SessionLibrary.importSource(e)!!
        assertEquals(bytes, kept.length())
        assertEquals("the screen gets a file that exists", Uri.fromFile(kept).toString(),
            host.of<TranscriptEvent.RecordingSaved>().map { it.uri }.distinct().single())
        assertEquals("left to put back in the queue if a new import took its place", e.id, p.unfinished?.id)
        assertEquals("nothing left behind", emptyList<String>(), File(ctx.filesDir, "audio").list()?.toList().orEmpty())
        // Processed by hand, it stays the same meeting.
        val host2 = FakePipelineHost(ctx, scope, durationSec = 12.0)
        val run2 = scope.async(RunGen(4)) { ImportPipeline(host2).run(Uri.fromFile(kept).toString()) }
        withTimeout(20_000) { while (host2.reader.readTasks.firstOrNull()?.final?.isCompleted != true) delay(20) }
        host2.reader.readTasks.single().result.complete(ReaderWorker.SummaryResult("T", "S"))
        withTimeout(20_000) { run2.await() }!!
        assertEquals(e.id, SessionLibrary.list(ctx).single().id)
        assertTrue(e.wavFile.exists())
    }
    @Test fun anImportStoppedInItsFirstSecondIsKept() = anImportEndedAtOnce { p, run -> p.inFlight.bankOnStop(); run.cancelAndJoin() }
    @Test fun anImportReplacedInItsFirstSecondIsKept() = anImportEndedAtOnce { _, run -> run.cancelAndJoin() }

    /** No room for a library entry: the shared copy stays, and the next launch offers it again. */
    @Test fun anImportStoppedAtOnceThatTheLibraryCannotTakeIsStillOffered() = runBlocking {
        val host = FakePipelineHost(ctx, scope, durationSec = 12.0)
        host.decodeDelayMs = 400
        val p = ImportPipeline(host)
        val src = importCopy(12.0)
        studio.primeminutes.core.audio.ImportRecovery.markStarted(ctx, src, "talk.m4a")
        File(ctx.filesDir, "library").writeText("not a directory: no entry can be made")
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(src).toString()) }
        withTimeout(20_000) { while (host.decoded.isEmpty()) delay(5) }
        p.inFlight.bankOnStop(); run.cancelAndJoin()
        assertEquals(src to "talk.m4a", studio.primeminutes.core.audio.ImportRecovery.pending(ctx))
        studio.primeminutes.core.audio.ImportRecovery.clear(ctx)
    }

    /** What the next launch offers of a shared file of [seconds] whose run ended without Stop. */
    private fun offeredAfter(host: FakePipelineHost, seconds: Double = 4.0): Boolean = runBlocking {
        val src = importCopy(seconds)
        studio.primeminutes.core.audio.ImportRecovery.markStarted(ctx, src, "talk.m4a")
        val run = scope.async(RunGen(3)) { runCatching { ImportPipeline(host).run(Uri.fromFile(src).toString()) } }
        withTimeout(20_000) {
            while (!run.isCompleted) { host.reader.readTasks.toList().forEach { it.result.complete(ReaderWorker.SummaryResult("T", "S")) }; delay(20) }
            run.await()
        }
        val offered = studio.primeminutes.core.audio.ImportRecovery.pending(ctx)?.first == src
        studio.primeminutes.core.audio.ImportRecovery.clear(ctx); src.delete()
        offered
    }

    @Test fun anImportTranscribedToItsEndThatTheLibraryCannotTakeIsStillOffered() {
        SessionLibrary.beforeMeta = { throw java.io.IOException("No space left on device") }
        try { assertTrue(offeredAfter(FakePipelineHost(ctx, scope, durationSec = 4.0))) } finally { SessionLibrary.beforeMeta = {} }
        assertTrue(SessionLibrary.list(ctx).isEmpty())
    }

    @Test fun anImportWhoseEngineOrDiskFailedIsStillOffered() {
        assertTrue("engine", offeredAfter(FakePipelineHost(ctx, scope, durationSec = 4.0, nextEngine = { error("cannot load") })))
        val host = FakePipelineHost(ctx, scope, durationSec = 4.0)
        host.onDecode = { throw java.io.IOException("No space left on device") }
        assertTrue("disk", offeredAfter(host))
    }

    @Test fun anImportWithNothingToRecoverOrSavedIsNotOffered() {
        val host = FakePipelineHost(ctx, scope, durationSec = 4.0)
        host.onDecode = { throw studio.primeminutes.core.audio.UndecodableMediaException("not audio") }
        assertFalse("unreadable", offeredAfter(host))
        assertFalse("half a second", offeredAfter(FakePipelineHost(ctx, scope, durationSec = 0.5), seconds = 0.5))
        assertFalse("saved", offeredAfter(FakePipelineHost(ctx, scope, durationSec = 4.0)))
    }

    /** Loading the engine is blocking code: a Stop during it has already moved the import into the library. */
    @Test fun aStopWhileTheEngineLoadsDecodesNothing() = runBlocking {
        val loading = java.util.concurrent.CountDownLatch(1); val loaded = java.util.concurrent.CountDownLatch(1)
        val engine = ScriptedEngine()
        val host = FakePipelineHost(ctx, scope, durationSec = 4.0, nextEngine = { loading.countDown(); loaded.await(); engine })
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(importCopy(4.0)).toString()) }
        loading.await()
        p.inFlight.bankOnStop(); run.cancel(); loaded.countDown()
        withTimeout(20_000) { run.join() }
        assertTrue(engine.closed)
        assertTrue("${host.decoded}", host.decoded.isEmpty())
        assertTrue(SessionLibrary.list(ctx).single().sourceOnly)
        assertEquals(emptyList<String>(), File(ctx.filesDir, "audio").list()?.toList().orEmpty())
    }

    /** A file that is no audio leaves no meeting behind. */
    @Test fun anImportThatFailsToDecodeIsNotKept() = runBlocking {
        val host = FakePipelineHost(ctx, scope, durationSec = 0.0)
        val src = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "shared_${System.nanoTime()}").apply { writeBytes(ByteArray(10)) }
        host.onDecode = { throw java.io.IOException("not audio") }
        val run = scope.async(RunGen(3)) { runCatching { ImportPipeline(host).run(Uri.fromFile(src).toString()) } }
        assertTrue(withTimeout(20_000) { run.await() }.isFailure)
        assertTrue(SessionLibrary.list(ctx).isEmpty())
    }

    @Test fun aStopAfterTheDecodeKeepsNoSource() = runBlocking {
        val host = FakePipelineHost(ctx, scope, ScriptedEngine(blockDelayMs = 30), durationSec = 4.0)
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(importCopy(4.0)).toString()) }
        withTimeout(20_000) { while (!p.inFlight.decoded || p.inFlight.checkpoint == null) delay(10) }
        p.inFlight.bankOnStop()
        run.cancelAndJoin()
        val e = SessionLibrary.list(ctx).single()
        assertEquals(4, e.durationSec)
        assertNull(SessionLibrary.importSource(e))
    }

    /**
     * Field bug (Note10+, 2026-10-16): Stop on a long import — the decoder far ahead of the speech
     * engine, its channel full — logged "drained=false err=JobCancellationException", the run never
     * unwound (its finally never ran), and Stop on the Resume that followed lost what the Resume had
     * transcribed. Now the run unwinds, the audio is banked once, a repeated Stop banks nothing more,
     * the screen is told where the meeting went, and no 44-byte decoded_*.wav is left behind.
     */
    @Test fun aStopWhileTheDecoderWaitsUnwindsTheRunAndBanksOnce() = runBlocking {
        val host = FakePipelineHost(ctx, scope, ScriptedEngine(blockDelayMs = 40), durationSec = 60.0)
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(importCopy(60.0)).toString()) }
        withTimeout(20_000) { while (p.inFlight.checkpoint == null || host.of<TranscriptEvent.UtteranceSnapshot>().size < 3) delay(10) }
        assertFalse("the decoder is still at work", p.inFlight.decoded)
        p.inFlight.bankOnStop()
        p.inFlight.bankOnStop()   // the notification's Stop right after the screen's
        run.cancel()
        assertNotNull("the run unwinds (its finally runs) instead of hanging in the decoder's send",
            withTimeoutOrNull(10_000) { runCatching { run.await() }; true })
        val e = SessionLibrary.list(ctx).single()
        val banked = SessionLibrary.loadProgress(e)!!
        assertFalse(banked.asrComplete)
        assertTrue(banked.utterances.isNotEmpty())
        assertEquals("the screen follows the meeting to its entry", Uri.fromFile(e.wavFile).toString(),
            host.of<TranscriptEvent.RecordingSaved>().last().uri)
        assertEquals("nothing left in files/audio (the import copy went with the entry)", emptyList<String>(),
            File(ctx.filesDir, "audio").list()?.toList().orEmpty())
        assertEquals("the moved file's header counts all of its data", e.wavFile.length() - 44,
            java.nio.ByteBuffer.wrap(e.wavFile.readBytes(), 40, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong())
    }

    /** "A second Stop then loses the progress": Stop, Resume, Stop again — the Resume's lines are kept. */
    @Test fun aStopDuringAResumeBanksWhatTheResumeTranscribed() = runBlocking {
        val host = FakePipelineHost(ctx, scope, ScriptedEngine(blockDelayMs = 20), durationSec = 30.0)
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(importCopy(30.0)).toString()) }
        withTimeout(20_000) { while (p.inFlight.checkpoint == null || host.of<TranscriptEvent.UtteranceSnapshot>().size < 3) delay(10) }
        p.inFlight.bankOnStop()
        run.cancel(); withTimeout(10_000) { runCatching { run.await() } }
        val e = SessionLibrary.list(ctx).single()
        val first = SessionLibrary.loadProgress(e)!!

        TranscriptionService.resumeRequested = true
        val run2 = scope.async(RunGen(4)) { p.run(Uri.fromFile(e.wavFile).toString()) }
        withTimeout(20_000) {
            while ((p.inFlight.checkpoint?.progress?.asrDoneSec ?: 0.0) < first.asrDoneSec + 3) delay(10)
        }
        p.inFlight.bankOnStop()   // banked by the stop handler itself, whatever the run does next
        val banked = SessionLibrary.loadProgress(e)!!
        assertTrue("the Resume's own lines are banked (${banked.asrDoneSec} > ${first.asrDoneSec})", banked.asrDoneSec > first.asrDoneSec + 2)
        assertEquals("the lines saved before stay as they were", first.utterances, banked.utterances.take(first.utterances.size))
        run2.cancel(); withTimeout(10_000) { runCatching { run2.await() } }
        assertEquals(1, SessionLibrary.list(ctx).size)
        assertTrue(SessionLibrary.loadProgress(e)!!.asrDoneSec >= banked.asrDoneSec)
    }

    /** Stop while the summary is being written: the complete transcript stays complete. */
    @Test fun aStopWhileReadingKeepsTheCompleteTranscript() = runBlocking {
        val host = FakePipelineHost(ctx, scope, durationSec = 3.0)
        val p = ImportPipeline(host)
        val run = scope.async(RunGen(3)) { p.run(Uri.fromFile(workWav(3.0)).toString()) }
        withTimeout(20_000) {
            while (host.reader.readTasks.firstOrNull()?.final?.isCompleted != true) delay(20)
        }
        val e = SessionLibrary.list(ctx).single()
        p.inFlight.bankOnStop()
        assertTrue("not overwritten by the ASR phase's last checkpoint", SessionLibrary.loadProgress(e)!!.asrComplete)
        run.cancel(); withTimeout(10_000) { runCatching { run.await() } }
        assertTrue(SessionLibrary.loadProgress(e)!!.asrComplete)
    }
}
