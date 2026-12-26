package studio.primeminutes.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.audio.ImportRecovery
import studio.primeminutes.core.audio.WavIo
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.SessionLibrary
import java.io.File

/** The stop handler's view of an import: banked once, at its on-disk length, with its checkpoint. */
@RunWith(RobolectricTestRunner::class)
class InFlightImportTest {
    private lateinit var ctx: Context
    private val promoted = ArrayList<Pair<File, Int>>()
    private lateinit var state: InFlightImport

    @Before fun setUp() {
        ctx = stringlessContext(ApplicationProvider.getApplicationContext())
        SessionLibrary.root(ctx).deleteRecursively()
        state = InFlightImport { wav, sec -> promoted += wav to sec; SessionLibrary.promoteRecording(ctx, wav, sec) }
    }
    @After fun tearDown() { SessionLibrary.root(ctx).deleteRecursively() }

    /** A work WAV the decoder is still writing: placeholder header, [seconds] of PCM. */
    private fun growing(seconds: Int) = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "decoded_${System.nanoTime()}.wav")
        .apply { writeBytes(ByteArray(WavIo.HEADER + seconds * WavIo.SAMPLE_RATE * 2)) }

    @Test fun nothingInFlightOrTooShortSavesNothing() {
        assertNull(state.save("stop"))
        state.begin(growing(1), 60)            // ≤ 1 s of audio: not worth an entry
        assertNull(state.save("stop"))
        assertTrue(promoted.isEmpty())
    }

    /** Into a meeting of the library, a whole source counts however short; a prefix or an empty decode does not. */
    @Test fun aShortSourceIsSavedIntoItsMeetingOnceWhole() {
        val src = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "shared_${System.nanoTime()}").apply { writeBytes(ByteArray(1000)) }
        val item = SessionLibrary.promoteImport(ctx, src, "M")!!
        state = InFlightImport { _, _ -> null }
        state.begin(growing(1), 1, null, item)
        assertNull("not decoded to its end", state.save("stop"))
        assertTrue(SessionLibrary.importSource(item) != null)
        state.decodedToEnd(state.wav!!)
        assertEquals(item.id, state.save("pipeline")!!.id)
        assertTrue(item.wavFile.exists())
    }

    /** A first second of a long meeting, stopped: [then] happens, and it must still not replace the meeting's source. */
    private fun aFirstSecondNeverReplacesTheSource(probed: Int = 3600, then: (File) -> Unit) {
        val src = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "shared_${System.nanoTime()}").apply { writeBytes(ByteArray(1000)) }
        val item = SessionLibrary.promoteImport(ctx, src, "M")!!
        val wav = growing(1)
        state.begin(wav, probed, null, item)
        assertNull(state.save("stop"))
        then(wav)
        assertNull(state.bankOnStop())
        assertTrue(!item.wavFile.exists()); assertEquals(1000L, SessionLibrary.importSource(item)!!.length())
    }
    @Test fun theEndOfAnotherDecodeDoesNotCountForAStoppedImport() =
        aFirstSecondNeverReplacesTheSource(probed = 0) { state.decodedToEnd(growing(5)) }
    @Test fun aSourceThatEndsLongBeforeItsLengthIsKept() = aFirstSecondNeverReplacesTheSource { state.decodedToEnd(it) }
    @Test fun nothingOfAnImportIsLeftOnceItsAsrIsOver() = aFirstSecondNeverReplacesTheSource {
        state.decodedToEnd(it)
        state.endAsr {}
        assertNull(state.wav); assertNull(state.into); assertNull(state.source); assertTrue(!state.decoded)
    }

    @Test fun bankedOnceAtWhatIsOnDisk() {
        val wav = growing(3)
        state.begin(wav, 600)                  // the source is 10 min, 3 s were decoded
        val e = state.save("stop")!!
        assertEquals(3, promoted.single().second)
        assertTrue("header finalized", WavIo.isCanonical16kMono(e.wavFile))
        assertSame(e, state.savedEntry)
        assertNull(state.wav)
        assertNull("the pipeline's own save is a no-op now", state.save("pipeline"))
        assertEquals(1, SessionLibrary.list(ctx).size)
    }

    @Test fun aNewImportRearmsTheOneShot() {
        state.begin(growing(2), 0)
        state.save("pipeline")!!
        state.begin(growing(4), 0)
        assertEquals(4, state.save("pipeline")!!.durationSec)
    }

    @Test fun stopBanksTheCheckpointNextToTheAudio() {
        state.begin(growing(3), 0)
        val keep = listOf(TranscriptEvent.Utterance(0, "hello", 0.0, 1.0, 0))
        state.checkpoint = InFlightImport.Checkpoint(SessionLibrary.Progress("fp", keep, 1.0, false, ""))
        state.bankOnStop()
        val e = SessionLibrary.list(ctx).single()
        val p = SessionLibrary.loadProgress(e)!!
        assertEquals(keep, p.utterances)
        assertNull(state.checkpoint)
    }

    @Test fun bankedSecondsTrustsTheSmallerLength() {
        val wav = growing(5)
        assertEquals(5, InFlightImport.bankedSeconds(wav, 0))
        assertEquals(5, InFlightImport.bankedSeconds(wav, 90))
        assertEquals(4, InFlightImport.bankedSeconds(wav, 4))
    }

    @Test fun aStopMidDecodeKeepsTheSourceWithTheEntry() {
        val src = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "shared_${System.nanoTime()}").apply { writeBytes(ByteArray(1000)) }
        state.begin(growing(3), 600, src)
        val e = state.save("stop")!!
        assertEquals(1000L, SessionLibrary.importSource(e)!!.length())
        assertTrue(!src.exists())
        assertNull(state.source)
    }

    /** Stopped mid-decode, the entry keeps the whole source for Resume: the library row shows the meeting's
     *  length (7:38), not the decoded prefix (it read 5:35 on the Note10+ until the resumed run finished). */
    @Test fun aStopMidDecodeShowsTheSourceLength() {
        val src = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "shared_${System.nanoTime()}").apply { writeBytes(ByteArray(1000)) }
        state.begin(growing(3), 458, src)
        val e = state.save("stop")!!
        assertEquals(458, e.durationSec)
        assertEquals(458, SessionLibrary.byId(ctx, e.id)!!.durationSec)
        assertEquals("the WAV still holds only the prefix", 3, InFlightImport.bankedSeconds(e.wavFile, 0))
    }

    @Test fun aSourceThatCannotBeKeptLeavesTheBankedLength() {
        val failing = InFlightImport(keepSource = { _, _ -> false }) { wav, sec -> SessionLibrary.promoteRecording(ctx, wav, sec) }
        val src = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "shared_${System.nanoTime()}").apply { writeBytes(ByteArray(1000)) }
        failing.begin(growing(3), 458, src)
        assertEquals(3, failing.save("stop")!!.durationSec)
    }

    /** Stop banks a fully decoded import; the app is killed before the run unwinds: the next launch has nothing to finish. */
    @Test fun aKillRightAfterABankedStopLeavesNoImportToFinish() {
        val src = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "shared_${System.nanoTime()}").apply { writeBytes(ByteArray(1000)) }
        ImportRecovery.markStarted(ctx, src, "talk.m4a")
        state.begin(growing(3), 3, src)
        state.decoded = true
        assertTrue(state.bankOnStop() != null)
        assertNull(ImportRecovery.pending(ctx))
    }

    @Test fun aFullyDecodedImportKeepsNoSource() {
        val src = File(File(ctx.filesDir, "audio").apply { mkdirs() }, "shared_${System.nanoTime()}").apply { writeBytes(ByteArray(1000)) }
        state.begin(growing(3), 3, src)
        state.decoded = true
        val e = state.save("pipeline")!!
        assertNull(SessionLibrary.importSource(e))
        assertTrue("nothing left to import a second time", !src.exists())
    }
}
