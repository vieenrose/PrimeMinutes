package studio.primeminutes.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import studio.primeminutes.R
import studio.primeminutes.core.reader.AgentEvent
import studio.primeminutes.core.reader.AgentState
import studio.primeminutes.ui.theme.EinkPolicy
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.Motion
import studio.primeminutes.ui.theme.PrimeMinutesPalette
import studio.primeminutes.ui.theme.Spacing

/** Model-written text as shown: S1, S2 → the transcript's speaker names ([studio.primeminutes.core.reader.SpeakerRefs]).
 *  Provided by the session and capture screens; identity elsewhere (showcases, tests). */
val LocalSpeakerRefs = androidx.compose.runtime.staticCompositionLocalOf<(String) -> String> { { it } }

/** Speaker id → the name shown for it: the summary cards set those names in the speaker's colour. */
val LocalSpeakerNames = androidx.compose.runtime.staticCompositionLocalOf<Map<Int, String>> { emptyMap() }

/** [base] with every shown speaker name in bold and its transcript colour ("語者 1" not inside "語者 10"). */
fun colorSpeakerNames(
    base: androidx.compose.ui.text.AnnotatedString, names: Map<Int, String>, color: (Int) -> androidx.compose.ui.graphics.Color,
): androidx.compose.ui.text.AnnotatedString {
    if (names.isEmpty()) return base
    val t = base.text
    return androidx.compose.ui.text.AnnotatedString.Builder(base).apply {
        names.forEach { (id, name) ->
            if (name.isBlank()) return@forEach
            var i = t.indexOf(name)
            while (i >= 0) {
                val end = i + name.length
                if (end >= t.length || !(name.last().isDigit() && t[end].isDigit())) addStyle(
                    androidx.compose.ui.text.SpanStyle(color = color(id), fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
                    i, end,
                )
                i = t.indexOf(name, end)
            }
        }
    }.toAnnotatedString()
}

/**
 * Live state of the summarizer, folded from [AgentEvent]s: what it is doing (loading, reading the
 * transcript part by part, writing a part's minutes, the summary) and how full its context is.
 * One instance per session view. No notes: the one-pass summarizer writes minutes only.
 */
@Stable
class AgentUiState {
    var state by mutableStateOf<AgentEvent.State?>(null)
        private set
    /** Tokens in the model's context now (moves with every prefill), and the context it was loaded with. */
    var ctxTokens by mutableIntStateOf(0)
    var ctxMax by mutableIntStateOf(0)
        private set
    /** Reading a whole transcript at once (a re-summarize, the queue), not keeping up with a recording.
     *  Set by whoever starts the run; [reset] leaves it alone. */
    var wholeTranscript by mutableStateOf(false)
    /** A retired v4 reader's saved journal of the open meeting: never shown, only written back unchanged
     *  when the meeting is saved again. */
    private var legacyJournal: String? = null

    val active: Boolean get() = state != null
    val working: Boolean get() = state?.state.let { it != null && it != AgentState.DONE }

    fun reset() {
        state = null; ctxTokens = 0; legacyJournal = null
    }

    /** The saved journal of the open meeting (old meetings only), as it was loaded. */
    fun journalText(): String? = legacyJournal

    /** A saved meeting's v4 journal: kept as is (not shown). */
    fun restore(text: String) {
        reset()
        legacyJournal = text.takeIf { it.isNotBlank() }
    }

    fun apply(e: AgentEvent) {
        when (e) {
            is AgentEvent.State -> {
                if (e.state == AgentState.STARTING) reset()
                if (e.ctxTokens > 0) ctxTokens = e.ctxTokens
                if (e.ctxMax > 0) ctxMax = e.ctxMax
                state = e
            }
            is AgentEvent.Fed -> {
                // Joined mid-run (the STARTING event came before anyone listened): show it anyway.
                if (state == null) state = AgentEvent.State(AgentState.LISTENING, window = e.window, ctxTokens = e.ctxTokens)
                ctxTokens = e.ctxTokens
            }
        }
    }
}

/** The reading state: a header with a live status dot and state chip, one status line, and how full the context is. */
@Composable
fun AgentPanel(agent: AgentUiState, @Suppress("UNUSED_PARAMETER") onSeek: ((Int) -> Unit)? = null, modifier: Modifier = Modifier) {
    val pal = LocalPrimeMinutesPalette.current
    val st = agent.state ?: return
    Column(modifier.fillMaxWidth().animateContentSize(), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StatusDot(stateColor(st.state), pulsing = agent.working)
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.agent_title), style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, color = pal.Slate200, modifier = Modifier.weight(1f),
            )
            StateChip(st.state)
        }
        if (st.state != AgentState.DONE) {
            Text(statusLine(st, agent.wholeTranscript), style = MaterialTheme.typography.bodyMedium, color = pal.Slate200)
            if (agent.ctxMax > 0) LinearProgressIndicator(
                progress = { (agent.ctxTokens.toFloat() / agent.ctxMax).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                color = pal.Sky, trackColor = pal.Slate700, strokeCap = StrokeCap.Round, drawStopIndicator = {},
            )
        }
    }
}

