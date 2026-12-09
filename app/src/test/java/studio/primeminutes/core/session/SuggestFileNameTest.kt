package studio.primeminutes.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SuggestFileNameTest {

    @Test
    fun prime6ThreeClauseTitlesPreserveReadableCjk() {
        val t1 = "辦公室搬遷規劃與新辦公室佈置；檔案管理與流程優良；預算控制在五萬元以內"
        assertEquals(
            "辦公室搬遷規劃與新辦公室佈置_檔案管理與流程優良_預算控制在五萬元以內.pdf",
            PrimeMinutesSession.suggestFileName(t1, "pdf")
        )

        val t2 = "辦公室搬遷與新空間規劃：新辦公室預計三月七日搬家並於三月三日正式上班；預"
        assertEquals(
            "辦公室搬遷與新空間規劃_新辦公室預計三月七日搬家並於三月三日正式上班_預.docx",
            PrimeMinutesSession.suggestFileName(t2, "docx")
        )
    }

    @Test
    fun mixedPunctuationReplacedCleanlyWithoutUglyRuns() {
        val title = """Q3: / \ * ? " < > | ； ： 「預算」 《報告》"""
        assertEquals("Q3_預算_報告.pdf", PrimeMinutesSession.suggestFileName(title, "pdf"))
    }

    @Test
    fun pathTraversalAndLeadingDotsNeutralized() {
        assertEquals("a_b.pdf", PrimeMinutesSession.suggestFileName("../a/b", "pdf"))
        assertEquals("hidden.pdf", PrimeMinutesSession.suggestFileName(".hidden", "pdf"))
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName("..", "pdf"))
        assertEquals("a_b.pdf", PrimeMinutesSession.suggestFileName("a..b", "pdf"))
    }

    @Test
    fun controlCharsNullAndNewlinesStripped() {
        val title = "Hello\u0000World\nLine2\r\tEnd\u001F\u007F"
        assertEquals("Hello_World_Line2_End.m4a", PrimeMinutesSession.suggestFileName(title, "m4a"))
    }

    @Test
    fun windowsReservedDeviceNamesFallback() {
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName("CON", "pdf"))
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName("nul", "pdf"))
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName("COM1.pdf", "pdf"))
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName("LPT9", "pdf"))
    }

    @Test
    fun blankAndAllPunctuationFallback() {
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName(null, "pdf"))
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName("", "pdf"))
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName("   \t\n ", "pdf"))
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName("；：！？「」『』《》、，。", "pdf"))
    }

    @Test
    fun hundredCharCjkAndSurrogatePairsRespectByteCapWithoutSplittingCodepoints() {
        val cjk100 = "會".repeat(100)
        val outCjk = PrimeMinutesSession.suggestFileName(cjk100, "pdf")
        val stemCjk = outCjk.removeSuffix(".pdf")
        assertTrue(stemCjk.length <= 60)
        assertTrue(stemCjk.toByteArray(Charsets.UTF_8).size <= 180)
        assertEquals("會".repeat(60), stemCjk)

        // Supplementary CJK / emoji (2 UTF-16 code units, 4 UTF-8 bytes each) at the boundary
        val prefix = "a".repeat(59)
        val withSurrogateAtBoundary = prefix + "\uD840\uDC00" + "tail"
        val outSurrogate = PrimeMinutesSession.suggestFileName(withSurrogateAtBoundary, "pdf")
        val stemSurrogate = outSurrogate.removeSuffix(".pdf")
        assertEquals(prefix, stemSurrogate)
        assertFalse(stemSurrogate.any { Character.isHighSurrogate(it) || Character.isLowSurrogate(it) })
        assertTrue(stemSurrogate.toByteArray(Charsets.UTF_8).size <= 180)
    }

    @Test
    fun nfdLatinAndJapaneseVoicedKanaNormalizeToNfc() {
        assertEquals("Café_résumé.pdf", PrimeMinutesSession.suggestFileName("Cafe\u0301 re\u0301sume\u0301", "pdf"))
        assertEquals("ブログ.pdf", PrimeMinutesSession.suggestFileName("フ\u3099ロク\u3099", "pdf"))
    }

    @Test
    fun thaiCombiningMarksPreserved() {
        assertEquals("ประชุมสวัสดี.pdf", PrimeMinutesSession.suggestFileName("ประชุมสวัสดี", "pdf"))
    }

    @Test
    fun pureAndOrphanCombiningMarksHandledSafely() {
        assertEquals("primeminutes_session.pdf", PrimeMinutesSession.suggestFileName("\u0301\u0301", "pdf"))
        assertEquals("abc.pdf", PrimeMinutesSession.suggestFileName(":\u0301abc", "pdf"))
    }

    @Test
    fun graphemeClusterBoundaryTruncationNeverSplitsBaseAndCombiningMark() {
        // Thai "วั" (U+0E27 + U+0E31 = 2 UTF-16 chars, 6 UTF-8 bytes) straddling 60-char cap
        val prefix59 = "a".repeat(59)
        val thaiCluster = "\u0E27\u0E31"
        val out = PrimeMinutesSession.suggestFileName(prefix59 + thaiCluster + "tail", "pdf")
        val stem = out.removeSuffix(".pdf")
        assertEquals(prefix59, stem)
        assertTrue(stem.length <= 60)
        assertTrue(stem.toByteArray(Charsets.UTF_8).size <= 180)
    }
}
