package studio.primeminutes.core.reader

import org.junit.Assert.assertEquals
import org.junit.Test
import studio.primeminutes.core.config.AppLanguage
import studio.primeminutes.core.events.TranscriptEvent.Utterance
import studio.primeminutes.core.events.TranscriptEvent.UtteranceSnapshot
import studio.primeminutes.core.text.ChineseScript

class SummaryScriptPolicyTest {
    private fun u(i: Int, text: String) = Utterance(i, text, i * 10.0, i * 10.0 + 9, 0)
    private val up: (String) -> String = { "↑$it" }
    private val policy get() = SummaryScriptPolicy(configured = { "T$it" }, simplified = { up })

    private val cn = "今天我们讨论这个项目的进度和下一步计划安排，后端接口已经完成。"
    private val tw = "今天我們討論這個專案的進度和下一步計畫安排，後端介面已經完成。"

    @Test fun `live snapshots follow a single utterance growing in place`() {
        val p = policy
        p.observeLive(UtteranceSnapshot(listOf(u(0, "你好")), stable = 0))
        assertEquals(TranscriptLanguage.EN, p.language)                       // too little to tell
        p.observeLive(UtteranceSnapshot(listOf(u(0, "你好，$cn")), stable = 0))   // same size, longer text
        assertEquals(TranscriptLanguage.ZH_CN, p.language)
        assertEquals("↑x", p.convert("x"))
    }

    @Test fun `stable prefix is counted once and the tail rescanned`() {
        val p = policy
        val utts = (0 until 50).map { u(it, if (it < 40) tw else cn) }
        p.observeLive(UtteranceSnapshot(utts.take(40), stable = 39))
        assertEquals(TranscriptLanguage.ZH_TW, p.language)
        // 10 Simplified lines still in the live tail do not outvote 40 stable Traditional ones
        p.observeLive(UtteranceSnapshot(utts, stable = 40))
        assertEquals(TranscriptLanguage.ZH_TW, p.language)
        assertEquals("Tx", p.convert("x"))
        // the transcript is revised downwards (stable moves back): counted again from scratch
        p.observeLive(UtteranceSnapshot(utts.takeLast(10), stable = 5))
        assertEquals(TranscriptLanguage.ZH_CN, p.language)
    }

    @Test fun `complete observation replaces the live one`() {
        val p = policy
        p.observeLive(UtteranceSnapshot(listOf(u(0, cn)), stable = 1))
        assertEquals(TranscriptLanguage.ZH_CN, p.language)
        p.observe(listOf(tw))
        assertEquals(TranscriptLanguage.ZH_TW, p.language)
    }

    @Test fun `a Simplified session is kept Simplified unless 繁體中文 was chosen explicitly`() {
        val trad = ChineseScript.TRADITIONAL
        val simp = ChineseScript.SIMPLIFIED
        for (ui in listOf(AppLanguage.AUTO, AppLanguage.EN)) {
            assertEquals(simp, SummaryScriptPolicy.scriptFor(trad, ui, TranscriptLanguage.ZH_CN))
        }
        assertEquals(trad, SummaryScriptPolicy.scriptFor(trad, AppLanguage.ZH_TW, TranscriptLanguage.ZH_CN))
        assertEquals(trad, SummaryScriptPolicy.scriptFor(trad, AppLanguage.AUTO, TranscriptLanguage.ZH_TW))
        assertEquals(trad, SummaryScriptPolicy.scriptFor(trad, AppLanguage.AUTO, TranscriptLanguage.EN))
        assertEquals(simp, SummaryScriptPolicy.scriptFor(simp, AppLanguage.ZH_CN, TranscriptLanguage.ZH_TW))
    }
}
