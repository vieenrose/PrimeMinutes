package studio.primeminutes.core.library

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.audio.ImportRecovery
import studio.primeminutes.core.audio.RecordingRecovery
import studio.primeminutes.core.audio.WavIo
import java.io.File

@RunWith(RobolectricTestRunner::class)
class Wave3RecoveryTest {
    private lateinit var ctx: Context

    @Before fun setUp() { ctx = ApplicationProvider.getApplicationContext(); SessionLibrary.root(ctx).deleteRecursively() }
    @After fun tearDown() { ImportRecovery.clear(ctx); SessionLibrary.root(ctx).deleteRecursively() }

    private fun file(name: String) = File(ctx.filesDir, name).apply { writeText("x") }

    @Test fun discardingAnOldImportKeepsTheNewOnesMarker() {
        val a = file("a.m4a"); val b = file("b.m4a")
        ImportRecovery.markStarted(ctx, b, "B")
        ImportRecovery.discard(ctx, a)
        assertFalse(a.exists())
        assertEquals(b.absolutePath, ImportRecovery.keptPath(ctx))
        ImportRecovery.discard(ctx, b)
        assertFalse(b.exists())
        assertTrue(ImportRecovery.keptPath(ctx) == null)
    }

    @Test fun aGoodDecodeForgetsAnEarlierFailure() {
        val dir = File(SessionLibrary.root(ctx), "m1").apply { mkdirs() }
        assertFalse(SessionLibrary.decodeStrike(dir))
        SessionLibrary.clearDecodeStrike(ctx, File(dir, "download.mp3"))
        assertFalse("the next failure is a first one again", SessionLibrary.decodeStrike(dir))
    }

    @Test fun marksFollowTheCaptureIntoItsMeeting() {
        val wav = file("capture.wav")
        Bookmarks.save(Bookmarks.sidecar(wav), listOf(4.0, 9.5))
        val dir = File(SessionLibrary.root(ctx), "m2").apply { mkdirs() }
        Bookmarks.moveInto(wav, dir)
        assertEquals(listOf(4.0, 9.5), Bookmarks.of(dir))
        assertFalse(Bookmarks.sidecar(wav).exists())
    }

    @Test fun theColdStartSweepKeepsTheMarksOfACaptureAKillInterrupted() {
        val audio = File(ctx.filesDir, "audio").apply { mkdirs() }
        val wav = File(audio, "recording_1798159214996.wav").apply { writeBytes(ByteArray(WavIo.HEADER + WavIo.SAMPLE_RATE * 6)) }
        Bookmarks.save(Bookmarks.sidecar(wav), listOf(1.5))
        val stale = File(audio, "recording_1.bookmarks").apply { writeText("[1.0]") }
        RecordingRecovery.markStarted(ctx, wav)

        studio.primeminutes.reclaimAudioTemps(ctx)

        assertFalse("marks without a capture to recover go", stale.exists())
        val recovered = RecordingRecovery.pending(ctx).single()
        val entry = SessionLibrary.promoteRecording(ctx, recovered, RecordingRecovery.seconds(recovered))!!
        assertEquals(listOf(1.5), Bookmarks.of(entry.dir))
        assertEquals(1798159214996L, entry.captureStart)
        assertEquals(Provenance.RECORDING, entry.source?.kind)
        RecordingRecovery.clear(ctx, wav)
    }

