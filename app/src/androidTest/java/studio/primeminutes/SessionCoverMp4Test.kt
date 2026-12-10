package studio.primeminutes

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.audio.Mp4Tags
import studio.primeminutes.core.session.PrimeMinutesSession
import java.io.File

/**
 * End-to-end check on a REAL .m4a session (mp4 container) built with the legacy `coverEnabled = true`
 * flag: the per-session identicon was removed (2026-09-30), so the exported file must carry NO cover
 * art, and the session must still reopen. A cover tagged onto such a file afterwards (what an
 * external player/tagger does) must still be readable through [Mp4Tags], i.e. the covr path is intact.
 */
@RunWith(AndroidJUnit4::class)
class SessionCoverMp4Test {

    @Test fun exportedM4aCarriesNoGeneratedCover() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val wav = File(ctx.cacheDir, "cover_src.wav").apply {
            writeBytes(InstrumentationRegistry.getInstrumentation().context.assets.open("en.wav").use { it.readBytes() })
        }
        val dir = File(ctx.cacheDir, "cover_build").apply { mkdirs() }

        val built = PrimeMinutesSession.buildSession(
            context = ctx, dir = dir, audioUri = Uri.fromFile(wav),
            utterances = emptyList(), speakerNames = emptyMap(),
            summary = "a short summary", actionItems = null,
            title = "識別圖測試 Session", notes = null, asrModelId = "asr", asrBackend = "x-asr", llmModelId = "llm",
            coverEnabled = true, fileName = "session.m4a", format = PrimeMinutesSession.Format.M4A,
        )
        assertTrue("session built", built != null)

        assertNull("no generated cover in the exported .m4a", Mp4Tags.readCover(built!!.file))
        assertNull("no generated cover on reopen", PrimeMinutesSession.open(ctx, Uri.fromFile(built.file)).coverJpeg)

        // The covr atom itself still works on this container: an externally added cover reads back exactly.
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16, 1, 2, 3, 4, 5)
        val tagged = File(dir, "tagged.m4a")
        assertTrue("tag write succeeds", Mp4Tags.write(built.file, tagged, primeminutes = null, title = "t", description = null, coverJpeg = jpeg, lyrics = null))
        assertArrayEquals("explicit cover round-trips", jpeg, Mp4Tags.readCover(tagged))
        Unit
    }
}
