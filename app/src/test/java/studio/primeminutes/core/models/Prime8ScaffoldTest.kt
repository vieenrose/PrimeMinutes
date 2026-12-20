package studio.primeminutes.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Prime8 scaffold: brief-mode card fields, the pending registry entry, and Prime6 cards unchanged. */
class Prime8ScaffoldTest {
    private val p8 = LlmRegistry.byId(LlmRegistry.PRIME8_ID)

    @Test fun prime8EntryIsPendingAndNeverOffered() {
        assertEquals(LlmRegistry.PRIME8_ID, p8.id)
        assertTrue(p8.pendingArtifacts)
        assertFalse(LlmRegistry.OFFERED.any { it.id == p8.id })
        for (ram in listOf(0L, 4L shl 30, 6L shl 30, 12L shl 30)) {
            assertFalse(LlmRegistry.pickable(ram).any { it.id == p8.id })
            assertEquals(LlmRegistry.RC2_ID, LlmRegistry.readerChoice(LlmRegistry.PRIME8_ID, ram))
        }
        assertEquals(LlmRegistry.DEFAULT_ID, LlmRegistry.runnable(LlmRegistry.PRIME8_ID) { true }.id)
        assertEquals("model_split_lm_v8_d4e.tflite", p8.mainFile)
        assertEquals(2_661_121_280L, p8.files.getValue("model_split_lm_v8_d4e.tflite").first)
        assertEquals(126_944L, p8.files.getValue("model_split_lm_v8_d4e.tflite.ids").first)
        assertTrue(p8.files.values.all { it.second == LlmRegistry.TODO_SHA })
        assertEquals(LlmRegistry.RC2_ID, LlmRegistry.ALL.first().id)   // engine/session defaults: the current summarizer
    }

    @Test fun prime8CardIsBriefMode() {
        val c = p8.card
        assertEquals(ModelCard.Mode.BRIEF, c.mode)
        assertFalse(p8.isOnePass)
        assertNull(c.onePass)
        assertFalse(c.enableThinking)
        assertTrue(c.systemHeader!!.startsWith("[系統模式"))
        val b = c.brief!!
        assertEquals(500, b.maxChars)
        val g = b.guard!!
        assertEquals(listOf(446, 488, 500, 6), listOf(g.rampStart, g.rampEnd, g.hardCapChars, g.maxTimestamps))
        assertEquals(1.5f, g.eosBoostStart); assertEquals(24f, g.eosBoostEnd)
        assertEquals(ModelCard.TitleCard.Source.TRANSCRIPT, c.title.source)
        assertEquals("\n", c.title.stop)
        assertEquals(35, c.title.maxTokens)
        assertTrue(c.title.prompt.contains("{transcript}"))
        val a = c.ask
        assertEquals(8, a.maxExcerpts)
        assertEquals(ModelCard.AskCard.Order.INVERTED_U, a.order)
        assertEquals(listOf("未提及", "資訊不足", "無法確認", "矛盾"), a.abstentions)
        assertTrue(a.before("Q")!!.contains("Q") && a.after("Q").contains("Q"))
        assertEquals(0f, a.sampler!!.temp)
    }

    @Test fun prime6CardsKeepTheirBehaviour() {
        for (spec in LlmRegistry.OFFERED) {
            val c = spec.card
            assertEquals(ModelCard.Mode.ONE_PASS, c.mode)
            assertNull(c.systemHeader); assertNull(c.brief)
            assertEquals("prompt", c.withHeader("prompt"))
            assertEquals(ModelCard.TitleCard.Source.OUTLINE, c.title.source)
            assertNull(c.title.stop)
            val a = c.ask
            assertNull(a.maxExcerpts); assertNull(a.excerptTokens); assertNull(a.questionBefore); assertNull(a.sampler)
            assertEquals("Q", a.after("Q"))
            assertEquals(ModelCard.AskCard.Order.RANK, a.order)
            assertEquals("[[3]]", a.tag(3))
            assertEquals(listOf(1, 2, 3), a.ordered(listOf(1, 2, 3)))
            assertTrue(a.abstentions.isEmpty())
        }
    }

    @Test fun invertedUOrder() {
        val a = p8.card.ask
        assertEquals(listOf(1, 3, 5, 6, 4, 2), a.ordered(listOf(1, 2, 3, 4, 5, 6)))
        assertEquals(listOf(1, 3, 5, 4, 2), a.ordered(listOf(1, 2, 3, 4, 5)))
        assertEquals(emptyList<Int>(), a.ordered(emptyList<Int>()))
    }

    @Test fun customCitationParses() {
        val text = ModelCard::class.java.getResourceAsStream("/model_cards/prime8-d4e.json")!!.readBytes().toString(Charsets.UTF_8)
        val j = org.json.JSONObject(text)
        j.getJSONObject("ask").put("citation", "[M{k}]").put("citation_pattern", """\[M(\d{1,3})[^\]]*]""")
        val c = ModelCard.parse(j.toString())
        assertEquals("[M4]", c.ask.tag(4))
        assertEquals("4", c.ask.citationPattern.find("見 [M4 | 2026-12-01 | 03:12]")!!.groupValues[1])
    }

    @Test fun briefModeNeedsItsSection() {
        val text = ModelCard::class.java.getResourceAsStream("/model_cards/prime8-d4e.json")!!.readBytes().toString(Charsets.UTF_8)
        val j = org.json.JSONObject(text).apply { remove("brief") }
        assertTrue(runCatching { ModelCard.parse(j.toString()) }.isFailure)
        // A guard with no fields takes the maintainer's defaults.
        val k = org.json.JSONObject(text).apply { getJSONObject("brief").put("guard", org.json.JSONObject()) }
        assertEquals(ModelCard.BriefGuardCard(), ModelCard.parse(k.toString()).brief!!.guard)
    }
}
