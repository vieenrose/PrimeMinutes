package studio.primeminutes

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.alerts.KeywordAlerts
import studio.primeminutes.core.asr.AsrBackend
import studio.primeminutes.core.config.SummaryScript
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.ui.SettingsContent

/**
 * Isolated tests for [SettingsContent]: every control reports via onChange(config.copy(...)), so we
 * host it (in a scroll container, since it overflows the viewport) with a config + spy and assert the
 * resulting config — proving the settings wiring that feeds ConfigStore persistence. Uses the x-asr
 * backend so the SenseVoice-only language chips/ITN switch are hidden, leaving each control unambiguous.
 */
@RunWith(AndroidJUnit4::class)
class SettingsContentTest {

    @get:Rule val compose = createComposeRule()

    private val baseCfg = TranscriptionConfig(asrBackend = AsrBackend.XASR.id)

    private fun host(cfg: TranscriptionConfig = baseCfg, enabled: Boolean = true, onChange: (TranscriptionConfig) -> Unit = {}) {
        compose.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SettingsContent(cfg, readyLlm = setOf(cfg.llmModelId), enabled = enabled, onChange = onChange)
            }
        }
    }

    @Test fun selectingChineseScriptReportsIt() {
        var changed: TranscriptionConfig? = null
        host(onChange = { changed = it })
        // Settings is a list of rows; the Chinese-script chips live on the Language page.
        compose.onNodeWithTag("settings-row-language").performScrollTo().performClick()
        compose.onNodeWithText(SummaryScript.SIMPLIFIED.autonym).performScrollTo().performClick()
        assertEquals(SummaryScript.SIMPLIFIED.id, changed?.summaryScript)
    }

    // While a run is going the sheet is read-only (there is no engine picker any more).
    @Test fun disabledStateDisablesTheSettings() {
        host(enabled = false)
        compose.onNodeWithText(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.getString(studio.primeminutes.R.string.settings_ask)).performScrollTo().assertIsNotEnabled()
    }

    @Test fun aboutSectionShowsTheAppVersion() {
        host()
        // The version is on the About page, one row down the Settings list.
        compose.onNodeWithTag("settings-row-about").performScrollTo().performClick()
        compose.onNodeWithText("Prime Minutes v${BuildConfig.VERSION_NAME}").performScrollTo().assertIsDisplayed()
    }

    // Name and keyword alerts (#53): kept as typed, and editable while recording (the run reads them live).
    @Test fun alertsPageKeepsTheNameAndKeywordsEvenWhileRecording() {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val before = KeywordAlerts.config(ctx).value
        try {
            KeywordAlerts.save(ctx, KeywordAlerts.Config())
            host(enabled = false)
            compose.onNodeWithTag("settings-row-alerts").performScrollTo().performClick()
            compose.onNodeWithTag("alerts-name").performScrollTo().performTextInput("Luigi")
            compose.onNodeWithTag("alerts-add-field").performScrollTo().performTextInput("budget, 預算")
            compose.onNodeWithTag("alerts-add").performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(listOf("Luigi", "budget", "預算"), KeywordAlerts.config(ctx).value.words)
            // A keyword's chip removes it.
            compose.onNodeWithText("budget").performScrollTo().performClick()
            compose.waitForIdle()
            assertEquals(listOf("Luigi", "預算"), KeywordAlerts.config(ctx).value.words)
        } finally {
            KeywordAlerts.save(ctx, before)
        }
    }
}
