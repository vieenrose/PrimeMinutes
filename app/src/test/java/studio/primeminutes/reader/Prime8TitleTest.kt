package studio.primeminutes.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.models.ChatTemplate
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.models.SamplerProfile
import studio.primeminutes.core.reader.BriefGuard
import studio.primeminutes.core.reader.BriefWriter
import studio.primeminutes.core.reader.GenerationGuard
import studio.primeminutes.core.reader.ReaderLlm

class Prime8TitleTest {
    private val prime8 = LlmRegistry.byId(LlmRegistry.PRIME8_ID).card

    private class RecordingLlm(
        override val template: ChatTemplate,
        private val replies: ArrayDeque<String>,
    ) : ReaderLlm {
        val events = mutableListOf<String>()
        val appendedPrompts = mutableListOf<String>()

        override fun seqLength(): Int = 0

        override fun tokenize(text: String, special: Boolean): IntArray =
            text.toByteArray(Charsets.UTF_8).map { it.toInt() and 0xFF }.toIntArray()

        override fun append(tokens: IntArray): Int {
            appendedPrompts += String(tokens.map { it.toByte() }.toByteArray(), Charsets.UTF_8)
            events += "append:${tokens.size}"
            return 0
        }

        override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String {
            events += "gen"
            return replies.removeFirstOrNull() ?: ""
        }

        override fun generateWith(
            maxTokens: Int,
            stop: String,
            sampler: SamplerProfile,
            ban: Set<Int>,
            seed: Int,
            onToken: (String) -> Unit,
        ): String {
            events += "genWith"
            return replies.removeFirstOrNull() ?: ""
        }

        override fun generateGuarded(
            maxTokens: Int,
            stop: String,
            sampler: SamplerProfile,
            guard: GenerationGuard,
            seed: Int,
            onToken: (String) -> Unit,
        ): String {
            events += "genGuarded"
            return replies.removeFirstOrNull() ?: ""
        }

        override fun reset() {
            events += "reset"
        }

        override fun resetCache() {
            events += "resetCache"
        }
    }

    @Test
    fun sharedPrefixMatchesByteForByteBetweenTitleAndBrief() {
        val transcript = "[0:05] S1: 我們今天討論產品發布時程與預算。"
        val titlePrompt = prime8.withHeader(prime8.title.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, transcript))
        val briefPrompt = prime8.withHeader(prime8.brief!!.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, transcript))
        val sharedPrefix = "${prime8.systemHeader}[逐字稿]\n$transcript\n[任務: "
        assertTrue(titlePrompt.startsWith(sharedPrefix))
        assertTrue(briefPrompt.startsWith(sharedPrefix))
        assertEquals(titlePrompt.substring(0, sharedPrefix.length), briefPrompt.substring(0, sharedPrefix.length))
    }

    @Test
    fun swaSnapshotsParsedOnBriefCard() {
        assertEquals(4, prime8.brief!!.swaSnapshots)
    }

    @Test
    fun writeRunsTitleFirstAndReusesKvPrefixWithoutResetCacheBetweenCalls() {
        val llm = RecordingLlm(prime8.template, ArrayDeque(listOf("產品發布時程會議\n", "## 重點摘要\n[00:05] 討論產品發布時程。")))
        val writer = BriefWriter(llm, prime8, ctx = 4096)
        val res = writer.write("[0:05] S1: 討論產品發布時程。", withTitle = true)

        assertEquals("產品發布時程會議", res.title)
        assertTrue(res.brief!!.contains("討論產品發布時程"))
        assertEquals(2, llm.appendedPrompts.size)
        assertTrue(llm.appendedPrompts[0].contains("全場會議標題"))
        assertTrue(llm.appendedPrompts[1].contains("精簡執行簡報500字"))
        // resetCache() is called BEFORE title, and ONLY reset() (no resetCache()) between title and brief.
        val firstAppendIdx = llm.events.indexOfFirst { it.startsWith("append:") }
        assertEquals("resetCache", llm.events[firstAppendIdx - 1])
        val genIdx = llm.events.indexOf("gen")
        val secondAppendIdx = llm.events.lastIndexOf(llm.events.last { it.startsWith("append:") })
        val between = llm.events.subList(genIdx + 1, secondAppendIdx)
        assertEquals(listOf("reset"), between)
    }

    @Test
    fun writeFallsBackWhenTitleFitsCtxButBriefDoesNot() {
        val transcript = "[0:05] S1: 討論產品發布時程。"
        val titleToksSize = RecordingLlm(prime8.template, ArrayDeque()).tokenize(
            prime8.template.userFirst + prime8.withHeader(prime8.title.prompt.replace(ModelCard.OnePassCard.TRANSCRIPT, transcript)) + prime8.template.p2,
            false,
        ).size
        // ctx fits title (maxTokens=35) but NOT brief (maxTokens=700)
        val tightCtx = titleToksSize + prime8.title.maxTokens + 16
        val llm = RecordingLlm(prime8.template, ArrayDeque())
        val res = BriefWriter(llm, prime8, ctx = tightCtx).write(transcript, withTitle = true)
        assertNull(res.brief)
        assertNull(res.title)
    }

    @Test
    fun longTranscriptFallsBackToLongPromptWithStrippedOutline() {
        val longTranscript = "[0:01] S1: " + "長篇逐字稿內容".repeat(100)
        val llm = RecordingLlm(prime8.template, ArrayDeque(listOf("預算與結論會議")))
        val writer = BriefWriter(llm, prime8, ctx = 400)
        val outline = BriefWriter.briefOutline("## 會議摘要\n[00:05] 討論 C# 與 #1 預算\n[1:02:03] ## 結論：通過")
        assertEquals("會議摘要\n討論 C# 與 #1 預算\n結論：通過", outline)

        val title = writer.title(longTranscript, outline)
        assertEquals("預算與結論會議", title)
        assertTrue(llm.appendedPrompts.last().contains("[會議摘要彙整]\n$outline"))
    }

    @Test
    fun postProcessingStripsQuotesTimestampsHeadingsAndCapsLength() {
        val tc = prime8.title
        assertEquals("產品發布會議", tc.clean("  ## [00:12] 會議標題: 「『產品發布會議』」  \nextra line"))
        assertEquals("第三季產品規劃", tc.clean("會議標題：「[00:12] ## 第三季產品規劃」"))
        assertEquals("產品發布會議", tc.clean("《“產品發布會議”》"))
        assertEquals("產品發布會議", tc.clean("'產品發布會議'"))
        assertEquals("產品發布會議", tc.clean("‘產品發布會議’"))
        // 20-char cap for CJK
        assertEquals("一二三四五六七八九十一二三四五六七八九十", tc.clean("一二三四五六七八九十一二三四五六七八九十甲乙丙丁"))
        // English title > 20 chars but <= 10 words stays intact; 12-word EN title trims to 10 words
        assertEquals("Q3 Product Roadmap Review Strategy", tc.clean("Q3 Product Roadmap Review Strategy"))
        assertEquals(
            "One two three four five six seven eight nine ten",
            tc.clean("One two three four five six seven eight nine ten eleven twelve"),
        )
        assertNull(tc.clean("abc")) // under minChars=4
    }
}
