package studio.primeminutes.core.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskCitationsRankingTest {
    @Test fun malformedNumberedTagsBecomeSingleBrackets() {
        assertEquals("甲[4]乙[4]丙[4]丁[4]", AskCitations.normalize("甲[[4]]乙[[4]丙[4]]丁[4]"))
    }

    @Test fun excerptTagsAreLeftAlone() {
        assertEquals("yes [[m1@90]] no", AskCitations.normalize("yes [[m1@90]] no"))
    }

    @Test fun aRareCjkNameIsTheAnchor() {
        val texts = listOf("尾牙的预算大约是多少", "地点定在轰趴馆", "餐点大约要订多少", "会议时间改到下午")
        assertEquals("轰趴馆", AskRanking.anchor("轰趴馆大约要多少钱", texts))
    }

    @Test fun aQuestionWithoutANameHasNoAnchor() {
        assertNull(AskRanking.anchor("大约要多少钱", listOf("大约要三万元", "地点未定")))
    }

    @Test fun englishIsToldFromChinese() {
        assertTrue(AskRanking.englishQuestion("What did they decide about the budget?"))
        assertFalse(AskRanking.englishQuestion("预算决定了吗"))
    }

    @Test fun englishHitsComeWithTheirNeighbours() {
        val utts = List(10) { if (it == 5) "The marketing budget was approved." else "Something else entirely, number $it." }
        val span = AskRanking.englishSpans("What about the marketing budget?", listOf(utts)).first()
        assertEquals(3, span.a)
        assertEquals(7, span.b)
    }

    @Test fun timeLeftNeedsMeasuredProgress() {
        val eta = EtaEstimator()
        assertNull(eta.add(0.1f, 0))
        assertNull(eta.add(0.11f, 2_000))
        assertEquals(80, eta.add(0.2f, 10_000))
    }
}
