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
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.llm.NativeSampler
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File
import java.io.RandomAccessFile

/**
 * Ask runs directly on Prime6 v2 at `auxCtx = 4096` (no E2B / Prime4 models):
 * - Ask resolves directly to `prime6-v2-rc2` at `auxCtx = 4096`, with no summary-only min-length
 *   `<eos>` ban and with `[` preserved as a DRY breaker for `[[k]]` citations.
 * - Retired Gemma directories (`e2b-mobile-v1`, `e4b-mobile-v2`, `e4b-mobile-v1`, `e4b-mobile`)
 *   and their `.wcache` files are reclaimed unconditionally (even without Prime6 v2 or on `< 7 GiB`
 *   phones), while legacy v6 dirs wait for Prime6 v2 + weight cache and `RETIRED_NAMES` preserves
 *   provenance display for old meetings.
 * - Optional Search & Ask pack size counts ONLY `EmbedHost` (0 extra LLM bytes).
 * - `zh-Hans` Ask answers pass through OpenCC Traditional-to-Simplified conversion while preserving
 *   `[[k]]` and `[[id@sec]]` citations untouched.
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

    @Test fun retiredGemmaDirectoriesAreReclaimedUnconditionallyWhileLegacyV6WaitsForRc2() {
        val modelsRoot = File(app.filesDir, "models").apply { mkdirs() }
        val retiredDirs = listOf(
            "gemma4-meeting-agent-e2b-mobile-v1",
            "gemma4-meeting-agent-e4b-mobile-v2",
            "gemma4-meeting-agent-e4b-mobile-v1",
            "gemma4-meeting-agent-e4b-mobile",
        )
        assertTrue(ModelManager.RETIRED_LLM_DIRS.containsAll(retiredDirs))
        fun seedRetired(): Pair<List<File>, List<File>> =
            retiredDirs.map { name ->
                File(modelsRoot, name).apply {
                    mkdirs()
                    File(this, ModelManager.WEIGHT_CACHE).writeText("cache")
                    File(this, "prefill_decode_fused.tflite").writeText("weights")
                }
            } to retiredDirs.map { name ->
                File(modelsRoot, "$name.wcache").apply { writeText("wcache") }
            }
        val legacyV6 = LlmRegistry.byId(LlmRegistry.PRIME6_ID)
        val legacyV6Dir = File(modelsRoot, legacyV6.dirName).apply {
            mkdirs()
            File(this, "prime6_3p5gb_main.tflite").writeText("weights")
        }

        // On < 7 GiB phones (or before Prime6 v2 is downloaded), constructing ModelManager unconditionally
        // reclaims retired v4 Gemma directories and .wcache files while keeping legacy v6 intact.
        setRam(6 * gb)
        val (initDirs, initCaches) = seedRetired()
        val mm = ModelManager(app)
        initDirs.forEach { assertFalse("${it.name} must be reclaimed on init without RC2", it.exists()) }
        initCaches.forEach { assertFalse("${it.name} must be reclaimed on init without RC2", it.exists()) }
        assertTrue("legacy v6 must remain before RC2 is installed so it can lend shared embedders", legacyV6Dir.exists())

        // Both reclaimRetiredLlm() and reclaimReplacedLlm() also reclaim retired Gemma dirs without Prime6 v2.
        val (retDirs, retCaches) = seedRetired()
        mm.reclaimRetiredLlm()
        retDirs.forEach { assertFalse("${it.name} must be reclaimed by reclaimRetiredLlm without RC2", it.exists()) }
        retCaches.forEach { assertFalse("${it.name} must be reclaimed by reclaimRetiredLlm without RC2", it.exists()) }

        val (repDirs, repCaches) = seedRetired()
        mm.reclaimReplacedLlm()
        repDirs.forEach { assertFalse("${it.name} must be reclaimed by reclaimReplacedLlm without RC2", it.exists()) }
        repCaches.forEach { assertFalse("${it.name} must be reclaimed by reclaimReplacedLlm without RC2", it.exists()) }
        assertTrue("legacy v6 still waits for RC2 + weight cache", legacyV6Dir.exists())

        // Once Prime6 v2 is installed AND has built its weight cache, legacy v6 is reclaimed while Prime6 v2 stays.
        seedRc2(mm)
        File(mm.llmDir(LlmRegistry.byId(LlmRegistry.RC2_ID)), ModelManager.WEIGHT_CACHE).writeText("rc2cache")
        mm.reclaimReplacedLlm()
        assertFalse("legacy v6 must be reclaimed once RC2 is ready with weight cache", legacyV6Dir.exists())
        assertTrue("RC2 itself stays intact", mm.llmReady(LlmRegistry.byId(LlmRegistry.RC2_ID)))
    }

    @Test fun zhHansPolishConvertsTraditionalBleedAndPreservesCitationsUntouched() {
        val assetRoot = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.isDirectory }
        val toSimplified = OpenCcConverter.forTest { File(assetRoot, it).inputStream() }.third::convert
        val entry = SessionLibrary.Entry("會議-20261226", File("/tmp/會議-20261226"), "會議", 0L, 600, SessionLibrary.Status.DONE)
        val pool = listOf(AskEngine.Excerpt(entry, 120, "x", 0f, k = 1), AskEngine.Excerpt(entry, 245, "y", 0f, k = 2))

        // Direct short tags [[k]] and expanded [[id@sec]] (even with Traditional chars in entry id) stay untouched.
        val direct = AskEngine.polishAnswer("會議記錄提到資訊部負責搬運 [[1]]，詳見 [[會議-20261226@245]]。", "zh-Hans", toSimplified)
        assertEquals("会议记录提到信息部负责搬运 [[1]]，详见 [[會議-20261226@245]]。", direct)

        // End-to-end expandTags + polishAnswer matches AskEngine.ask streaming/final pipeline.
        val expanded = AskEngine.polishAnswer(
            AskEngine.expandTags("預算已確認並交由資訊部執行 [[1]]，專案進度在下週討論 [[2]]。", pool),
            "zh-Hans",
            toSimplified,
        )
        assertEquals("预算已确认并交由信息部执行 [[會議-20261226@120]]，专案进度在下周讨论 [[會議-20261226@245]]。", expanded)

        // Non-zh-Hans targets are left untouched.
        val trad = "會議記錄提到資訊部負責搬運 [[1]]。"
        assertEquals(trad, AskEngine.polishAnswer(trad, "zh-Hant", toSimplified))
        assertEquals(trad, AskEngine.polishAnswer(trad, "en", toSimplified))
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
