package studio.primeminutes

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import studio.primeminutes.core.library.SessionLibrary

/** The meeting's ⋯ menu: Delete asks first, and Rename opens exactly one title editor. */
@RunWith(AndroidJUnit4::class)
class SessionDestructiveUiTest {

    private val compose = createAndroidComposeRule<MainActivity>()

    private val seed = object : ExternalResource() {
        override fun before() { SessionFixture.clear(); SessionFixture.seed() }
    }

    @get:Rule
    val rules: RuleChain = RuleChain
        .outerRule(SessionFixture.notificationPermission)
        .around(seed)
        .around(compose)

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun str(resId: Int) = compose.activity.getString(resId)

    @Before fun openSession() = SessionFixture.open(compose)

    @After fun tidy() = SessionFixture.cleanUp()

    private fun menu(item: Int) {
        compose.onNodeWithContentDescription(str(R.string.cd_more_options)).performClick()
        compose.onNodeWithText(str(item)).performClick()
    }

    @Test fun deleteAsksFirstAndCancelKeepsTheMeeting() {
        menu(R.string.action_delete)
        compose.onNodeWithTag("delete-confirm").assertExists()
        assertEquals(1, SessionLibrary.list(ctx).size)
        compose.onNodeWithText(str(R.string.cancel)).performClick()
        compose.onAllNodesWithTag("delete-confirm").assertCountEquals(0)
        assertEquals(1, SessionLibrary.list(ctx).size)
    }

    @Test fun confirmedDeleteRemovesTheMeeting() {
        menu(R.string.action_delete)
        compose.onNodeWithTag("delete-confirm").performClick()
        compose.waitUntil(10_000) { SessionLibrary.list(ctx).isEmpty() }
    }

    @Test fun renameOpensOneTitleEditor() {
        menu(R.string.action_rename)
        compose.waitForIdle()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.SetText)).assertCountEquals(1)
    }
}
