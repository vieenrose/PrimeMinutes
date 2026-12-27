package studio.primeminutes.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.text.FindReplace
import studio.primeminutes.core.text.FindReplace.Field
import studio.primeminutes.core.text.FindReplace.Source
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File

/** "Find and replace" on text: the same cases as the iPhone's FindReplaceTests.swift. */
@RunWith(RobolectricTestRunner::class) // android.util.Log in the converter
class FindReplaceTest {
    private fun line(t: String) = listOf(Source(Field.TRANSCRIPT, 0, t))
    private fun all(t: String, q: String, r: String, inside: Boolean = false, field: Field = Field.TRANSCRIPT) =
        FindReplace.replace(t, FindReplace.find(listOf(Source(field, 0, t)), q, inside).matches, r)

    @Test fun overlappingMatchesAreTakenOnceFromTheLeft() {
        assertEquals("X哈", all("哈哈哈", "哈哈", "X"))
        assertEquals("XX", all("哈哈哈哈", "哈哈", "X"))
        assertEquals("bXa", all("bana" + "na", "anan", "X", inside = true))
        // The word rule refuses the first "a a" (inside "ba"), not the one that overlaps it.
        assertEquals("ba X", all("ba a a", "a a", "X"))
    }

    @Test fun aReplacementHoldingTheSearchedTextIsNotSearchedAgain() {
        assertEquals("佩佩用佩佩付款", all("佩用佩付款", "佩", "佩佩"))
        assertEquals("Alipay Pay 與 Alipay Pay", all("Alipay 與 Alipay", "alipay", "Alipay Pay"))
    }

    @Test fun anEmptyReplacementDeletes() {
        assertEquals("我們用付款", all("我們用佩付款", "佩", ""))
        assertEquals("", all("佩", "佩", ""))
    }

    @Test fun timeTagsAreNeverTouchedAndMatchesBesideThemAre() {
        val t = "佩[12:34]佩 [1:12:34]，12 [0:12, 3:12] 12。"
        assertEquals("支付寶[12:34]支付寶 [1:12:34]，12 [0:12, 3:12] 12。", all(t, "佩", "支付寶", field = Field.SUMMARY))
        assertEquals("佩[12:34]佩 [1:12:34]，十二 [0:12, 3:12] 十二。", all(t, "12", "十二", inside = true, field = Field.SUMMARY))
        assertEquals("佩[12:34]", all("佩[12:34]", "[", "(", field = Field.SUMMARY))
        assertEquals("a match across the tag's edge", "佩[12:34]", all("佩[12:34]", "佩[", "x", field = Field.SUMMARY))
        assertEquals("a bracketed number is text", "（2025）", all("[2024]", "[2024]", "（2025）"))
    }

    @Test fun speakerMarksOfTheSummaryStay() {
        assertEquals("S1 說 S 級", all("S1 說 S1x", "S1x", "S 級", field = Field.SUMMARY))
        assertEquals("S1 決定", all("S1 決定", "S1", "Mary", field = Field.SUMMARY))
        assertEquals("spoken text has no such marks", "Mary 決定", all("S1 決定", "S1", "Mary"))
    }

    @Test fun latinWordsMatchWholeUnlessAsked() {
        val t = "Ali uses Alipay, ali's ALI4 用Ali付"
        val f = FindReplace.find(line(t), "ali")
        assertEquals(3, f.matches.size); assertEquals(2, f.insideWords)
        assertEquals("Bob uses Alipay, Bob's ALI4 用Bob付", all(t, "ali", "Bob"))
        assertEquals("Bob uses Bobpay, Bob's Bob4 用Bob付", all(t, "ali", "Bob", inside = true))
        assertEquals("accented letters are letters", "café caf", all("café caf", "CAFÉ", "café"))
        assertEquals(1, FindReplace.find(line("café caf"), "caf").matches.size)
        assertEquals("a combining accent belongs to its letter", 0, FindReplace.find(line("cafe\u0301"), "cafe", true).matches.size)
        assertEquals("2024 年 3 個", all("2024 年 2 個", "2", "3"))
    }

    @Test fun letterCaseIsIgnoredAndTheReplacementWrittenAsTyped() {
        assertEquals("iPhone iPhone iPhone", all("IPHONE iphone iPhone", "iphone", "iPhone"))
    }

    @Test fun uncheckedMatchesStay() {
        val t = "佩服他用佩付款，佩很快"
        val ms = FindReplace.find(line(t), "佩").matches
        assertEquals(3, ms.size)
        assertEquals("佩服他用Alipay付款，Alipay很快", FindReplace.replace(t, ms.drop(1), "Alipay"))
        assertEquals(t, FindReplace.replace(t, emptyList(), "Alipay"))
    }

    @Test fun theQueryIsLookedForAsTheScreenWritesIt() {
        val root = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.isDirectory }
        val open: (String) -> java.io.InputStream = { File(root, it).inputStream() }
        val simp = OpenCcConverter.transcriptSimplifiedForTest(open)
        val shown = simp.convert("這個語音識別很準，語音很清楚")   // the open meeting, converted
        val f = FindReplace.findShown(line(shown), "語音", false) { simp.convert(it) }
        assertEquals(2, f.matches.size)
        assertEquals("这个录音识别很准，录音很清楚", FindReplace.replace(shown, f.matches, "录音"))
        // What is on screen as typed wins: no conversion of the query then.
        assertEquals(1, FindReplace.findShown(line("語音"), "語音", false) { error("not needed") }.matches.size)
        assertEquals(0, FindReplace.findShown(line("abc"), "", false) { it }.matches.size)
    }

    @Test fun thePreviewShowsTheMatchOnItsOwnLine() {
        val t = "## 決議\n- **佩**付款上線 [3:20]\n其他"
        val m = FindReplace.find(listOf(Source(Field.SUMMARY, 0, t)), "佩").matches.single()
        assertEquals(FindReplace.Context("", "佩", "付款上線 [3:20]"), FindReplace.context(t, m))
        val long = "一".repeat(100) + "佩二"
        val c = FindReplace.context(long, FindReplace.find(line(long), "佩").matches.single())
        assertEquals("…" + "一".repeat(24), c.before); assertEquals("二", c.after)
    }

    /** Six hours of speech, a line every four seconds, one common character: search and replace at typing speed. */
    @Test fun aSixHourMeetingIsFast() {
        val src = (0 until 5400).map { Source(Field.TRANSCRIPT, it, "我們今天討論佩付款的進度，Alipay 的 API 已經在測試環境 $it 上線了，佩服大家") }
        FindReplace.find(src, "佩")   // warm-up
        val t0 = System.nanoTime()
        val f = FindReplace.find(src, "佩")
        val by = f.matches.groupBy { it.line }
        val out = src.map { FindReplace.replace(it.text, by[it.line].orEmpty(), "支付寶") }
        val ms = (System.nanoTime() - t0) / 1e6
        println("find-replace 6 h: ${src.sumOf { it.text.length }} chars, ${f.matches.size} matches, %.1f ms".format(ms))
        assertEquals(10800, f.matches.size); assertTrue(out.none { "佩" in it })
        assertTrue("$ms ms", ms < 1500)
    }
}
