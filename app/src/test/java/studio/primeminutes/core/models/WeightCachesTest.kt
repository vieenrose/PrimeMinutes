package studio.primeminutes.core.models

import android.content.Context
import android.os.StatFs
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowStatFs
import studio.primeminutes.BuildConfig
import java.io.File
import java.io.RandomAccessFile

/** A weight cache of another LiteRT version is never opened and does not stay on the phone; nothing else is deleted. */
@RunWith(RobolectricTestRunner::class)
class WeightCachesTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val root = File(app.cacheDir, "weight-caches")
    private val models = File(root, "models")
    private val here = BuildConfig.LITERT_VERSION
    private val rc2 = LlmRegistry.byId(LlmRegistry.RC2_ID)

    @Before fun setUp() { root.deleteRecursively(); models.mkdirs() }
    @After fun tearDown() {
        root.deleteRecursively(); File(app.filesDir, "models").deleteRecursively(); ShadowStatFs.reset()
    }

    private fun put(rel: String, base: File = models) = File(base, rel).apply { parentFile?.mkdirs(); writeText("12345") }
    private fun left() = models.walkTopDown().filter { it.isFile }.map { it.relativeTo(models).path }.toSortedSet()

    @Test fun theNamesCarryTheLiteRtVersion() {
        assertEquals("weights.litert-$here.xnnpack_cache", ModelManager.WEIGHT_CACHE)
        assertEquals("a.tflite.litert-$here.wcache", WeightCaches.beside("a.tflite"))
        assertTrue(Regex("""\d+\.\d+\.\d+""").matches(here))
    }

    /** An upgrade finds unversioned or older names, a rollback newer ones: both go, finished or not. */
    @Test fun theCachesOfTheOtherVersionsAreDeletedInBothDirections() {
        val llm = rc2.dirName
        for (other in listOf("", ".litert-2.4.2", ".litert-99.0.0", ".litert-$here-rc1", ".litert-${here}1")) for (tmp in listOf("", ".tmp")) {
            put("$llm/weights$other.xnnpack_cache$tmp")
            put("nemo/xasr/x_q8.tflite$other.wcache$tmp")
            put("nemo/sortformer-f380/s.tflite$other.wcache$tmp")
        }
        assertEquals(30 * 5L, WeightCaches.sweepStale(models))
        assertEquals(emptySet<String>(), left())
        assertEquals(0L, WeightCaches.sweepStale(models))
    }

    @Test fun nothingElseIsDeleted() {
        val llm = rc2.dirName
        val kept = listOf(
            // This version's, and the one it may be building.
            "$llm/${WeightCaches.LLM}", "$llm/${WeightCaches.LLM}.tmp",
            "nemo/s.tflite.litert-$here.wcache", "nemo/s.tflite.litert-$here.wcache.tmp",
            // Models, their marks, a download under way, and names that only look like a cache.
            "nemo/s.tflite", "$llm/v2-rc2/main.tflite", "$llm/v2-rc2/main.tflite.ids", "$llm/.revision", "$llm/v2-rc2/main.tflite.part",
            "$llm/weights.bin", "$llm/my-weights.xnnpack_cache", "nemo/notes.wcache", "nemo/s.tflite.wcache.bak",
        )
        kept.forEach { put(it) }
        // Meetings and audio live outside the models folder: never visited, whatever their name.
        val outside = listOf("sessions/a.m4a", "library/weights.xnnpack_cache", "s.tflite.wcache").map { put(it, root) }
        assertEquals(0L, WeightCaches.sweepStale(models))
        assertEquals(kept.toSortedSet(), left())
        outside.forEach { assertTrue(it.path, it.exists()) }
    }

    @Test fun aMissingModelsFolderIsNotAnError() = assertEquals(0L, WeightCaches.sweepStale(File(root, "none")))

    @Test fun aGraphLeavesWithItsCachesOfEveryVersion() {
        listOf("d.tflite.wcache", "d.tflite.litert-2.4.2.wcache", "d.tflite.litert-$here.wcache", "d.tflite.litert-$here.wcache.tmp",
            "d.tflite.part", "dd.tflite.wcache").forEach { put(it) }
        WeightCaches.deleteBeside(models, "d.tflite")
        assertEquals(sortedSetOf("d.tflite.part", "dd.tflite.wcache"), left())
    }

    private fun seedGraph(mm: ModelManager, bytes: Long) = mm.llmFile(rc2).also { f ->
        f.parentFile!!.mkdirs(); RandomAccessFile(f, "rw").use { it.setLength(bytes) }
    }

    /** LiteRT aborts the process when the disk fills up under a cache: refused before, with the words of a download. */
    @Test fun aCacheIsNotBuiltWithoutTheRoomForIt() {
        val mm = ModelManager(app)
        seedGraph(mm, 1000L shl 20)
        val dir = mm.llmDir(rc2)
        fun free(mb: Int) = ShadowStatFs.registerStats(dir, 100_000 * 256, mb * 256, mb * 256)   // 4 kB blocks
        free(1200)
        assertThrows(ModelManager.InsufficientStorage::class.java) { mm.weightCache(rc2) }
        // What an interrupted build left is given back when the next one starts.
        val tmp = File(dir, ModelManager.WEIGHT_CACHE + ".tmp")
        RandomAccessFile(tmp, "rw").use { it.setLength(200L shl 20) }
        assertFalse(mm.weightCache(rc2).exists())
        tmp.delete()
        free(1400)
        assertFalse(mm.weightCache(rc2).exists())
        // Once it is there, a full phone still reads its meetings.
        free(0)
        File(dir, ModelManager.WEIGHT_CACHE).writeText("cache")
        assertTrue(mm.weightCache(rc2).exists())
    }
}
