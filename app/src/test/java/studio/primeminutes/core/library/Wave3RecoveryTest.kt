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
        val recovered = RecordingRecovery.pending(ctx)!!
        val entry = SessionLibrary.promoteRecording(ctx, recovered, RecordingRecovery.seconds(recovered))!!
        assertEquals(listOf(1.5), Bookmarks.of(entry.dir))
        assertEquals(1798159214996L, entry.captureStart)
        assertEquals(Provenance.RECORDING, entry.source?.kind)
        RecordingRecovery.clear(ctx)
    }
}
