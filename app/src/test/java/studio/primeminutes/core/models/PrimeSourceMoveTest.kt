package studio.primeminutes.core.models

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowStatFs
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Collections
import kotlin.concurrent.thread

/**
 * Prime6 v2 is downloaded from its own repo now. A phone that has it, or part of it, from the first address must not
 * download it again, lose its weight cache or lose its partial file.
 */
@RunWith(RobolectricTestRunner::class)
class PrimeSourceMoveTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val models = ModelManager(app)
    private val rc2 = LlmRegistry.byId(LlmRegistry.RC2_ID)
    private val dir = models.llmDir(rc2)
    /** What app versions up to 0.62.0 wrote on the phone: literals, so the registry cannot change them unnoticed. */
    private val oldStamp = "https://huggingface.co/Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT/resolve/69436ad573f2ac386afe648ab8ee1032c179c588"
    private val oldFiles = mapOf(
        "v2-rc2/auxiliary.tflite" to (2_792_660L to "a38e79f2ccf8ce4bea6488192e83ac51ef03f3b30c7d7d8b3ad1346bb26f20c2"),
        "v2-rc2/embedder_quantized.tflite" to (348_137_600L to "ea2311b93a48e405e1fc1f130bfb48f86cc86af11816339da7e7d0271dc33f64"),
        "v2-rc2/per_layer_embedder_quantized.tflite" to (1_421_880_640L to "22d61d92b9f8dd2e7a2340130bdf06390bc6d477d79205b284fa1d4cee521ccd"),
        "v2-rc2/optC_phaseB_opd80_main.tflite" to (1_896_874_508L to "e2e6ae621017bc0e452fbbd1468087eeeb2b681de213f758e230d5c810b9d739"),
        "v2-rc2/optC_phaseB_opd80_main.tflite.ids" to (126_944L to "e8c6a7998b85b5224a38760459ef9cb23edab64297df9fdbb0803c28e0c5b340"),
        "v2-rc2/tokenizer.spiece" to (4_689_013L to "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"),
    )
    private var server: Server? = null

    @Before fun setUp() {
        dir.deleteRecursively(); dir.mkdirs()
        ShadowStatFs.registerStats(dir, 10_000_000, 10_000_000, 10_000_000)
    }
    @After fun tearDown() { server?.stop(); dir.deleteRecursively(); ShadowStatFs.reset() }

    private fun put(rel: String, bytes: ByteArray) = File(dir, rel).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** Red until the new repo is published and its commit is in the registry: this must not be merged before. */
    @Test fun theNewRevisionIsFilledIn() =
        assertTrue("fill in LlmRegistry.RC2_SOURCE_COMMIT", Regex("[0-9a-f]{40}").matches(LlmRegistry.RC2_SOURCE_COMMIT))

    @Test fun onlyTheAddressMoved() {
        assertEquals("prime6-v2-rc2-litert", rc2.dirName)
        assertEquals(oldStamp, rc2.revision)
        assertEquals(oldFiles, rc2.files)
        val base = "https://huggingface.co/Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT/resolve/${LlmRegistry.RC2_SOURCE_COMMIT}"
        assertEquals(oldFiles.keys.map { "$base/${it.removePrefix("v2-rc2/")}" }, rc2.files.keys.map(rc2::url))
        // The other models still come from where they are stamped.
        for (m in LlmRegistry.ALL.filter { it.id != rc2.id }) for (f in m.files.keys) assertEquals("${m.revision}/$f", m.url(f))
    }

    /** The real registry entry on a phone where 0.62.0 installed the model (sparse files of the real sizes). */
    @Test fun anInstalledModelIsKept() = runBlocking {
        for ((rel, meta) in oldFiles) RandomAccessFile(File(dir, rel).apply { parentFile!!.mkdirs() }, "rw").use { it.setLength(meta.first) }
        put(ModelManager.REVISION_MARKER, oldStamp.toByteArray())
        val cache = put(ModelManager.WEIGHT_CACHE, "packed".toByteArray())
        assertTrue(models.llmReady(rc2))
        assertEquals(0L, models.llmDownloadBytes(rc2))
        models.ensureLlmModel(rc2) {}
        assertTrue(models.llmReady(rc2))
        assertEquals("packed", cache.readText())
    }

    /** A download the old version left half done goes on from the new address, byte for byte where it stopped. */
    @Test fun aPartialDownloadGoesOnFromTheNewAddress() = runBlocking {
        val main = ByteArray(300_000) { (it % 251).toByte() }
        val done = "tokenizer".toByteArray()
        val s = Server(mapOf("/new/main.tflite" to main, "/new/tokenizer.spiece" to done)).also { server = it }
        val spec = rc2.copy(
            source = "http://127.0.0.1:${s.port}/new",
            files = mapOf("v2-rc2/tokenizer.spiece" to (done.size.toLong() to sha(done)), "v2-rc2/main.tflite" to (main.size.toLong() to sha(main))),
        )
        put(ModelManager.FETCHING_MARKER, oldStamp.toByteArray())
        put("v2-rc2/tokenizer.spiece", done)
        put("v2-rc2/main.tflite.part", main.copyOf(100_000))
        put("v2-rc2/main.tflite.part.vld", s.etag(main).toByteArray())   // the CDN's ETag is a hash of the content, the same in both repos
        assertEquals(main.size.toLong(), models.llmDownloadBytes(spec))

        models.ensureLlmModel(spec) {}

        assertEquals("only the rest of the unfinished file", listOf("/new/main.tflite bytes=100000- 206"), s.seen.toList())
        assertArrayEquals(main, File(dir, "v2-rc2/main.tflite").readBytes())
        assertArrayEquals(done, File(dir, "v2-rc2/tokenizer.spiece").readBytes())
        assertEquals(oldStamp, File(dir, ModelManager.REVISION_MARKER).readText())
        assertFalse(File(dir, "v2-rc2/main.tflite.part").exists())
        assertTrue(models.llmReady(spec))
    }

    /** Range and If-Range as a CDN does them; [seen] = "path range status" per request. */
    private inner class Server(private val bodies: Map<String, ByteArray>) {
        private val sock = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val port get() = sock.localPort
        val seen: MutableList<String> = Collections.synchronizedList(ArrayList())
        fun etag(b: ByteArray) = "\"${sha(b)}\""
        fun stop() = sock.close()
        init {
            thread(isDaemon = true) {
                while (!sock.isClosed) {
                    val c = try { sock.accept() } catch (_: Exception) { break }
                    c.use {
                        val lines = it.getInputStream().bufferedReader().let { r -> generateSequence { r.readLine()?.takeIf(String::isNotEmpty) }.toList() }
                        fun header(n: String) = lines.firstOrNull { l -> l.startsWith("$n:", true) }?.substringAfter(':')?.trim()
                        val path = lines.first().split(' ')[1]
                        val body = bodies[path]
                        val range = header("Range")
                        val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                            ?.takeIf { body != null && header("If-Range").let { v -> v == null || v == etag(body) } } ?: 0
                        val status = if (body == null) 404 else if (from > 0) 206 else 200
                        seen += "$path $range $status"
                        val part = body?.copyOfRange(from, body.size) ?: ByteArray(0)
                        it.getOutputStream().apply {
                            write("HTTP/1.1 $status X\r\nETag: ${body?.let(::etag)}\r\nContent-Length: ${part.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(part); flush()
                        }
                    }
                }
            }
        }
    }
}
