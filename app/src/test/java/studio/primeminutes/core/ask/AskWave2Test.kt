package studio.primeminutes.core.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.library.SessionLibrary
import java.io.File

class AskWave2Test {
    private fun entry(id: String) = SessionLibrary.Entry(id, File("/tmp/$id"), id, 0L, 900, SessionLibrary.Status.DONE)
    private fun x(id: String, sec: Int, text: String, a: Int = sec, score: Float = 0f) =
        AskEngine.Excerpt(entry(id), sec, text, score, sec.toDouble(), a = a, b = a)

    /** The generic and shipped starter questions of both languages. */
    private val generic = listOf(
        "预算是谁负责的？", "最近做了哪些决定？", "这场会议决定了什么？", "接下来谁要做什么？", "提到了哪些日期或金额？",
        "最近的会议决定了什么？", "还有哪些事情要做？", "哪场会议谈到预算？",
        "預算是誰負責的？", "最近做了哪些決定？", "這場會議決定了什麼？", "接下來誰要做什麼？", "提到了哪些日期或金額？",
        "最近的會議決定了什麼？", "還有哪些事情要做？", "哪場會議談到預算？",
        "What was decided?", "Who has to do what next?", "Which dates or amounts were mentioned?", "What was decided recently?",
        "What still needs to be done?", "Which meeting talked about the budget?", "What topics keep coming up?",
    )
    private val filler = listOf("天氣很好", "午餐訂便當", "Something else entirely", "再說一次", "好的沒問題", "收到", "OK then", "散會")

    @Test fun genericQuestionsHaveNoAnchor() {
        // Each question is itself a passage, so any word it failed to drop would be a "rare name".
        val anchors = generic.mapNotNull { q -> AskRanking.anchor(q.lowercase(), listOf(q.lowercase()) + filler)?.let { q to it } }
        assertEquals(emptyList<Pair<String, String>>(), anchors)
    }

    @Test fun rareNamesAndIdentifiersStayAnchors() {
        assertEquals("轟趴館", AskRanking.anchor("轟趴館大約要多少錢？", listOf("地點定在轟趴館") + filler))
        assertEquals("litert", AskRanking.anchor("litert 的預算是多少？", listOf("we ship litert next week") + filler))
        assertNull("a part of a word is not the identifier", AskRanking.anchor("what about litert?", listOf("the literture list") + filler))
    }

    @Test fun routedMeetingsAreTriedFirst() {
        val far = x("far", 10, "轟趴館已經訂了")
        val near = x("near", 20, "轟趴館的訂金")
        val other = x("near", 30, "午餐訂便當")
        val ranked = listOf(other, far, near) + List(8) { x("near", 40 + it, filler[it]) }
        val out = AskRanking.anchored("轟趴館多少錢", ranked, emptyList(), { it }) { it.entry.id == "near" }
        assertEquals(near, out.first())
        val none = ranked.filterNot { it === near }
        assertEquals("nothing routed holds it", far, AskRanking.anchored("轟趴館多少錢", none, emptyList(), { it }) { it.entry.id == "near" }.first())
    }

    @Test fun mixedQuestionsKeepTheirLanguage() {
        assertFalse(AskRanking.englishQuestion("LiteRT 的預算是多少？"))
        assertFalse(AskRanking.englishQuestion("LiteRT 的预算是多少？"))
        assertTrue(AskRanking.englishQuestion("What did 王小明 say about the budget?"))
        assertTrue(AskRanking.englishQuestion("Which dates or amounts were mentioned?"))
    }

    @Test fun keywordListJoinsEnglishQuestionsOnlyOverMostlyEnglishPassages() {
        assertTrue(AskRanking.usesKeywords(english = false, densePassages = listOf("中文")))
        assertTrue(AskRanking.usesKeywords(english = true, densePassages = listOf("english", "also english", "中文")))
        assertFalse(AskRanking.usesKeywords(english = true, densePassages = listOf("中文", "english")))
        assertTrue(AskRanking.usesKeywords(english = true, densePassages = emptyList()))
    }

    @Test fun notesStayWithinTheirShare() {
        val notes = List(3) { x("m", it, "n$it word word word word word word word word word", a = -1) }
        val chunk = x("m", 100, "a transcript passage", a = 100)
        val p = AskEngine.Retrieval(budgetTokens = 400, noteShare = AskRanking.EN_NOTE_SHARE)
        val out = AskEngine.select(notes + chunk, p, { it.split(' ').size }, null)
        // The transcript gets first call; what it leaves unused goes back to the skipped notes.
        assertEquals(listOf(notes[0], chunk, notes[1], notes[2]), out)
        val full = AskEngine.select(notes + chunk, p.copy(budgetTokens = 80), { it.split(' ').size }, null)
        assertTrue("a note past its share never displaces the transcript", chunk in full)
    }

    @Test fun anUncitedPassageOfTheSameMinuteStaysListed() {
        val cited = x("m", 725, "first")
        val other = x("m", 760, "second")
        assertEquals(listOf(other), AskCitations.uncited(listOf(cited, other), listOf(cited)))
    }

    @Test fun onlyAPromptBeyondTheContextIsTooLong() {
        assertTrue(AskCitations.overflows(4096, 4096))
        assertFalse(AskCitations.overflows(100, 4096))
        assertFalse("a closed model is not an overflow", AskCitations.overflows(100, 0))
    }

    @Test fun boldMarkersBecomeRuns() {
        assertEquals(listOf("a " to false, "b" to true, " c" to false), AskCitations.boldRuns("a **b** c", false))
        assertEquals("a b", AskCitations.pairedBold("a **b"))
        assertEquals("a **b**", AskCitations.pairedBold("a **b**"))
    }

    @Test fun theEstimateStartsOverForAnotherJob() {
        val eta = EtaEstimator()
        assertNull(eta.add(0.1f, 0))
        assertEquals(2, eta.add(0.8f, 10_000))
        assertNull("above the first job's start, below its last fraction", eta.add(0.15f, 11_000))
    }
}
