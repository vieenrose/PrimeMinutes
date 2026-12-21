package studio.primeminutes

import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.config.ThemeMode
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.ui.CaptureScreen
import studio.primeminutes.ui.theme.PrimeMinutesTheme

/**
 * Find in the live transcript (#54), on the real recording booth fed scripted replace-all snapshots:
 * script-folded matching and highlights, steps with wraparound, new lines that move neither the view
 * nor the current match, following paused and given back, back closing the bar first, a rotation,
 * and a match deep inside a long line at large text.
 */
@RunWith(AndroidJUnit4::class)
class CaptureSearchUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun str(id: Int, vararg args: Any) = ctx.getString(id, *args)

    private var lines by mutableStateOf(emptyList<TranscriptEvent.Utterance>())
    private var backs = 0
    /** Stands in for the window: its shape is what makes the booth portrait or landscape. */
    private lateinit var window: FrameLayout

    /** 預算 (Traditional) on lines 5 and 55, 预算 (Simplified) on line 20, "budget" on line 40. */
    private val said = mapOf(
        5 to "今年的預算是八十萬，大家同意嗎",
        20 to "预算要再讨论一次",
        40 to "The budget is final for this quarter",
        55 to "最後確認預算的分配方式",
    )

    private fun meeting(n: Int, extra: Map<Int, String> = said) =
        List(n) { i -> extra[i] ?: "第${i}句，我們繼續討論下一個議題，然後看看時間安排。" }

    /** A replace-all snapshot, as the streaming engine sends: new objects for every line. */
    private fun snapshot(texts: List<String>) {
        compose.runOnUiThread { lines = texts.mapIndexed { i, t -> TranscriptEvent.Utterance(i, t, i * 6.0, i * 6.0 + 5, i % 3) } }
        compose.waitForIdle()
    }

    /** [rotatable]: the booth reads its shape from [window] instead of the activity (the rotation test). */
    private fun host(texts: List<String>, fontScale: Float = 1f, rotatable: Boolean = false) {
        compose.runOnUiThread { window = FrameLayout(compose.activity).also { it.layout(0, 0, 1080, 2200) } }
        snapshot(texts)
        compose.setContent {
            // As in MainActivity: the screen's own back handler (leave) is registered before the booth's.
            BackHandler { backs++ }
            PrimeMinutesTheme(ThemeMode.LIGHT, fontScale) {
                val booth = @androidx.compose.runtime.Composable {
                    CaptureScreen(
                        isRecording = true, recSeconds = 600, micLevel = 0.3f,
                        utterances = lines, stable = (lines.size - 2).coerceAtLeast(0),
                        onNextTalk = {}, onStop = {}, onBack = {},
                    )
                }
                if (rotatable) CompositionLocalProvider(LocalView provides window) { booth() } else booth()
            }
        }
        compose.waitForIdle()
    }

    private fun openSearch(query: String) {
        compose.onNodeWithContentDescription(str(R.string.search_transcript)).performClick()
        compose.onNode(hasSetTextAction()).performTextInput(query)
        compose.waitForIdle()
    }

    private fun tap(cd: Int) { compose.onNodeWithContentDescription(str(cd)).performClick(); compose.waitForIdle() }

    private fun counter(pos: Int, count: Int) = compose.onNodeWithText(str(R.string.search_match_count, pos, count)).assertExists()

    private fun line(unique: String) = compose.onAllNodesWithText(unique, substring = true).fetchSemanticsNodes().firstOrNull()

    /** Whether characters [start, end) of the line holding [unique] are inside the transcript list. */
    private fun shows(unique: String, start: Int, end: Int): Boolean {
        val node = line(unique) ?: return false
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val r = layouts.first()
        val top = node.positionInRoot.y + r.getLineTop(r.getLineForOffset(start))
        val bottom = node.positionInRoot.y + r.getLineBottom(r.getLineForOffset(end - 1))
        val list = compose.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInRoot
        return top >= list.top - 1 && bottom <= list.bottom + 1
    }

    /** [shows], waited for: the list scrolls to a match with an animation, and in a full-suite run (a busier device) a read right
     *  after waitForIdle() can land mid-scroll (item 247: the flaky findsBothScriptsAndStepsWithWraparound). */
    private fun assertShows(unique: String, start: Int, end: Int) {
        runCatching { compose.waitUntil(5_000) { runCatching { shows(unique, start, end) }.getOrDefault(false) } }
        assertTrue("$unique [$start,$end) not inside the list", shows(unique, start, end))
    }

    /** The highlighted ranges of the line holding [unique]; the current match is the opaque one. */
    private fun marks(unique: String): List<Pair<IntRange, Boolean>> {
        val text = line(unique)!!.config[SemanticsProperties.Text].first()
        return text.spanStyles.filter { it.item.background != Color.Unspecified }
            .map { (it.start until it.end) to (it.item.background.alpha == 1f) }
    }

    @Test fun findsBothScriptsAndStepsWithWraparound() {
        host(meeting(60))
        openSearch("预算")
        counter(3, 3)   // following: the latest match first
        assertShows("最後確認預算", 4, 6)
        assertEquals(listOf((4 until 6) to true), marks("最後確認預算"))
        tap(R.string.search_prev)
        counter(2, 3)
        assertShows("预算要再讨论", 0, 2)
        tap(R.string.search_prev)
        counter(1, 3)
        assertShows("今年的預算", 3, 5)
        assertEquals(listOf((3 until 5) to true), marks("今年的預算"))
        tap(R.string.search_prev)
        counter(3, 3)   // wrapped around
        assertShows("最後確認預算", 4, 6)
        tap(R.string.search_next)
        counter(1, 3)
        // Latin text: any case.
        compose.onNode(hasSetTextAction()).performTextReplacement("BUDGET")
        compose.waitForIdle()
        counter(1, 1)
        assertShows("The budget is final", 4, 10)
    }

    @Test fun newLinesChangeTheCountButNeitherTheViewNorTheMatch() {
        host(meeting(60))
        openSearch("预算")
        tap(R.string.search_prev)
        tap(R.string.search_prev)
        counter(1, 3)
        val y = line("今年的預算")!!.positionInRoot.y
        snapshot(meeting(70, said + mapOf(62 to "新的预算表", 66 to "預算再加一點")))
        counter(1, 5)
        assertEquals(y, line("今年的預算")!!.positionInRoot.y, 1f)
        assertEquals(listOf((3 until 5) to true), marks("今年的預算"))
        tap(R.string.search_next)
        counter(2, 5)
    }

    @Test fun followingPausesWhileSearchingAndComesBackOnClose() {
        host(meeting(60))
        assertTrue(line("第59句") != null)   // following the newest words
        openSearch("预算")
        tap(R.string.search_prev)
        tap(R.string.search_prev)
        snapshot(meeting(66))
        assertFalse(shows("第65句", 0, 1))   // paused: the view stays on the match
        compose.onAllNodesWithText(str(R.string.capture_jump_latest)).assertCountEquals(0)
        tap(R.string.search_close)
        assertTrue(shows("第65句", 0, 1))   // following again
        compose.onAllNodesWithContentDescription(str(R.string.search_close)).assertCountEquals(0)
    }

    @Test fun aListPausedBeforeSearchingStaysPausedAfter() {
        host(meeting(60))
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }   // reading back
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.capture_jump_latest)).assertExists()
        openSearch("预算")
        compose.onAllNodesWithText(str(R.string.capture_jump_latest)).assertCountEquals(0)
        tap(R.string.search_close)
        compose.onNodeWithText(str(R.string.capture_jump_latest)).assertExists()
        snapshot(meeting(64))
        assertFalse(shows("第63句", 0, 1))
    }

    @Test fun backClosesTheBarFirstThenLeaves() {
        host(meeting(60))
        openSearch("预算")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription(str(R.string.search_close)).assertCountEquals(0)
        assertEquals(0, backs)
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, backs)
    }

    @Test fun rotationKeepsTheSearchItsMatchAndItsSteps() {
        host(meeting(60), rotatable = true)
        openSearch("预算")
        tap(R.string.search_prev)
        counter(2, 3)
        compose.runOnUiThread { window.layout(0, 0, 2200, 1080) }   // landscape
        compose.waitForIdle()
        counter(2, 3)
        assertShows("预算要再讨论", 0, 2)
        tap(R.string.search_next)
        counter(3, 3)
        assertShows("最後確認預算", 4, 6)
        snapshot(meeting(64, said + mapOf(62 to "预算外的事情")))
        counter(3, 4)
        compose.runOnUiThread { window.layout(0, 0, 1080, 2200) }   // portrait again
        compose.waitForIdle()
        counter(3, 4)
        assertShows("最後確認預算", 4, 6)
        tap(R.string.search_next)
        counter(4, 4)
        assertShows("预算外的事情", 0, 2)
    }

    @Test fun aMatchDeepInALongLineShowsAtLargeText() {
        val long = "開場白很長，" + "我們先回顧上一季每一個項目的進度，還有遇到的困難，".repeat(14) + "最後才講到預算。"
        host(meeting(30, mapOf(10 to long)), fontScale = 2f)
        openSearch("預算")
        counter(1, 1)
        val at = long.indexOf("預算")
        assertShows("開場白很長", at, at + 2)
    }
}
