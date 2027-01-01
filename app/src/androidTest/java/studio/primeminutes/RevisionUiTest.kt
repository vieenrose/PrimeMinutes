package studio.primeminutes

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.ask.AskEngine
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.ui.CiteText
import studio.primeminutes.ui.answerText
import studio.primeminutes.ui.theme.TypeRole
import java.io.File

/** Many speakers fold behind one chip; an Ask answer shows one pill per run of the same passage. */
@RunWith(AndroidJUnit4::class)
class RevisionUiTest {

    @get:Rule val compose = createComposeRule()

    private fun capture(name: String) {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        File(dir, "$name.png").outputStream().use {
            compose.onNodeWithTag("shot").captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun eightSpeakersFoldBehindOneChip() {
        compose.setContent {
            Column(Modifier.testTag("shot").background(Color.White).padding(16.dp)) {
                MeetingHeader("Weekly review", "Dec 31 · 7:38", (1..8).map { it - 1 to "Speaker $it" }, onTitleClick = null)
            }
        }
        compose.onAllNodesWithText("Speaker 8").assertCountEquals(0)
        capture("speakers-folded")
        compose.onNodeWithTag("meeting-speakers-toggle").performClick()
        compose.onAllNodesWithText("Speaker 8").assertCountEquals(1)
        capture("speakers-open")
    }

    @Test fun repeatedCitationShowsOnePill() {
        val entry = SessionLibrary.Entry("m1", File("/nowhere"), "t", 0L, 200, SessionLibrary.Status.DONE)
        val x = AskEngine.Excerpt(entry, 137, "text", 1f)
        val y = AskEngine.Excerpt(entry, 18, "other", 1f)
        val raw = "The move is on Friday. [[m1@137]] The mover costs more. [[m1@137]] [[m1@137]] Sign this week. [[m1@18]]"
        compose.setContent {
            Column(Modifier.testTag("shot").background(Color.White).padding(16.dp)) {
                CiteText(answerText(raw, listOf(x, y), listOf(x, y), Color.Blue, { _, _ -> }), Color.Blue, TypeRole.readingBody(), Color.Black)
            }
        }
        compose.onAllNodesWithContentDescription("2 min", substring = true).assertCountEquals(2)
        compose.onAllNodesWithContentDescription("18 s", substring = true).assertCountEquals(1)
        capture("ask-citations")
    }
}
