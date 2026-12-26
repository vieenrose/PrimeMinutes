package studio.primeminutes.core.models

import android.app.ActivityManager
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
import org.robolectric.Shadows.shadowOf
import studio.primeminutes.core.ask.AskEngine
import studio.primeminutes.core.config.ConfigStore
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.embed.EmbedHost
import studio.primeminutes.core.embed.EmbedRegistry
import studio.primeminutes.core.llm.NativeSampler
import java.io.File
import java.io.RandomAccessFile

/**
 * Ask runs directly on Prime6 v2 RC2 at `auxCtx = 4096` (no E2B / Prime4 models):
 * - Ask resolves directly to `prime6-v2-rc2` at `auxCtx = 4096`, with no summary-only min-length
 *   `<eos>` ban and with `[` preserved as a DRY breaker for `[[k]]` citations.
 * - Retired Gemma directories (`e2b-mobile-v1`, `e4b-mobile-v2`, `e4b-mobile-v1`, `e4b-mobile`)
 *   and their `.wcache` files are reclaimed once RC2 is ready, while `RETIRED_NAMES` preserves
 *   provenance display for old meetings.
 * - Optional Search & Ask pack size counts ONLY `EmbedHost` (0 extra LLM bytes).
 */
@RunWith(RobolectricTestRunner::class)
class AskSpecTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val gb = 1024L * 1024 * 1024
    private val savedConfig = TranscriptionConfig.Holder.config

    @Before fun setUp() {
        setRam(8 * gb)
        File(app.filesDir, "models").deleteRecursively()
        app.getSharedPreferences("primeminutes_config", Context.MODE_PRIVATE).edit().clear().commit()
        TranscriptionConfig.Holder.config = TranscriptionConfig()
    }

    @After fun tearDown() {
        TranscriptionConfig.Holder.config = savedConfig
        File(app.filesDir, "models").deleteRecursively()
        app.getSharedPreferences("primeminutes_config", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun setRam(bytes: Long) {
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        shadowOf(am).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = bytes })
    }

    private fun seedRc2(mm: ModelManager) {
        val rc2 = LlmRegistry.byId(LlmRegistry.RC2_ID)
        val dir = mm.llmDir(rc2).apply { mkdirs() }
        rc2.files.forEach { (rel, meta) ->
            val f = File(dir, rel).apply { parentFile?.mkdirs() }
            RandomAccessFile(f, "rw").use { it.setLength(meta.first) }
        }
        File(dir, ModelManager.REVISION_MARKER).writeText(rc2.revision)
    }

    private fun seedEmbed(mm: ModelManager) {
        val spec = EmbedRegistry.byId(EmbedRegistry.DEFAULT_ID)
        val dir = mm.embedDir(spec).apply { mkdirs() }
        spec.files.forEach { (rel, meta) ->
            val f = File(dir, rel).apply { parentFile?.mkdirs() }
            RandomAccessFile(f, "rw").use { it.setLength(meta.first) }
        }
        File(dir, ModelManager.REVISION_MARKER).writeText(spec.revision)
    }

    @Test fun askResolvesDirectlyToPrime6V2Rc2At4kAuxCtx() {
        for (choice in listOf(LlmRegistry.RC2_ID, LlmRegistry.PRIME6_ID, LlmRegistry.PRIME6_2GB_ID,
            LlmRegistry.PRIME8_ID, LlmRegistry.E2B_MOBILE_ID, LlmRegistry.E4B_MOBILE_V2_ID, LlmRegistry.E4B_MOBILE_ID)) {
            TranscriptionConfig.Holder.config = TranscriptionConfig(llmModelId = choice)
            val spec = AskEngine.askSpec(app)
            assertEquals(LlmRegistry.RC2_ID, spec.id)
            assertEquals(4096, spec.auxCtx)
            assertEquals("prime6-v2-rc2", AskEngine.card(app).name)
        }
        // Ask card & sampler: uses stopIds {1, 106}, preserves "[" as DRY breaker, and triggers NO min-length <eos> ban.
        val rc2 = LlmRegistry.byId(LlmRegistry.RC2_ID)
        assertEquals(setOf(1, 106), rc2.template.stopIds)
        assertEquals(320, rc2.card.ask.answerTokens)
        assertTrue(rc2.card.ask.system.keys.containsAll(listOf("zh-Hant", "zh-Hans", "en")))
        val askSampler = AskEngine.askSamplerFor(rc2.card)
        assertTrue("Ask DRY breakers must include '[' so [[k]] citations are never penalized", "[" in askSampler.dryBreakers)
        val ns = NativeSampler.of(askSampler, askSampler.temp, askSampler.seed, emptySet(), controls = null) { IntArray(0) }
        assertEquals("Ask must not trigger summary-only min-length <eos> ban", 0, ns.minProse)
        assertEquals("Ask must not ban <eos> / stop ids", 0, ns.banIds.size)
    }

    @Test fun askAvailabilityTracksEmbedHostAndRc2AndRamGate() {
        val mm = ModelManager(app)
        assertFalse(AskEngine.available(app))
        seedEmbed(mm)
        assertTrue(EmbedHost.ready(app))
        assertFalse("Ask needs RC2 installed too", AskEngine.available(app))
        seedRc2(mm)
        assertTrue("Ask is available as soon as EmbedHost and RC2 are ready", AskEngine.available(app))
        // Below 7 GiB RAM gate, Ask is unavailable even if files exist.
        setRam(6 * gb)
        assertFalse(AskEngine.available(app))
    }

    @Test fun retiredGemmaDirectoriesAreReclaimedOnceRc2IsReady() {
        val mm = ModelManager(app)
        val retiredDirs = listOf(
            "gemma4-meeting-agent-e2b-mobile-v1",
            "gemma4-meeting-agent-e4b-mobile-v2",
            "gemma4-meeting-agent-e4b-mobile-v1",
            "gemma4-meeting-agent-e4b-mobile",
        )
        assertTrue(ModelManager.RETIRED_LLM_DIRS.containsAll(retiredDirs))
        val dirs = retiredDirs.map { name ->
            File(mm.modelsDir, name).apply {
                mkdirs()
                File(this, ModelManager.WEIGHT_CACHE).writeText("cache")
                File(this, "prefill_decode_fused.tflite").writeText("weights")
            }
        }
        val siblingCaches = retiredDirs.map { name ->
            File(mm.modelsDir, "$name.wcache").apply { writeText("wcache") }
        }
        // Before RC2 is ready, nothing is deleted.
        mm.reclaimRetiredLlm()
        dirs.forEach { assertTrue("${it.name} must remain before RC2 is ready", it.exists()) }
        siblingCaches.forEach { assertTrue("${it.name} must remain before RC2 is ready", it.exists()) }

        // Once RC2 is installed, all retired Gemma directories and .wcache files are deleted.
        seedRc2(mm)
        mm.reclaimRetiredLlm()
        dirs.forEach { assertFalse("${it.name} must be reclaimed once RC2 is ready", it.exists()) }
        siblingCaches.forEach { assertFalse("${it.name} must be reclaimed once RC2 is ready", it.exists()) }
        assertTrue("RC2 itself stays intact", mm.llmReady(LlmRegistry.byId(LlmRegistry.RC2_ID)))
    }

    @Test fun searchAndAskPackSizeIncludesOnlyEmbedHost() {
        val mm = ModelManager(app)
        val embed = EmbedRegistry.byId(EmbedRegistry.DEFAULT_ID)
        assertEquals(embed.totalBytes, DownloadPlan.searchPackBytes(embedReady = false, embedBytes = embed.totalBytes))
        assertEquals(0L, DownloadPlan.searchPackBytes(embedReady = true, embedBytes = embed.totalBytes))
        assertEquals(embed.totalBytes, mm.searchPackDownloadBytes())
        seedEmbed(mm)
        assertEquals(0L, mm.searchPackDownloadBytes())
    }

    @Test fun gemmaIsCompletelyRetiredAndAskOnV6PrefIsIgnored() {
        // Retired Gemma IDs stay in RETIRED_NAMES for provenance only, never in ALL or pickable.
        assertEquals("Prime4", LlmRegistry.RETIRED_NAMES[LlmRegistry.E4B_MOBILE_V2_ID])
        assertTrue(LlmRegistry.E2B_MOBILE_ID in LlmRegistry.RETIRED_NAMES)
        assertTrue(LlmRegistry.E4B_MOBILE_ID in LlmRegistry.RETIRED_NAMES)
        assertTrue(LlmRegistry.ALL.none { it.id in LlmRegistry.RETIRED_NAMES })
        // Shipped Gemma cards are deleted.
        assertNull(ModelCard::class.java.getResourceAsStream("/model_cards/gemma4-meeting-agent-zh.json"))
        assertNull(ModelCard::class.java.getResourceAsStream("/model_cards/gemma4-meeting-agent-zh-v2.json"))
        // Leftover askOnV6 key in SharedPreferences is silently ignored on load and removed on save.
        val prefs = app.getSharedPreferences("primeminutes_config", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("askOnV6", false).commit()
        val loaded = ConfigStore.load(app)
        assertEquals(LlmRegistry.RC2_ID, loaded.llmModelId)
        assertTrue(loaded.askEnabled)
        ConfigStore.save(app, loaded)
        assertFalse(prefs.contains("askOnV6"))
    }
}
