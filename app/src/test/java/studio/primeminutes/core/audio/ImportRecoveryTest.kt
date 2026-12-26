package studio.primeminutes.core.audio

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ImportRecoveryTest {
    private val ctx: Context by lazy { RuntimeEnvironment.getApplication() }
    private val made = ArrayList<File>()
    private fun file(bytes: ByteArray) = File(ctx.cacheDir, "shared_${made.size}").apply { writeBytes(bytes); made += this }

    @After fun clean() { ImportRecovery.clear(ctx); made.forEach { it.delete() } }

    @Test fun theSameFileImportedAgainIsRecognised() {
        val audio = ByteArray(200_000) { (it * 31).toByte() }
        val first = file(audio)
        assertTrue(ImportRecovery.sameFile(first, file(audio)))
        assertFalse("one byte differs, at the end", ImportRecovery.sameFile(first, file(audio.copyOf().also { it[199_999]++ })))
        assertFalse("shorter", ImportRecovery.sameFile(first, file(audio.copyOf(199_999))))
        assertFalse("its copy is gone", ImportRecovery.sameFile(File(ctx.cacheDir, "none"), first))
    }

    @Test fun aRunClearsItsOwnMarkerOnly() {
        val mine = file(ByteArray(10)); val newer = file(ByteArray(10))
        ImportRecovery.markStarted(ctx, newer, "newer.m4a")
        ImportRecovery.clearOwn(ctx, mine)
        assertEquals(newer.absolutePath, ImportRecovery.keptPath(ctx))
        ImportRecovery.clearOwn(ctx, newer)
        assertNull(ImportRecovery.keptPath(ctx))
    }
}
