package studio.primeminutes.core.library

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** A meeting deleted while the queue decodes it stays deleted; undecodable media is marked for good. */
@RunWith(RobolectricTestRunner::class)
class DeletedImportAndCorruptTest {
    private lateinit var ctx: Context
    private val ep = SessionLibrary.PendingDownload(SessionLibrary.PendingDownload.PODCAST, "https://example.com/ep1.mp3")

    @Before fun setUp() { ctx = ApplicationProvider.getApplicationContext(); SessionLibrary.root(ctx).deleteRecursively() }
    @After fun tearDown() { SessionLibrary.root(ctx).deleteRecursively() }

    private fun waitingImport(): SessionLibrary.Entry {
        val e = SessionLibrary.createDownloadEntry(ctx, "Ep", ep)!!
        val file = File(e.dir, "download.mp3").apply { writeBytes(ByteArray(1000)) }
        return SessionLibrary.downloadDone(e, file, 60)!!
    }

    private fun decoded() = File(ctx.filesDir, "decoded.wav").apply { writeBytes(ByteArray(32_044)) }

    @Test fun promotingIntoADeletedEntryDoesNotRecreateIt() {
        val e = waitingImport()
        SessionLibrary.discard(ctx, e.wavFile)
        val wav = decoded()
        assertNull(SessionLibrary.promoteInto(e, wav, 1, decodedAll = true))
        assertFalse(e.dir.exists())
        assertFalse(wav.exists())
        assertTrue(SessionLibrary.list(ctx).isEmpty())
    }

    @Test fun completingTheAudioOfADeletedEntryDoesNotRecreateIt() {
        val e = waitingImport()
        SessionLibrary.discard(ctx, e.wavFile)
        assertNull(SessionLibrary.replaceImportAudio(e, decoded()))
        assertFalse(e.dir.exists())
    }

    @Test fun anUndecodableSourceMarksItsEntryForGood() {
        val e = waitingImport()
        assertFalse("one failure can be a busy codec", SessionLibrary.markCorrupt(ctx, SessionLibrary.importSource(e)!!))
        assertFalse(SessionLibrary.list(ctx).single().corrupt)
        assertTrue(SessionLibrary.markCorrupt(ctx, SessionLibrary.importSource(e)!!))
        val back = SessionLibrary.list(ctx).single()
        assertTrue(back.corrupt)
        assertEquals("the source is kept, for export", 1000L, SessionLibrary.importSource(back)!!.length())
    }

    @Test fun tryAgainClearsTheMarkAndOneMoreFailureRestoresIt() {
        val source = SessionLibrary.importSource(waitingImport())!!
        repeat(2) { SessionLibrary.markCorrupt(ctx, source) }
        assertTrue(SessionLibrary.clearCorrupt(SessionLibrary.list(ctx).single()))
        assertFalse(SessionLibrary.list(ctx).single().corrupt)
        assertTrue(SessionLibrary.markCorrupt(ctx, source))
    }

    @Test fun aFileOutsideTheLibraryIsNotMarked() {
        assertFalse(SessionLibrary.markCorrupt(ctx, decoded()))
    }
}
