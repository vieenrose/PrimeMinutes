package studio.primeminutes.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File

/**
 * Find in the live transcript with the real script fold: PeopleStore.fold is the transcript T→S
 * converter (OpenCcConverter.getTranscriptSimplified), built here from the bundled tables.
 */
@RunWith(RobolectricTestRunner::class) // android.util.Log only
class LiveTranscriptSearchScriptTest {
    private val root = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.isDirectory }
    private val fold by lazy { OpenCcConverter.transcriptSimplifiedForTest { File(root, it).inputStream() }::convert }

    private fun found(lines: List<String>, query: String): List<String> {
        val s = LiveTranscriptSearch(fold)
        s.setQuery(query, Int.MAX_VALUE)
        return s.result(lines).hits.map { lines[it.line].substring(it.start, it.end) }
    }

    @Test fun traditionalAndSimplifiedQueriesFindBothScripts() {
        val lines = listOf("今天的会议讨论预算", "我們開會討論預算")
        assertEquals(listOf("会议"), found(lines, "會議"))
        assertEquals(listOf("開會"), found(lines, "开会"))
        assertEquals(listOf("预算", "預算"), found(lines, "預算"))
        assertEquals(listOf("预算", "預算"), found(lines, "预算"))
        assertEquals(listOf("讨论预算", "討論預算"), found(lines, "討論预算"))
    }

    @Test fun highlightsStayOnTheDisplayedCharactersWhenTheTableChangesWidth() {
        // The T→S table writes 嗰 as the supplementary 𠮶 and 𡻕 as 岁.
        assertEquals("𠮶", fold("嗰"))
        assertEquals("岁", fold("𡻕"))
        val lines = listOf("𡻕末嗰陣開會")
        assertEquals(listOf("開會"), found(lines, "开会"))
        assertEquals(listOf("嗰陣"), found(lines, "嗰阵"))
        assertEquals(listOf("𡻕末"), found(lines, "歲末"))
    }

    @Test fun latinTextOnlyIgnoresCase() {
        val lines = listOf("The Budget is 80k — budget agreed")
        assertEquals(listOf("Budget", "budget"), found(lines, "BUDGET"))
    }
}
