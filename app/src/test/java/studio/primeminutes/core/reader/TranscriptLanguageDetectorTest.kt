package studio.primeminutes.core.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.reader.TranscriptLanguage.EN
import studio.primeminutes.core.reader.TranscriptLanguage.ZH_CN
import studio.primeminutes.core.reader.TranscriptLanguage.ZH_TW

class TranscriptLanguageDetectorTest {
    private fun lang(vararg lines: String) = TranscriptLanguageDetector.detect(lines.toList())

    @Test fun `pure Simplified is zh-CN`() {
        assertEquals(ZH_CN, lang(
            "[0:05] S1: 大家好，今天我们讨论一下这个项目的进度和下一步计划。",
            "[0:20] S2: 后端的接口已经完成了，前端还需要时间来联调。",
            "[0:41] S1: 好的，会后我来跟进测试环节。",
        ))
    }

    @Test fun `pure Traditional is zh-TW`() {
        assertEquals(ZH_TW, lang(
            "[0:05] S1: 大家好，今天我們討論一下這個專案的進度和下一步計畫。",
            "[0:20] S2: 後端的介面已經完成了，前端還需要時間來聯調。",
            "[0:41] S1: 好的，會後我來跟進測試環節。",
        ))
    }

    @Test fun `Taiwanese tech meeting with English acronyms stays zh-TW`() {
        assertEquals(ZH_TW, lang(
            "[1:02] S1: 我們這個 sprint 的 API 已經 deploy 到 staging，CI 也跑過了。",
            "[1:15] S2: 好，那 PR review 完之後再 merge 到 main，GPU 的部分要等 SDK 更新。",
            "[1:40] S1: 對，下週三之前要把 QA 的回報整理給大家。",
        ))
    }

    @Test fun `pure English is EN`() {
        assertEquals(EN, lang("[0:05] S1: Let's review the roadmap and decide what ships next quarter.", "[0:30] S2: Sounds good, I will update the plan."))
    }

    @Test fun `English majority with CJK speaker names is EN`() {
        assertEquals(EN, lang(
            "[0:05] 王小明: Thanks everyone for joining, today we cover the release schedule and the open bugs.",
            "[0:30] 李大華: I think we can ship on Friday if QA signs off on the installer.",
        ))
    }

    @Test fun `Simplified meeting with English terms is zh-CN`() {
        assertEquals(ZH_CN, lang("我们的 API 网关需要升级，团队要尽快评估 Kubernetes 的迁移方案，还有监控系统。"))
    }

    @Test fun `shared characters alone give zh-TW`() {
        // no discriminative character: the tie goes to Traditional, the app's main audience
        assertEquals(ZH_TW, lang("大家好我們一起來看看今天的內容"))
    }

    @Test fun `empty and numbers only are EN`() {
        assertEquals(EN, lang(""))
        assertEquals(EN, lang("[0:05] S1: 12345 67.8 90%"))
    }

    @Test fun `long speaker tags and timestamps do not skew the count`() {
        // The label text is English and long; the content is a Traditional sentence.
        val d = TranscriptLanguageDetector()
        repeat(20) { d.add("[12:34:56] Speaker_ProductManager_Alexander: 我們討論這個問題。") }
        assertEquals(ZH_TW, d.language)
        // Stripped: the label contributes no Latin words.
        assertEquals("我們討論這個問題。", TranscriptLanguageDetector.clean("[12:34:56] Speaker_ProductManager_Alexander: 我們討論這個問題。").trim())
        assertEquals("text", TranscriptLanguageDetector.clean("S1: text").trim())
        assertEquals("text", TranscriptLanguageDetector.clean("[0:05] S12: text").trim())
        assertEquals("text", TranscriptLanguageDetector.clean("說話者1：text").trim())
        // A real sentence with a colon is not a label
        assertTrue(TranscriptLanguageDetector.clean("結論：我們同意").contains("結論"))
    }

    @Test fun `URLs and emails are ignored`() {
        val text = "[0:10] S1: 請看 https://example.com/very/long/path/with/many/words/here 和 www.example.org/another/long/link 還有 someone@example.com 這個頁面。"
        val d = TranscriptLanguageDetector().apply { add(text) }
        assertEquals(ZH_TW, d.language)
        assertEquals(EN, lang("See https://example.com/路径/测试 for the details, and please read the document before the meeting."))
    }

    @Test fun `confidence needs a few units`() {
        val d = TranscriptLanguageDetector().apply { add("你好") }
        assertFalse(d.isConfident)
        d.add("今天我们讨论一下这个项目的进度和下一步计划安排")
        assertTrue(d.isConfident)
    }

    @Test fun `incremental add equals one-shot`() {
        val lines = listOf("[0:05] S1: 这个项目进度如何？", "[0:09] S2: 后端已经完成，前端还需要时间。", "[0:20] S1: 好的。")
        val d = TranscriptLanguageDetector().apply { lines.forEach(::add) }
        assertEquals(TranscriptLanguageDetector.detect(lines.joinToString("\n")), d.language)
    }

    @Test fun `stamp then multi-word or bare speaker labels are stripped`() {
        assertEquals("我們討論", TranscriptLanguageDetector.clean("[0:05] Speaker 2: 我們討論").trim())
        assertEquals("好", TranscriptLanguageDetector.clean("[0:05] Alex Chen: 好").trim())
        assertEquals("好", TranscriptLanguageDetector.clean("[0:05] 王小明：好").trim())
        assertEquals("好", TranscriptLanguageDetector.clean("[1:02:03] David Wang: 好").trim())
        // a Chinese meeting with English contact names stays Chinese
        assertEquals(ZH_TW, lang("[0:05] Alex Chen: 好", "[0:09] David Wang: 對", "[0:12] Speaker 2: 我們開始吧大家"))
    }

    @Test fun `URL right after a stamp is stripped whole`() {
        val c = TranscriptLanguageDetector.clean("[0:05] https://example.com/very/long/english/path 看一下")
        assertEquals("看一下", c.trim())
        assertEquals("看一下", TranscriptLanguageDetector.clean("[0:05] www.example.com/a/b 看一下").trim())
    }

    @Test fun `non-speech tags do not count as words`() {
        assertEquals("好", TranscriptLanguageDetector.clean("[0:05] [Music] [Applause] 好").trim())
        assertEquals(ZH_TW, lang("[0:05] [Music] [Applause] [Laughter] 我們開始今天的會議吧大家"))
    }

    @Test fun `single utterance growing in place is observed`() {
        val d = TranscriptLanguageDetector()
        d.add("你好")
        assertFalse(d.isConfident)
        d.add("，今天我们讨论这个项目的进度和下一步计划安排")
        assertTrue(d.isConfident)
        assertEquals(ZH_CN, d.language)
    }

    @Test fun `copy is independent`() {
        val base = TranscriptLanguageDetector().apply { add("今天我們討論這個專案的進度和下一步計畫安排") }
        val tail = base.copy().apply { add("后端接口已经完成。".repeat(10)) }
        assertEquals(ZH_TW, base.language)
        assertEquals(ZH_CN, tail.language)
    }
}
