package studio.primeminutes.core.session

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.events.TranscriptEvent
import java.io.File

/** [SessionAutosave] goes through the finite-second guard on both save and load: a corrupt
 *  autosave (`"NaN"`/`"Infinity"`/negative/oversized times) is discarded, never restored. */
@RunWith(RobolectricTestRunner::class)
class SessionAutosaveGuardTest {
    private lateinit var ctx: Context
    private val file: File get() = File(ctx.filesDir, "session_autosave.json")

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        SessionAutosave.clear(ctx)
    }

    private fun snapshot(utts: List<TranscriptEvent.Utterance>) = SessionAutosave.Snapshot(
        audioUri = Uri.parse("file:///tmp/meeting.wav"),
        title = "t", summary = null, actionItems = null,
        utterances = utts, speakerNames = emptyMap(), asrModelId = null, llmModelId = null,
    )

    private fun utt(start: Double, end: Double) = TranscriptEvent.Utterance(0, "hello", start, end, 0)

    @Test fun finiteSnapshotRoundTrips() {
        SessionAutosave.save(ctx, snapshot(listOf(utt(1.5, 2.25))))
        val back = SessionAutosave.load(ctx)
        assertNotNull(back)
        assertEquals(1.5, back!!.utterances.single().startSec, 0.0)
        assertEquals(2.25, back.utterances.single().endSec, 0.0)
    }

    @Test fun saveRejectsOutOfRangeTimestamps() {
        SessionAutosave.save(ctx, snapshot(listOf(utt(Double.NaN, 2.25))))
        assertNull("nothing persisted for a NaN start", SessionAutosave.load(ctx))
        SessionAutosave.save(ctx, snapshot(listOf(utt(1.5, Double.POSITIVE_INFINITY))))
        assertNull("nothing persisted for an infinite end", SessionAutosave.load(ctx))
        SessionAutosave.save(ctx, snapshot(listOf(utt(-1.0, 2.25))))
        assertNull("nothing persisted for a negative start", SessionAutosave.load(ctx))
        SessionAutosave.save(ctx, snapshot(listOf(utt(1.5, 1e300))))
        assertNull("nothing persisted for an oversized end", SessionAutosave.load(ctx))
    }

    @Test fun loadDiscardsCorruptSnapshotAndClearsIt() {
        file.writeText(
            """{"audioUri":"file:///tmp/meeting.wav","utterances":[{"index":0,"text":"x","startSec":"NaN","endSec":2.0}]}"""
        )
        assertNull(SessionAutosave.load(ctx))
        assertTrue("corrupt autosave cleared so it cannot fail every launch", !file.exists())
    }

    @Test fun loadDiscardsNegativeSnapshot() {
        file.writeText(
            """{"audioUri":"file:///tmp/meeting.wav","utterances":[{"index":0,"text":"x","startSec":-5.0,"endSec":2.0}]}"""
        )
        assertNull(SessionAutosave.load(ctx))
        assertTrue(!file.exists())
    }
}
