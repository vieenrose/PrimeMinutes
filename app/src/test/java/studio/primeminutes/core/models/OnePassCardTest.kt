package studio.primeminutes.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.llm.NativeSampler

/** The v6 one-pass card schema (`mode: one_pass`), the Prime6 registry entry and the sampler mapping. */
class OnePassCardTest {
    private val prime6 = LlmRegistry.byId(LlmRegistry.PRIME6_ID)

    @Test fun prime6IsAOnePassV6ModelAt32k() {
        assertEquals("prime6-3.5gb", prime6.id)
        assertEquals("v6", prime6.generation)
        assertEquals(32768, prime6.maxCtx)
        assertEquals(4096, prime6.auxCtx)                 // Ask, bench, probes
        assertEquals(4096, LlmRegistry.byId(LlmRegistry.RC2_ID).auxCtx)
        assertTrue(prime6.isOnePass)
        val op = assertNotNull(prime6.card.onePass).let { prime6.card.onePass!! }
        assertTrue(op.prompt.contains("{transcript}"))
        assertEquals(1500, op.minChars)
        assertEquals(0.07, op.minFraction, 1e-9)
        assertEquals(6, op.maxTopics)
        assertEquals(setOf(1, 106), prime6.template.stopIds)        // §12 Q2
        assertEquals(2, prime6.template.bosId)
        assertTrue(op.maxTokens < prime6.maxCtx)
    }

