package studio.primeminutes

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.config.ThemeMode
import studio.primeminutes.core.reader.AgentEvent
import studio.primeminutes.core.reader.AgentState
import studio.primeminutes.ui.AgentPanel
import studio.primeminutes.ui.AgentUiState
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.PrimeMinutesTheme

/**
 * Not a test: replays a scripted meeting-agent run (the AISHELL-4 property-meeting demo) in the
 * real AgentStrip + AgentPanel, slowly, so the UI can be reviewed and screenshotted on an emulator
 * without the models. Skipped unless run with `-e showcase true`:
 *
 *   adb shell am instrument -w -e showcase true -e theme LIGHT \
 *     -e class studio.primeminutes.AgentPanelShowcase studio.primeminutes.androidtest.test/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class AgentPanelShowcase {
    @get:Rule val rule = createComposeRule()

    @Test
    fun replay() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("showcase") == "true")
        val theme = runCatching { ThemeMode.valueOf(args.getString("theme") ?: "LIGHT") }.getOrDefault(ThemeMode.LIGHT)
        val agent = AgentUiState()
        rule.setContent {
            PrimeMinutesTheme(theme) {
                val pal = LocalPrimeMinutesPalette.current
                Column(
                    Modifier.fillMaxSize().background(pal.Slate900).statusBarsPadding()
                        .verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Only the full panel (as on the Summary tab). The compact strip belongs to the
                    // recording booth — stacked here it read as two cards with the same title.
                    Card(
                        colors = CardDefaults.cardColors(containerColor = pal.PanelSurface),
                        shape = RoundedCornerShape(16.dp),
                    ) { AgentPanel(agent, onSeek = {}, modifier = Modifier.padding(16.dp)) }
                }
            }
        }
        fun emit(e: AgentEvent, pauseMs: Long = 0) {
            rule.runOnIdle { agent.apply(e) }
            if (pauseMs > 0) Thread.sleep(pauseMs)
        }
        emit(AgentEvent.State(AgentState.STARTING), 1500)
        var ctx = 0
        for (w in 1..2) {
            emit(AgentEvent.State(AgentState.LISTENING, window = w, ctxTokens = ctx, ctxMax = 32768))
            repeat(8) {
                ctx += 512
                emit(AgentEvent.Fed(w, "segment", 512, 900, ctx), 700)
            }
            // Hold the live state for screenshots (first part only).
            if (w == 1) Thread.sleep((args.getString("holdLiveMs") ?: "20000").toLong())
            emit(AgentEvent.State(AgentState.READING, window = w, ctxTokens = ctx, ctxMax = 32768), 3000)
            ctx = 0
        }
        emit(AgentEvent.State(AgentState.SUMMARIZING, window = 2), 1500)
        emit(AgentEvent.State(AgentState.DONE))
        Thread.sleep((args.getString("holdDoneMs") ?: "20000").toLong())
    }
}
