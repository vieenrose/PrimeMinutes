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

    @Test fun readerCardsStayReaderMode() {
        LlmRegistry.ALL.filter { it.id !in LlmRegistry.V6_IDS }.forEach {
            assertEquals(it.id, ModelCard.Mode.READER, it.card.mode)
            assertNull(it.card.onePass)
            assertFalse(it.card.sampler.extended)   // mobile-v1/v2 sample exactly as before
        }
    }

    @Test fun prime6IsAOnePassV6ModelAt32k() {
        assertEquals("prime6-3.5gb", prime6.id)
        assertEquals("v6", prime6.generation)
        assertEquals(32768, prime6.maxCtx)
        assertEquals(4096, prime6.auxCtx)                 // Ask, bench, probes
        assertEquals(4096, LlmRegistry.byId(LlmRegistry.E2B_MOBILE_ID).auxCtx)
        assertTrue(prime6.isOnePass)
        val op = assertNotNull(prime6.card.onePass).let { prime6.card.onePass!! }
        assertTrue(op.prompt.contains("{transcript}"))
        assertEquals(1500, op.minChars)
        assertEquals(0.07, op.minFraction, 1e-9)
        assertEquals(6, op.maxTopics)
        assertEquals(setOf(1, 50, 106), prime6.template.stopIds)
        assertEquals(2, prime6.template.bosId)
        assertTrue(op.maxTokens < prime6.maxCtx)
    }

    /** Placeholders never reach a user: not offered, never runnable, never downloadable. */
    @Test fun pendingArtifactsAreNotOffered() {
        assertTrue(prime6.pendingArtifacts)
        assertFalse(LlmRegistry.OFFERED.any { it.id == prime6.id })
        assertTrue(LlmRegistry.LISTED.any { it.id == prime6.id })
        assertEquals(LlmRegistry.DEFAULT_ID, LlmRegistry.runnable(prime6.id) { true }.id)
        assertTrue(prime6.files.values.all { it.second == LlmRegistry.TODO_SHA })
        assertEquals(4, LlmRegistry.LISTED.size)
        LlmRegistry.V6_IDS.forEach { assertTrue(LlmRegistry.byId(it).pendingArtifacts) }
    }

    @Test fun ramGates() {
        val gib = 1024L * 1024 * 1024
        assertTrue(LlmRegistry.fitsRam(LlmRegistry.byId(LlmRegistry.E2B_MOBILE_ID), 3 * gib))
        assertFalse(LlmRegistry.fitsRam(LlmRegistry.byId(LlmRegistry.E4B_MOBILE_V2_ID), 5 * gib))
        assertFalse(LlmRegistry.fitsRam(prime6, 5 * gib + gib / 2))         // a 6 GB phone
        assertTrue(LlmRegistry.fitsRam(prime6, 7 * gib + gib / 3))          // an 8 GB phone
    }

    /** §12.1: T 0.2, DRY 0.8 / 1.75 / 2 / 512, repeat 1.05 / 256. */
    @Test fun prime6SamplerProfile() {
        val s = prime6.sampler
        assertEquals(0.2f, s.temp)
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
            dryAllowedLength = 2, dryLastN = 512, dryBreakers = listOf("\n", "ab", ":"), logitBias = mapOf(9 to -1f, 3 to Float.NEGATIVE_INFINITY))
        // A fake tokenizer: one token per character.
        val n = NativeSampler.of(p, temp = 0.3f, seed = 7, banIds = setOf(106, 1, 50)) { t -> IntArray(t.length) { t[it].code } }
        assertEquals(listOf(0.3f, 0.95f, 1.05f, 0.8f, 1.75f), n.f.toList())
        assertEquals(listOf(40, 7, 256, 2, 512), n.i.toList())
        assertEquals(listOf('\n'.code, ':'.code), n.breakers.toList())     // "ab" is two tokens: dropped
        assertEquals(listOf(3, 9), n.biasIds.toList())
        assertEquals(listOf(Float.NEGATIVE_INFINITY, -1f), n.biasValues.toList())
        assertEquals(listOf(1, 50, 106), n.banIds.toList())
        // The mobile cards: nothing extended.
        val d = NativeSampler.of(ModelCard.DEFAULT.sampler, 0.2f, 0, emptySet()) { IntArray(1) }
        assertEquals(listOf(0.2f, 0.95f, 1f, 0f, 1.75f), d.f.toList())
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
        assertEquals(ModelCard.DEFAULT.budget, c.budget)     // the unused sections: the default card's
        assertEquals(ModelCard.DEFAULT.reader.stop, c.reader.stop)
        assertEquals(70, c.onePass!!.minReplyChars(1000))   // 7 % of a short part
        assertEquals(1500, c.onePass!!.minReplyChars(100_000))
        // A reader card without its sections still fails.
        val bad = text.replace("\"mode\":\"one_pass\",", "")
        assertTrue(runCatching { ModelCard.parse(bad) }.isFailure)
    }

    @Test fun twoV6ModelsPickedByRam() {
        val gib = 1024L * 1024 * 1024
        assertEquals(LlmRegistry.PRIME6_ID, LlmRegistry.v6For(7 * gib + gib / 3))    // 8 GB phone
        assertEquals(LlmRegistry.PRIME6_2GB_ID, LlmRegistry.v6For(5 * gib + gib / 2)) // 6 GB phone
        assertNull(LlmRegistry.v6For(3 * gib + gib / 2))                               // 4 GB phone
        val small = LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID)
        assertEquals("v6", small.generation)
        assertEquals(32768, small.maxCtx)
        assertTrue(small.isOnePass)
        assertEquals("prime6-2gb-v6", small.card.name)
        // Same prompt and sampler as the 3.5GB card until the maintainer says otherwise.
        assertEquals(prime6.card.onePass.toString(), small.card.onePass.toString())
        assertEquals(prime6.sampler, small.sampler)
    }

    /** The upstream PROMPT_PROSE_RD_PLAN (iOS card verbatim): {len} = rd_len, 800 + 500 per hour, cap 2200. */
    @Test fun prime6PromptAndLengthRule() {
        val op = prime6.card.onePass!!
        assertTrue(op.prompt.contains("{len}") && op.prompt.endsWith("{transcript}"))
        assertTrue(op.head.contains("# 計畫："))
        assertEquals("700 至 900", op.lengthRange(0))
        assertEquals("1200 至 1400", op.lengthRange(3600))
        assertEquals("2100 至 2300", op.lengthRange(10 * 3600))   // capped
        assertEquals(0.2f, LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID).sampler.temp)
    }
}