    /** Prime6 v2 is published (HF Prime6-2GB repo @ 69436ad5, folder v2-rc2/): offered, runnable, real sizes and hashes; the
     *  two Prime6 models stay pinned as they were but are replaced by it (never offered, never run). */
    @Test fun publishedArtifacts() {
        val small = LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID)
        val rc2 = LlmRegistry.byId(LlmRegistry.RC2_ID)
        for (m in listOf(rc2, prime6, small)) {
            assertFalse(m.pendingArtifacts)
            assertTrue(m.files.values.all { it.first > 0 && Regex("[0-9a-f]{64}").matches(it.second) })
            assertTrue("${m.mainFile}.ids" in m.files)
            assertTrue(m.files.keys.any { it.endsWith("auxiliary.tflite") })
        }
        assertEquals(listOf(LlmRegistry.RC2_ID), LlmRegistry.OFFERED.map { it.id })
        assertEquals(rc2.id, LlmRegistry.runnable(rc2.id) { true }.id)
        for (m in listOf(prime6, small)) {
            assertEquals(LlmRegistry.RC2_ID, m.replacedBy)
            assertEquals(LlmRegistry.RC2_ID, LlmRegistry.runnable(m.id) { true }.id)
            // No fallback: while Prime6 v2 downloads, an installed Prime6 does not stand in.
            assertEquals(LlmRegistry.RC2_ID, LlmRegistry.runnable(m.id) { it.id != LlmRegistry.RC2_ID }.id)
        }
        assertTrue(rc2.revision.endsWith("/Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT/resolve/69436ad573f2ac386afe648ab8ee1032c179c588"))
        assertEquals(1_896_874_508L to "e2e6ae621017bc0e452fbbd1468087eeeb2b681de213f758e230d5c810b9d739", rc2.files.getValue("v2-rc2/optC_phaseB_opd80_main.tflite"))
        assertEquals("v2-rc2/optC_phaseB_opd80_main.tflite", rc2.mainFile)
        assertEquals(small.files.getValue("prime6_2gb_main.tflite.ids"), rc2.files.getValue("v2-rc2/optC_phaseB_opd80_main.tflite.ids"))
        assertEquals("prime6-v2-rc2", rc2.card.name)
        assertEquals("v2.1", rc2.sampler.v21?.let { V21Profile.VERSION })
        assertTrue(prime6.revision.endsWith("/Luigi/Prime6-3.5GB-meeting-summarizer-zh-LiteRT/resolve/33c5483035b754c3b7f8548462ff4244b6aeaf72"))
        assertEquals(2_661_100_416L to "8f3576ea4683a767769feb666bef322e1754b13b2a2ac2dec2f2b07e4f186b51", prime6.files.getValue("prime6_3p5gb_main.tflite"))
        assertTrue(small.revision.endsWith("/Luigi/Prime6-2GB-meeting-summarizer-zh-LiteRT/resolve/c740721fddc6dfc27e44af031b9f7e4c3ab9f11e"))
        assertEquals(1_649_148_428L to "11fe237a62835233398ae481b8d57a34e1268bb92548e76099a0b7bdbd182072", small.files.getValue("prime6_2gb_main.tflite"))
        // §13: same embedders, aux and tokenizer in all three (Prime6 v2 keeps them in its folder, next to its graph).
        listOf("auxiliary.tflite", "embedder_quantized.tflite", "per_layer_embedder_quantized.tflite", "tokenizer.spiece").forEach {
            assertEquals(prime6.files.getValue(it), small.files.getValue(it))
            assertEquals(prime6.files.getValue(it), rc2.files.getValue("v2-rc2/$it"))
        }
    }

    /** An installed Prime6 lends Prime6 v2 its embedders, aux model and tokenizer (same size and sha256, other path). */
    @Test fun rc2ReusesPrime6SharedFiles() {
        val rc2 = LlmRegistry.byId(LlmRegistry.RC2_ID)
        val root = kotlin.io.path.createTempDirectory("rc2reuse").toFile()
        val dirOf = { s: LlmSpec -> java.io.File(root, s.dirName) }
        val (bytes, _) = rc2.files.getValue("v2-rc2/tokenizer.spiece")
        val src = java.io.File(dirOf(prime6), "tokenizer.spiece").apply { parentFile!!.mkdirs() }
        java.io.RandomAccessFile(src, "rw").use { it.setLength(bytes) }
        assertEquals(src, ModelManager.reuseSource(rc2, "v2-rc2/tokenizer.spiece", LlmRegistry.ALL, dirOf) { it.id == prime6.id })
        assertNull(ModelManager.reuseSource(rc2, "v2-rc2/optC_phaseB_opd80_main.tflite", LlmRegistry.ALL, dirOf) { true })
        root.deleteRecursively()
    }

    /** §13: Prime6-2GB shares the embedders, aux model and tokenizer with Prime6-3.5GB (same size and SHA-256): an
     *  installed one lends them to the other (copied and verified, not downloaded again); the main graph is its own. */
    @Test fun sharedFilesReused() {
        val small = LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID)
        val dirOf = { s: LlmSpec -> java.io.File("/nonexistent/${s.dirName}") }
        for (rel in listOf("auxiliary.tflite", "embedder_quantized.tflite", "per_layer_embedder_quantized.tflite", "tokenizer.spiece")) {
            assertTrue(LlmRegistry.ALL.filter { it.id != small.id }.any { o -> o.files.values.any { it == small.files.getValue(rel) } })
        }
        assertNull(ModelManager.reuseSource(small, "prime6_2gb_main.tflite", LlmRegistry.ALL, dirOf) { true })
        // Separate XNNPACK weight caches: each model's cache sits in its own folder.
        assertTrue(small.dirName != prime6.dirName)
    }

    /** RC2 release (owner decision 2026-12-20): one summarizer, Prime6 v2, from 7 GiB; below it none (no Prime6-2GB
     *  fallback). Every saved choice (Prime6, Prime8, a retired Gemma reader) resolves to Prime6 v2. */
    @Test fun pickerAndMigration() {
        val gib = 1024L * 1024 * 1024
        val n8 = 7 * gib + gib / 3; val n6 = 5 * gib + gib / 2; val n4 = 3 * gib + gib / 2
        assertEquals(LlmRegistry.V6_IDS.toSet(), LlmRegistry.OFFERED.map { it.id }.toSet())
        assertEquals(LlmRegistry.RC2_ID, LlmRegistry.DEFAULT_ID)
        assertEquals(listOf(LlmRegistry.RC2_ID), LlmRegistry.pickable(n8).map { it.id })
        assertEquals(listOf(LlmRegistry.RC2_ID), LlmRegistry.pickable(12 * gib).map { it.id })
        assertTrue(LlmRegistry.pickable(n6).isEmpty())
        assertTrue(LlmRegistry.pickable(n4).isEmpty())
        assertTrue(LlmRegistry.summarizerSupported(n8) && LlmRegistry.summarizerSupported(0L))
        assertFalse(LlmRegistry.summarizerSupported(n6) || LlmRegistry.summarizerSupported(n4))
        assertFalse(LlmRegistry.summarizerSupported(7 * gib - 1))
        for (old in LlmRegistry.RETIRED_NAMES.keys + LlmRegistry.LEGACY_V6_IDS + listOf(LlmRegistry.PRIME8_ID, null)) {
            for (ram in listOf(n8, n6, n4, 0L)) assertEquals(LlmRegistry.RC2_ID, LlmRegistry.readerChoice(old, ram))
        }
        assertEquals(4096, LlmRegistry.byId(LlmRegistry.RC2_ID).auxCtx)   // Ask runs at 4k
        assertEquals(LlmRegistry.RC2_MIN_RAM, LlmRegistry.byId(LlmRegistry.RC2_ID).liveMinRam)
        assertEquals(LlmRegistry.RC2_MIN_RAM, LlmRegistry.byId(LlmRegistry.RC2_ID).minRam)
        assertEquals(7 * gib, LlmRegistry.RC2_MIN_RAM)
    }

    private fun sha(t: String) = java.security.MessageDigest.getInstance("SHA-256").digest(t.toByteArray()).joinToString("") { "%02x".format(it) }

    /** The card's prompts are the published files byte for byte (the prompts folder, sha256 from manifest.json). */
    @Test fun promptsAreThePublishedFiles() {
        for (m in listOf(prime6, LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID))) {   // same files in both repos (§13)
            assertEquals("deaef7358a517c839246c9121062b37dc9319b0764e79800f3a4fcdc77b483c2", sha(m.card.onePass!!.prompt.replace("{transcript}", "{tx}")))
            assertEquals("5c6c9463945e8f2365e33f30b83beaa8a7ffe9c16756f8abe36d10d9a1faa1c3", sha(m.card.title.prompt))
        }
        assertTrue(prime6.card.onePass!!.prompt.contains("全文約 1500 至 1900 字"))
        assertEquals(64, prime6.card.title.maxTokens)
    }

    @Test fun ramGates() {
        val gib = 1024L * 1024 * 1024
        assertTrue(LlmRegistry.fitsRam(LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID), 3 * gib))   // 2GB: every phone
        assertFalse(LlmRegistry.fitsRam(prime6, 5 * gib + gib / 2))         // a 6 GB phone
        assertTrue(LlmRegistry.fitsRam(prime6, 7 * gib + gib / 3))          // an 8 GB phone
    }

    /** sampler_profile.json / §12 Q7: T 0.7 (not §12.1's 0.2), min-p 0.05, softcap 30, seed 1, prompt tail 1024,
     *  DRY 0.8 / 1.75 / 2 / 512, repeat 1.05 / 256; ML07G rounds (§12 Q8). */
    @Test fun prime6SamplerProfile() {
        val s = prime6.sampler
        assertEquals(0.7f, s.temp)
        assertEquals(0.05f, s.minP)
        assertEquals(30f, s.softcap)
        assertTrue(s.chain)
        assertEquals(1, s.seed)
        assertEquals(1024, s.historyPromptTail)
        assertEquals(listOf("\n", ":", "\"", "*"), s.dryBreakers)
        val op = prime6.card.onePass!!
        assertEquals(3000, op.maxTokens); assertEquals(3, op.minRounds)
        assertEquals(setOf(1, 106), op.banUntilMin); assertEquals(setOf(1408, 11722), op.banSectionAfterPlan)
        assertEquals("；", op.mergeJoin)
        assertEquals(1.05f, s.repeatPenalty)
        assertEquals(256, s.repeatLastN)
        assertEquals(0.8f, s.dryMultiplier)
        assertEquals(1.75f, s.dryBase)
        assertEquals(2, s.dryAllowedLength)
        assertEquals(512, s.dryLastN)
        assertTrue(s.extended)
    }

    @Test fun samplerMapsToTheEngineArrays() {
        val p = SamplerProfile(40, 0.95f, 0.2f, repeatPenalty = 1.05f, repeatLastN = 256, dryMultiplier = 0.8f, dryBase = 1.75f,
            dryAllowedLength = 2, dryLastN = 512, dryBreakers = listOf("\n", ":"), logitBias = mapOf(9 to -1f, 3 to Float.NEGATIVE_INFINITY),
            minP = 0.05f, softcap = 30f, chain = true, historyPromptTail = 1024)
        // The tokenizer's breaker lookup gets every breaker character at once.
        var asked = ""
        val n = NativeSampler.of(p, temp = 0.3f, seed = 7, banIds = setOf(106, 1, 50)) { chars -> asked = chars; intArrayOf(12, 5, 12) }
        assertEquals("\n:", asked)
        assertEquals(listOf(0.3f, 0.95f, 1.05f, 0.8f, 1.75f, 0.05f, 30f), n.f.toList())
        assertEquals(listOf(40, 7, 256, 2, 512, 1, 1024), n.i.toList())
        assertEquals(listOf(5, 12), n.breakers.toList())
        assertEquals(listOf(3, 9), n.biasIds.toList())
        assertEquals(listOf(Float.NEGATIVE_INFINITY, -1f), n.biasValues.toList())
        assertEquals(listOf(1, 50, 106), n.banIds.toList())
        // A plain profile: nothing extended.
        val d = NativeSampler.of(SamplerProfile(40, 0.95f, 0.2f), 0.2f, 0, emptySet()) { IntArray(1) }
        assertEquals(listOf(0.2f, 0.95f, 1f, 0f, 1.75f, 0f, 0f), d.f.toList())
        assertEquals(0, d.breakers.size)
        assertEquals(0, d.banIds.size)
    }

    @Test fun onePassCardParsesWithoutReaderSections() {
        val text = """{"schema":1,"name":"t","mode":"one_pass",
            "template":{"bos":"<bos>","bos_id":2,"system":"S","user":"U","model":"M","end":"E","sep":"\n","stop_ids":[1]},
            "sampler":{"top_k":1,"top_p":1,"temp":0},
            "one_pass":{"prompt":"head {transcript} tail","max_tokens":100},
            "title":{"prompt":"{notes}","max_tokens":8},
            "ask":{"answer_tokens":10,"no_excerpts":"-","system":{"en":"x"}}}"""
        val c = ModelCard.parse(text)
        assertEquals(ModelCard.Mode.ONE_PASS, c.mode)
        assertEquals("head ", c.onePass!!.head)
        assertEquals(" tail", c.onePass!!.tail)
        assertEquals(70, c.onePass!!.minReplyChars(1000))   // 7 % of a short part
        assertEquals(1500, c.onePass!!.minReplyChars(100_000))
        // A card without a mode or with an unknown mode is refused (v4 reader cards are gone).
        assertTrue(runCatching { ModelCard.parse(text.replace("\"mode\":\"one_pass\",", "")) }.isFailure)
        assertTrue(runCatching { ModelCard.parse(text.replace("one_pass\",", "notes\",")) }.isFailure)
    }

    @Test fun twoV6ModelsPickedByRam() {
        val gib = 1024L * 1024 * 1024
        for (ram in listOf(7 * gib + gib / 3, 5 * gib + gib / 2, 3 * gib + gib / 2)) assertEquals(LlmRegistry.RC2_ID, LlmRegistry.v6For(ram))
        val small = LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID)
        assertEquals("v6", small.generation)
        assertEquals(32768, small.maxCtx)
        assertTrue(small.isOnePass)
        assertEquals("prime6-2gb-v6", small.card.name)
        // Same prompt and sampler as the 3.5GB card until the maintainer says otherwise.
        assertEquals(prime6.card.onePass.toString(), small.card.onePass.toString())
        assertEquals(prime6.sampler, small.sampler)
    }

    @Test fun prime6PromptShape() {
        val op = prime6.card.onePass!!
        assertTrue(op.prompt.endsWith("逐字稿：\n{transcript}"))
        assertTrue(op.head.contains("# 計畫："))
        assertEquals("", op.tail)
        assertEquals(0.7f, LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID).sampler.temp)
    }
}
