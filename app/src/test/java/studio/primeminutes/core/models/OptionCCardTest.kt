package studio.primeminutes.core.models

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.llm.DecodeControls
import studio.primeminutes.core.llm.NativeSampler
import studio.primeminutes.core.reader.OptionC
import studio.primeminutes.core.reader.RestartGuard

/** SamplerProfile v2.1 (Prime6 v2 Option C RC2) read from the published `sampler_profile.json` as a card's sampler section. */
class OptionCCardTest {
    private fun resource(path: String) = checkNotNull(javaClass.getResourceAsStream(path)).use { it.readBytes().toString(Charsets.UTF_8) }

    private val card: ModelCard by lazy { ModelCard.parse(resource("/model_cards/prime6-v2-rc2.json")) }

    @Test fun cardReadsThePublishedProfileVerbatim() {
        val s = card.sampler
        assertEquals(0f, s.temp)
        assertTrue(s.chain)
        assertEquals(1.05f, s.repeatPenalty); assertEquals(256, s.repeatLastN)
        assertEquals(0.8f, s.dryMultiplier); assertEquals(1.75f, s.dryBase); assertEquals(2, s.dryAllowedLength); assertEquals(512, s.dryLastN)
        assertEquals(listOf("\n", ":", "\"", "*", "##"), s.dryBreakers)
        assertEquals(30f, s.softcap); assertEquals(0.05f, s.minP); assertEquals(1024, s.historyPromptTail); assertEquals(1, s.seed)
        val v = s.v21!!
        assertTrue(v.exemptRepeat && v.scriptBan && v.lineGuard)
        assertEquals(3, v.kanaBanBelow)
        assertEquals(68, v.dividerIds.size)                       // the server log: divider_ids=68
        assertEquals(1040, v.dividerIds.first())
        val op = card.onePass!!
        assertEquals(RestartGuard.Mode.V2_1, op.restartGuard)
        assertEquals(ModelCard.PostProc.V2_NOCAP, op.postProc)
        assertEquals(3000, op.maxTokens)
        assertEquals(setOf(1, 106), card.template.stopIds)
        assertEquals(setOf(1408, 11722), op.banSectionAfterPlan)
        assertEquals(6, op.maxTopics)
    }

    /** The shipped cards read exactly as before: no v2.1, no guard, the default post-processing. */
    @Test fun shippedCardsAreUntouched() {
        for (id in listOf(LlmRegistry.PRIME6_ID, LlmRegistry.PRIME6_2GB_ID)) {
            val c = LlmRegistry.byId(id).card
            assertNull(c.sampler.v21)
            assertEquals(RestartGuard.Mode.NONE, c.onePass!!.restartGuard)
            assertEquals(ModelCard.PostProc.DEFAULT, c.onePass!!.postProc)
        }
    }

    /** The RC2 card's prompt is the Prime6 prompt (byte-identical to the reference's RD_SFT_NL=1 RD_NOEX=1 plan prompt). */
    @Test fun promptIsPrime6s() {
        assertEquals(LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID).card.onePass!!.prompt, card.onePass!!.prompt)
        assertEquals(LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID).card.title.prompt, card.title.prompt)
        assertFalse(card.onePass!!.prompt.contains(Regex("[\u3040-\u30ff]")))   // the prompt holds no Kana: the Kana ban counts the transcript
    }

    @Test fun nativeSamplerFeatures() {
        val p = card.sampler
        val brk = { _: String -> intArrayOf(7, 3) }
        val ns = NativeSampler.of(p, 0f, 1, setOf(1, 106), DecodeControls(minProseChars = 996, kanaBan = true), { _ -> intArrayOf(9, 3) }, brk)
        assertEquals(NativeSampler.FEATURE_EXEMPT or NativeSampler.FEATURE_SCRIPT_BAN or NativeSampler.FEATURE_KANA_BAN or NativeSampler.FEATURE_DIVIDER_BAN, ns.features)
        assertEquals(996, ns.minProse)
        assertEquals(9, ns.i.size)
        assertArrayEquals(intArrayOf(3, 7, 9), ns.breakers)       // single characters by piece, `##` by substring, merged
        val none = NativeSampler.of(p, 0f, 1, emptySet(), DecodeControls(), { _ -> IntArray(0) }, brk)
        assertEquals(0, none.minProse)
        assertEquals(NativeSampler.FEATURE_EXEMPT or NativeSampler.FEATURE_SCRIPT_BAN or NativeSampler.FEATURE_DIVIDER_BAN, none.features)
    }

    /** `min_prose` of onepass_v2_1.py: max(850, min(1480, int(0.74 x max(1150, min(2000, int(0.080 x cjk + 640)))))). */
    @Test fun minProse() {
        assertEquals(851, OptionC.minProse(0))             // target_min 1150 -> int(0.74 x 1150) = 851
        assertEquals(851, OptionC.minProse(6000))
        assertEquals(996, OptionC.minProse(8842))           // ivod_17061__p0: the reference's v2_meta min_prose 996, target_min 1347
        assertEquals(1480, OptionC.minProse(30000))
        assertEquals(1347, maxOf(1150, minOf(2000, (0.080 * 8842 + 640).toInt())))
    }

    @Test fun bodyChars() {
        assertEquals(8, OptionC.bodyChars("# 計畫：甲（0:00–1:00）\n\n## 甲\n內容 [0:10]。\n"))
        assertEquals(0, OptionC.bodyChars(""))
    }
}
