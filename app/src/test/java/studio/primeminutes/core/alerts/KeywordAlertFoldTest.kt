package studio.primeminutes.core.alerts

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.events.TranscriptEvent.Utterance
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File

/**
 * 繁/简 folding with the real tables: PeopleStore.fold is the transcript t2s converter
 * (OpenCcConverter.getTranscriptSimplified), built here from the bundled OpenCC files.
 */
@RunWith(RobolectricTestRunner::class) // android.util.Log only
class KeywordAlertFoldTest {
    private val root = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.isDirectory }
    private val t2s by lazy { OpenCcConverter.transcriptSimplifiedForTest { File(root, it).inputStream() } }

    private fun hits(word: String, line: String) =
        KeywordAlertMatcher(t2s::convert).apply { setKeywords(listOf(word)) }.scan(listOf(Utterance(0, line, 0.0, 2.0)), 1)

    @Test fun traditionalKeywordsFindSimplifiedSpeech() {
        assertEquals(1, hits("預算", "今年的预算还没定").size)
        assertEquals(1, hits("會議", "下午的会议改到三点").size)
        assertEquals(1, hits("陳經理", "请陈经理说明一下").size)
    }

    @Test fun simplifiedKeywordsFindTraditionalSpeech() {
        assertEquals(1, hits("预算", "今年的預算還沒定").size)
        assertEquals(1, hits("会议", "下午的會議改到三點").size)
    }

    @Test fun sameScriptAndLatinStillMatch() {
        assertEquals(1, hits("預算", "今年的預算還沒定").size)
        assertEquals(1, hits("Luigi", "請 Luigi 說明").size)
        assertEquals(0, hits("預算", "今年的計畫還沒定").size)
    }

    @Test fun theHitKeepsTheUsersSpellingAndTheShownLine() {
        val hit = hits("預算", "今年的预算还没定").single()
        assertEquals(listOf("預算"), hit.keywords)
        assertEquals("今年的预算还没定", hit.text)
    }
}
