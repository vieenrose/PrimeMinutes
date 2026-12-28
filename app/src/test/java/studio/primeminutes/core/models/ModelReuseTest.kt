package studio.primeminutes.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Prime6-2GB and Prime6-3.5GB share the embedders, aux model and tokenizer (same size and SHA-256, §13): an
 *  installed one lends them to the other instead of downloading them again; each keeps its own folder (and so its
 *  own XNNPACK weight cache). The retired Gemma readers are no longer registry models. */
class ModelReuseTest {
    private val big = LlmRegistry.byId(LlmRegistry.PRIME6_ID)
    private val small = LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID)

    @Test fun anInstalledModelLendsItsIdenticalFiles() {
        val root = Files.createTempDirectory("models").toFile()
        val dirOf = { s: LlmSpec -> File(root, s.dirName) }
        for (rel in listOf("embedder_quantized.tflite", "per_layer_embedder_quantized.tflite")) {
            val (bytes, _) = small.files.getValue(rel)
            val src = File(dirOf(big), rel).apply { parentFile!!.mkdirs() }
            java.io.RandomAccessFile(src, "rw").use { it.setLength(bytes) }
            assertEquals(src, ModelManager.reuseSource(small, rel, LlmRegistry.ALL, dirOf) { it.id == big.id })
            assertNull(ModelManager.reuseSource(small, rel, LlmRegistry.ALL, dirOf) { false })       // 3.5GB not installed
        }
        assertNull(ModelManager.reuseSource(small, "prime6_2gb_main.tflite", LlmRegistry.ALL, dirOf) { true })   // its own graph
        root.deleteRecursively()
    }

    @Test fun ownFoldersAndNoGemma() {
        assertTrue(big.dirName != small.dirName)
        assertTrue(LlmRegistry.ALL.none { it.id in LlmRegistry.RETIRED_NAMES })
        assertEquals(LlmRegistry.DEFAULT_ID, LlmRegistry.byId(LlmRegistry.E2B_MOBILE_ID).id)   // an old meeting's id resolves
        // Both earlier Prime6 models are replaced by Prime6 v2: once it is installed their folders go.
        assertEquals(LlmRegistry.LEGACY_V6_IDS.toSet(), LlmRegistry.reclaimable { true }.map { it.id }.toSet())
        assertTrue(LlmRegistry.reclaimable { it.id != LlmRegistry.RC2_ID }.isEmpty())
    }
}
