package studio.primeminutes.core.reader

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File

/**
 * Issue #11: Prime6 writes Traditional Chinese; a transcript recognised as zh-CN gets its summary and
 * title converted to Simplified (OpenCC t2s), keeping `[m:ss]` / `[h:mm:ss]` citations, `##` headings
 * and line structure, and leaves zh-TW and English text exactly as the user's script setting made it.
 */
@RunWith(RobolectricTestRunner::class) // android.util.Log only (OpenCcConverter)
class OnePassZhCnConversionTest {
    private val converters by lazy {
        val root = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.isDirectory }
        OpenCcConverter.forTest { File(root, it).inputStream() }
    }
    private val t2s: (String) -> String get() = converters.third::convert
    private val s2tw: (String) -> String get() = converters.first::convert

    private val simplifiedTranscript = listOf(
        "[0:05] S1: 大家好，今天我们讨论这个项目的进度和下一步计划安排。",
        "[0:20] S2: 后端的接口已经完成了，前端还需要时间来联调测试。",
    )
    private val traditionalTranscript = listOf(
        "[0:05] S1: 大家好，今天我們討論這個專案的進度和下一步計畫安排。",
        "[0:20] S2: 後端的介面已經完成了，前端還需要時間來聯調測試。",
    )
    private val englishTranscript = listOf(
        "[0:05] S1: Welcome everyone, today we discuss the project schedule and the next steps.",
        "[0:20] S2: The backend interfaces are done, the frontend still needs integration time.",
    )

    private val minutesTw = """
        ## 專案進度 [0:05]

        後端的介面已經完成 [0:20]，前端還需要時間聯調 [1:02:03]。

        ## 決定；待辦

        會後由我來跟進測試環節 [12:07]。 [[1]]
    """.trimIndent()

    private fun policy(transcript: List<String>) = SummaryScriptPolicy(configured = s2tw, simplified = { t2s }).apply { observe(transcript) }

    @Test fun `zh-CN transcript converts minutes to Simplified keeping anchors and headings`() {
        val out = policy(simplifiedTranscript).convert(minutesTw)
        // structural invariants, independent of the vocabulary OpenCC picks
        assertEquals(anchors(minutesTw), anchors(out))
        assertEquals(minutesTw.lines().map { it.trim().startsWith("## ") }, out.lines().map { it.trim().startsWith("## ") })
        assertEquals(minutesTw.lines().size, out.lines().size)
        assertEquals("会后由我来跟进测试环节 [12:07]。 [[1]]", out.lines().last())
        assertEquals(0, out.count { it in "專後際聯測讓時" })
    }

    @Test fun `t2s keeps timestamp citations and headings exactly`() {
        val s = "## 會議決定 [0:05][1:02:03]\n\n我們討論了 [9:59]。\n\n##計畫"
        val out = t2s(s)
        assertEquals(anchors(s), anchors(out))
        assertEquals(listOf("## 会议决定 [0:05][1:02:03]", "", "我们讨论了 [9:59]。", "", "##计划").toList(), out.lines())
    }

    @Test fun `title is converted for zh-CN`() {
        assertEquals("项目进度会议", policy(simplifiedTranscript).convert("項目進度會議"))
    }

    @Test fun `zh-TW transcript goes through the configured converter only`() {
        val p = policy(traditionalTranscript)
        assertEquals(TranscriptLanguage.ZH_TW, p.language)
        assertEquals(minutesTw, p.convert(minutesTw))   // already Traditional: s2tw leaves it
        val identity = SummaryScriptPolicy(configured = null, simplified = { t2s }).apply { observe(traditionalTranscript) }
        assertEquals(minutesTw, identity.convert(minutesTw))
    }

    @Test fun `English transcript is a strict no-op`() {
        val p = SummaryScriptPolicy(configured = null, simplified = { t2s }).apply { observe(englishTranscript) }
        assertEquals(TranscriptLanguage.EN, p.language)
        val en = "## Roadmap [0:05]\n\nThe team agreed on the plan [1:02:03].\n\n## Actions"
        assertEquals(en, p.convert(en))
        assertEquals("Weekly sync", p.convert("Weekly sync"))
    }

    @Test fun `too little text leaves the setting in charge`() {
        val p = SummaryScriptPolicy(configured = null, simplified = { t2s }).apply { observe(listOf("你好")) }
        assertEquals(minutesTw, p.convert(minutesTw))
    }

    @Test fun `zh-CN twice is idempotent`() {
        val p = policy(simplifiedTranscript)
        val once = p.convert(minutesTw)
        assertEquals(once, p.convert(once))
    }

    private fun anchors(s: String) = Regex("""\[[\d:]+]|\[\[\d+]]|^##""", RegexOption.MULTILINE).findAll(s).map { it.value }.toList()
}
