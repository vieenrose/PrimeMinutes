package studio.primeminutes.core.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.events.TranscriptEvent.Utterance
import studio.primeminutes.core.models.ChatTemplate
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.models.SamplerProfile
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File
import java.util.concurrent.Executors

/**
 * Issue #11 end to end on a fake model: [OnePassLane] + [SummaryStreamSanitizer] + [SummaryScriptPolicy] with the real
 * OpenCC dictionaries. The model writes Traditional Chinese; a zh-CN transcript gets Simplified streamed blocks, part
 * minutes, merged summary and title, and a part never mixes scripts even if the language is re-read mid-part.
 */
@RunWith(RobolectricTestRunner::class)
class OnePassLaneScriptTest {
    private val converters by lazy {
        val root = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.isDirectory }
        OpenCcConverter.forTest { File(root, it).inputStream() }
    }
    private val tradOnly = "專後際聯測讓時項介"   // would only appear in unconverted Traditional minutes
    private val simpTranscript = (0 until 6).map { Utterance(it, "今天我们讨论这个项目的进度和下一步计划安排，后端接口已经完成第${it}项。", it * 10.0, it * 10.0 + 9, it % 2) }

    private val reply = "## 專案進度 [0:10]\n\n後端的介面已經完成 [0:20]，前端還需要時間聯調 [0:30]。\n\n## 決定\n\n會後由我來跟進測試環節 [0:40]。\n\n" +
        "測試完成之後再讓大家確認結果，時間排在下週。".repeat(8)

    /** Streams the reply in small pieces (the sanitizer reads them) and runs [midPart] after the first piece. */
    private class Llm(private val reply: String, private val midPart: () -> Unit = {}) : ReaderLlm {
        override val template: ChatTemplate = LlmRegistry.ALL.first().template
        private val seq = StringBuilder()
        private var calls = 0
        override fun tokenize(text: String, special: Boolean) = IntArray(text.length) { text[it].code }
        override fun append(tokens: IntArray): Int { seq.append(String(CharArray(tokens.size) { tokens[it].toChar() })); return seq.length }
        override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String = generate(onToken) + stop
        override fun generateWith(maxTokens: Int, stop: String, sampler: SamplerProfile, ban: Set<Int>, seed: Int, onToken: (String) -> Unit): String =
            generate(onToken) + stop
        private fun generate(onToken: (String) -> Unit): String {
            if (++calls > 1) return "## 專案進度"   // the title call
            reply.chunked(7).forEachIndexed { i, piece -> onToken(piece); if (i == 3) midPart() }
            return reply
        }
        override fun seqLength() = seq.length
        override fun reset() { seq.clear() }
    }

    private class Run(val blocks: MutableList<String>, val parts: MutableList<String>, val res: OnePassLane.Result)

    private fun run(policy: SummaryScriptPolicy, llm: Llm, postProc: ModelCard.PostProc? = null): Run {
        val blocks = ArrayList<String>(); val parts = ArrayList<String>()
        val c = LlmRegistry.byId(LlmRegistry.PRIME6_ID).card
        val card = c.copy(onePass = c.onePass!!.copy(prompt = "讀:\n{transcript}\n寫", partTokens = 0, maxTokens = 2000, minChars = 0, postProc = postProc ?: c.onePass!!.postProc))
        val lane = OnePassLane(
            llm, card, 32768, {}, executor = Executors.newSingleThreadExecutor(),
            partConverter = policy::converter,
            onPartialBlock = { _, settled, tail, _ -> blocks += settled; blocks += tail },
            onPartCompleted = { _, _, clean -> parts += clean },
        )
        lane.start(); lane.feedAll(simpTranscript)
        val res = runBlocking { lane.finish(simpTranscript, withTitle = true) }
        lane.close()
        return Run(blocks, parts, res)
    }

    private fun hasTrad(s: String) = s.any { it in tradOnly }

    @Test fun `zh-CN transcript streams, completes and merges in Simplified with citations kept`() {
        val policy = SummaryScriptPolicy({ converters.first.convert(it) }, { { converters.third.convert(it) } })
        policy.observe(simpTranscript.map { it.text })
        assertEquals(TranscriptLanguage.ZH_CN, policy.language)
        val r = run(policy, Llm(reply))
        assertTrue(r.blocks.any { it.isNotBlank() })
        assertTrue(r.blocks.joinToString("\n"), r.blocks.none(::hasTrad))
        assertEquals(1, r.parts.size)
        assertTrue(r.parts[0], !hasTrad(r.parts[0]) && "## 专案进度 [0:10]" in r.parts[0] && "[0:20]" in r.parts[0] && "[0:40]" in r.parts[0])
        // merged summary and title: the lane returns the model's text, the worker converts it with the policy
        val minutes = policy.convert(r.res.minutes!!)
        assertTrue(minutes, !hasTrad(minutes) && minutes.lines().count { it.startsWith("## ") } == 2)
        assertEquals("专案进度", policy.convert(r.res.title!!))
    }

    @Test fun `a language re-read mid-part cannot mix scripts inside the part`() {
        val policy = SummaryScriptPolicy({ it }, { { converters.third.convert(it) } })
        // Traditional-only text so far: the part starts with the setting's (identity) converter...
        policy.observe(listOf("今天我們討論這個專案的進度和下一步計畫安排，後端介面已經完成。"))
        // ...and the transcript turns out Simplified in the middle of the generation.
        val r = run(policy, Llm(reply) { policy.observe(simpTranscript.map { it.text }) })
        assertEquals(TranscriptLanguage.ZH_CN, policy.language)
        // the whole part stayed in the script it started with (Traditional): no block is Simplified
        assertTrue(r.blocks.joinToString("\n"), r.blocks.any { "專案" in it || "後端" in it })
        assertTrue(r.blocks.none { "项" in it || "后端" in it })
        assertTrue(r.parts.single().contains("專案"))
        // the final merged summary is converted once, with the language known at the end
        assertTrue(!hasTrad(policy.convert(r.res.minutes!!)))
    }

    @Test fun `zh-TW and English transcripts leave the minutes exactly as the setting makes them`() {
        for (texts in listOf(listOf("今天我們討論這個專案的進度和下一步計畫安排，後端介面已經完成。"),
            listOf("Today we discuss the project schedule and the next steps for the backend interfaces."))) {
            val policy = SummaryScriptPolicy(null, { { converters.third.convert(it) } })
            policy.observe(texts)
            val r = run(policy, Llm(reply))
            assertTrue(r.blocks.any { "專案" in it })
            assertEquals(r.res.minutes, policy.convert(r.res.minutes!!))
        }
    }

    @Test fun `the model's private notes reach neither the completed part nor the saved minutes`() {
        val v = org.json.JSONObject(checkNotNull(javaClass.getResourceAsStream("/self_note_vectors.json")).use { it.readBytes().toString(Charsets.UTF_8) })
        val sample = v.getJSONArray("cases").getJSONObject(0)
        for (post in ModelCard.PostProc.values()) {
            val r = run(SummaryScriptPolicy(null, { { it } }), Llm(sample.getString("in")), post)
            assertTrue("the model streamed them", r.blocks.any { "（註：" in it })
            for (text in listOf(r.parts.single(), r.res.minutes!!)) {
                assertTrue("$post $text", "（註：" !in text && "計畫：" !in text)
                assertTrue("$post $text", text.replace(" [3:31:06]", "").endsWith("一週內書面答覆。"))
            }
        }
    }
}