@Composable
private fun StateChip(s: AgentState) {
    val c = stateColor(s)
    Text(
        stringResource(
            when (s) {
                AgentState.STARTING -> R.string.agent_state_starting
                AgentState.LISTENING -> R.string.agent_state_listening
                AgentState.READING -> R.string.agent_state_reading
                AgentState.SUMMARIZING -> R.string.agent_state_summarizing
                AgentState.DONE -> R.string.agent_state_done
            },
        ),
        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = c,
        modifier = Modifier.clip(CircleShape).background(c.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** A status dot; pulses while the agent works (never on e-ink, where animation ghosts). */
@Composable
private fun StatusDot(color: Color, pulsing: Boolean, size: Int = 10) {
    val pal = LocalPrimeMinutesPalette.current
    val a = if (pulsing && EinkPolicy.motionAllowed(pal)) {
        val t = rememberInfiniteTransition(label = "agent-dot")
        t.animateFloat(1f, 0.3f, infiniteRepeatable(tween(Motion.medium4 * 2), RepeatMode.Reverse), label = "agent-dot-alpha").value
    } else 1f
    Box(Modifier.size(size.dp).alpha(a).clip(CircleShape).background(color))
}

@Composable
private fun stateColor(s: AgentState): Color {
    val pal = LocalPrimeMinutesPalette.current
    return when (s) {
        AgentState.STARTING -> pal.Slate400
        AgentState.LISTENING -> pal.Sky
        AgentState.READING -> PrimeMinutesPalette.Warning
        AgentState.SUMMARIZING -> PrimeMinutesPalette.Warning
        AgentState.DONE -> PrimeMinutesPalette.Success
    }
}

@Composable
private fun statusLine(s: AgentEvent.State, whole: Boolean): String = when (s.state) {
    AgentState.STARTING -> stringResource(R.string.agent_starting)
    AgentState.LISTENING -> stringResource(if (whole) R.string.agent_simple_reading_all else R.string.agent_simple_listening)
    AgentState.READING -> stringResource(R.string.agent_writing_part, maxOf(1, s.window))
    AgentState.SUMMARIZING -> stringResource(R.string.agent_state_summarizing)
    AgentState.DONE -> stringResource(R.string.agent_state_done)
}

/** Compact strip for the recording booth: status dot, title, state chip, the status line. */
@Composable
fun AgentStrip(agent: AgentUiState, modifier: Modifier = Modifier) {
    val pal = LocalPrimeMinutesPalette.current
    val st = agent.state ?: return
    Column(
        modifier.fillMaxWidth().padding(vertical = 6.dp).clip(MaterialTheme.shapes.medium)
            .background(pal.InsetSurface).border(1.dp, pal.Hairline, MaterialTheme.shapes.medium)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusDot(stateColor(st.state), pulsing = agent.working, size = 8)
            Spacer(Modifier.width(Spacing.sm))
            Text(
                stringResource(R.string.agent_title),
                style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = pal.Slate200,
                modifier = Modifier.weight(1f),
            )
            StateChip(st.state)
        }
        Text(statusLine(st, agent.wholeTranscript), style = MaterialTheme.typography.labelMedium, color = pal.Slate400, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** The summarizer on the recording screen, pinned above the controls: one quiet line saying what it is doing;
 *  a button that opens the full panel ([onOpen]). */
@Composable
fun CaptureAgentNotes(agent: AgentUiState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val pal = LocalPrimeMinutesPalette.current
    val st = agent.state ?: return
    val openLabel = stringResource(R.string.agent_title)
    studio.primeminutes.ui.components.DockedStrip(
        onClick = onOpen, onClickLabel = openLabel, modifier = modifier,
        leading = { StatusDot(stateColor(st.state), pulsing = agent.working, size = 8) },
    ) {
        Text(
            androidx.compose.ui.text.buildAnnotatedString {
                withStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.SemiBold, color = pal.Slate200)) { append(openLabel) }
                withStyle(androidx.compose.ui.text.SpanStyle(color = pal.Slate400)) { append(" · "); append(statusLine(st, agent.wholeTranscript)) }
            },
            style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}