    /** A capture of [seconds] that a kill interrupted, with a mark at 1.5 s. */
    private fun interrupted(seconds: Double, startedAt: Long = 1798159214996L): File {
        val wav = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "recording_$startedAt.wav")
            .apply { writeBytes(ByteArray(WavIo.HEADER + (WavIo.SAMPLE_RATE * 2 * seconds).toInt())) }
        Bookmarks.save(Bookmarks.sidecar(wav), listOf(1.5))
        RecordingRecovery.markStarted(ctx, wav)
        return wav
    }

    @Test fun aFullDiskLeavesTheInterruptedRecordingWhereItWasForAnotherTry() {
        val wav = interrupted(3.0)
        val size = wav.length()
        SessionLibrary.beforeMeta = { throw java.io.IOException("No space left on device") }
        try { assertEquals(null, RecordingRecovery.intoLibrary(ctx, RecordingRecovery.pending(ctx).single())) }
        finally { SessionLibrary.beforeMeta = {} }
        assertEquals(size, wav.length())
        assertEquals(listOf(1.5), Bookmarks.load(Bookmarks.sidecar(wav)))
        assertEquals("no half entry", emptyList<String>(), SessionLibrary.root(ctx).list()!!.toList())
        assertEquals("the next launch still offers it", listOf(wav), RecordingRecovery.pending(ctx))

        val entry = RecordingRecovery.intoLibrary(ctx, wav)!!
        assertEquals(listOf(1.5), Bookmarks.of(entry.dir))
        assertTrue(entry.id in ProcessingQueue.ids(ctx))
        assertEquals(emptyList<File>(), RecordingRecovery.pending(ctx))
        ProcessingQueue.clear(ctx)
    }

    /** A full disk kept the first capture out of the library, then another one was started ("Split & next"). */
    @Test fun aSecondCaptureDoesNotReplaceTheFirstOneInTheRecovery() {
        val first = interrupted(3.0)
        val second = interrupted(4.0, startedAt = 1798159314996L)
        studio.primeminutes.reclaimAudioTemps(ctx)
        assertEquals(listOf(first, second), RecordingRecovery.pending(ctx))
        assertTrue(Bookmarks.sidecar(first).exists() && Bookmarks.sidecar(second).exists())
        // The second one is saved: the first is still on offer.
        RecordingRecovery.intoLibrary(ctx, second)!!
        assertEquals(listOf(first), RecordingRecovery.pending(ctx))
        RecordingRecovery.intoLibrary(ctx, first)!!
        assertEquals(emptyList<File>(), RecordingRecovery.pending(ctx))
        assertFalse(File(ctx.filesDir, "recording.inprogress").exists())
        assertEquals(2, SessionLibrary.list(ctx).size)
        ProcessingQueue.clear(ctx)
    }

    /** What 0.60.3 left (one path, no line break), and a line the full disk cut short. */
    @Test fun theMarkerOfAnEarlierVersionAndAHalfWrittenLineAreRead() {
        val first = interrupted(3.0)
        File(ctx.filesDir, "recording.inprogress").writeText(first.absolutePath)
        val second = interrupted(4.0, startedAt = 1798159314996L)
        assertEquals(listOf(first, second), RecordingRecovery.pending(ctx))
        File(ctx.filesDir, "recording.inprogress").writeText(first.absolutePath + "\n" + second.absolutePath.dropLast(9))
        RecordingRecovery.markStarted(ctx, second)
        assertEquals(listOf(first, second), RecordingRecovery.pending(ctx))
        RecordingRecovery.clear(ctx, first); RecordingRecovery.clear(ctx, second)
    }

    @Test fun aCaptureTooShortToRecoverLeavesNoMarksBehind() {
        val wav = interrupted(0.5)
        assertEquals(emptyList<File>(), RecordingRecovery.pending(ctx))
        assertFalse(wav.exists())
        assertFalse(Bookmarks.sidecar(wav).exists())
    }

    @Test fun aRecoveredRecordingIsListedWhenItWasRecorded() {
        val at = System.currentTimeMillis() - 3 * 3_600_000L
        val wav = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "recording_$at.wav")
            .apply { writeBytes(ByteArray(WavIo.HEADER + WavIo.SAMPLE_RATE * 6)) }
        val later = SessionLibrary.promoteRecording(ctx, file("decoded_1.wav"), 60)!!
        val e = SessionLibrary.promoteRecording(ctx, wav, 3)!!
        assertEquals(at, e.createdAt)
        assertEquals(at, e.captureStart)
        assertEquals("below what was recorded since", listOf(later.id, e.id), SessionLibrary.list(ctx).map { it.id })
    }

    /** The clock was set back after the capture began: its file name is in the future, and no date of it is. */
    @Test fun aRecoveredRecordingIsNeverDatedInTheFuture() {
        val at = System.currentTimeMillis() + 3 * 3_600_000L
        val e = SessionLibrary.promoteRecording(ctx, file("recording_$at.wav"), 60)!!
        val now = System.currentTimeMillis()
        assertTrue(e.createdAt <= now)
        assertTrue("${e.captureStart}", e.captureStart!! in (now - 70_000)..(now - 60_000))
    }

    /** Saved is saved: a home-screen list that cannot be written must not make the caller believe it was not. */
    @Test fun aFailureAfterTheSaveDoesNotDenyTheEntry() {
        val prefs = ctx.getSharedPreferences("primeminutes_recents", Context.MODE_PRIVATE)
        prefs.edit().putInt("list", 1).commit()   // not the text it should be: reading it throws
        try {
            val e = SessionLibrary.promoteRecording(ctx, file("decoded_9.wav"), 60)
            assertEquals(listOf(e?.id), SessionLibrary.list(ctx).map { it.id })
        } finally { prefs.edit().clear().commit() }
    }

    /** A recording saved as it stops keeps its save time, as before. */
    @Test fun aRecordingSavedAsItStopsIsListedAtItsSave() {
        val at = System.currentTimeMillis() - 3_600_000L
        val wav = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "recording_$at.wav").apply { writeText("x") }
        val e = SessionLibrary.promoteRecording(ctx, wav, 3600, captureStart = at)!!
        assertTrue(e.createdAt > at)
        assertEquals(at, e.captureStart)
    }

    /** What keeps the "interrupted before it finished" offer up. */
    @Test fun aMeetingIsInterruptedOnlyUntilItIsFinishedQueuedOrDeleted() {
        fun cut(n: String) = SessionLibrary.promoteRecording(ctx, file("decoded_$n.wav"), 60)!!
            .also { SessionLibrary.saveProgress(it, SessionLibrary.Progress("fp", emptyList(), 0.0, false, "")) }
        val (finished, queued, deleted) = listOf(cut("1"), cut("2"), cut("3"))
        for (e in listOf(finished, queued, deleted)) assertTrue(SessionLibrary.interrupted(ctx, e.id))
        SessionLibrary.clearProgress(finished)
        ProcessingQueue.enqueue(ctx, listOf(queued.id))
        deleted.dir.deleteRecursively()
        for (e in listOf(finished, queued, deleted)) assertFalse(SessionLibrary.interrupted(ctx, e.id))
        ProcessingQueue.clear(ctx)
    }

    @Test fun aFullDiskLeavesAnImportWhereItWas() {
        val src = file("shared_1")
        SessionLibrary.beforeMeta = { throw java.io.IOException("No space left on device") }
        try { assertEquals(null, SessionLibrary.promoteImport(ctx, src, null)) } finally { SessionLibrary.beforeMeta = {} }
        assertEquals("x", src.readText())
        assertEquals(emptyList<String>(), SessionLibrary.root(ctx).list()!!.toList())
    }
}
