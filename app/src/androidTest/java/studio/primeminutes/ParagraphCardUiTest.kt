package studio.primeminutes

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.share.ParagraphCard
import studio.primeminutes.ui.ParagraphActions
import studio.primeminutes.ui.ParagraphCardPreview
import java.io.File
import java.util.Locale

/** Issue #102: a paragraph's long-press menu, and the picture seen before it is sent. */
@RunWith(AndroidJUnit4::class)
class ParagraphCardUiTest {
    @get:Rule val compose = createComposeRule()
    private val shared = ArrayList<String>()
    private val seeks = ArrayList<Int>()

    private fun summary(editable: Boolean = true) = compose.setContent {
        MaterialTheme {
            SummaryProse("First paragraph.\n\nSecond one [0:05].", onSeek = { seeks += it },
                actions = ParagraphActions(onCopy = {}, onEdit = if (editable) ({}) else null, onShareCard = { shared += it }))
        }
    }

    @Test fun aLongPressOffersThatParagraphOnly() {
        summary()
        compose.onNodeWithText("Second one", substring = true).performTouchInput { longClick() }
        compose.onNodeWithTag("paragraph-copy").assertIsDisplayed()
        compose.onNodeWithTag("paragraph-edit").assertIsDisplayed()
        compose.onNodeWithTag("paragraph-share-card").performClick()
        assertEquals(listOf("Second one [0:05]."), shared)
        compose.onNodeWithTag("paragraph-copy").assertDoesNotExist()
    }

    @Test fun talkBackOpensTheMenuAndEditIsHiddenWhileTheSummaryIsWritten() {
        summary(editable = false)
        compose.onNodeWithText("First paragraph.").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithTag("paragraph-share-card").assertIsDisplayed()
        compose.onNodeWithTag("paragraph-edit").assertDoesNotExist()
    }

    @Test fun theTimeMarkStillSeeks() {
        summary()
        compose.onNodeWithText("0:05").performClick()
        assertEquals(listOf(5000), seeks)
    }

    @Test fun thePreviewSpeaksTheCardAndSharesItWithLargeText() {
        var sent = 0; var times = 0
        val root = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "card_preview_test")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                MaterialTheme {
                    ParagraphCardPreview(ParagraphCard.content("Weekly", "Budget approved [1:48]."), Locale.US, root, onShare = { times++; sent = it.count { p -> p.file.length() > 0 } }, onDismiss = {})
                }
            }
        }
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithTag("card-share").assertIsEnabled() }.isSuccess }
        compose.onNodeWithContentDescription("Budget approved.\n1:48", substring = true).assertExists()
        compose.onNodeWithTag("card-share").assertIsDisplayed().performClick().performClick()
        assertEquals("a second tap sends nothing again", 1 to 1, sent to times)
        root.deleteRecursively()
    }
}
