package studio.primeminutes

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.NativeClipboard
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.withKeyDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.ui.AiSelection

/** An Ask answer is copied by selecting it: what lands on the clipboard says that AI wrote it. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AiSelectionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aCopiedSelectionEndsWithTheNotice() {
        var copied: String? = null
        val fake = object : Clipboard {
            override suspend fun getClipEntry(): ClipEntry? = null
            override suspend fun setClipEntry(clipEntry: ClipEntry?) { copied = clipEntry?.clipData?.getItemAt(0)?.text?.toString() }
            override val nativeClipboard: NativeClipboard get() = error("unused")
        }
        compose.setContent {
            CompositionLocalProvider(LocalClipboard provides fake) { AiSelection("AI notice") { Text("Budget") } }
        }
        compose.onNodeWithText("Budget").performTouchInput { longClick() }
        compose.onNodeWithText("Budget").performKeyInput { withKeyDown(Key.CtrlLeft) { keyDown(Key.C); keyUp(Key.C) } }
        compose.waitUntil(5_000) { copied != null }
        assertEquals("Budget\n\nAI notice", copied)
    }
}
