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
import studio.primeminutes.core.events.SummaryEngineFlavor
import studio.primeminutes.core.events.SummaryPhase
import studio.primeminutes.core.events.SummaryRunMeta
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

/** Compact Summary Run Info sheet: header + 100% Offline badge + 4-step phase timeline checklist. */
@Composable
fun AgentPanel(
    agent: AgentUiState,
    @Suppress("UNUSED_PARAMETER") onSeek: ((Int) -> Unit)? = null,
    modifier: Modifier = Modifier,
    phase: SummaryPhase = SummaryPhase.IDLE,
    partIndex: Int = 1,
    totalParts: Int = 1,
    runMeta: SummaryRunMeta? = null,
) {
    val pal = LocalPrimeMinutesPalette.current
    val st = agent.state
    val isDone = st?.state == AgentState.DONE || phase == SummaryPhase.DONE
    val isPrime8 = runMeta?.engineFlavor == SummaryEngineFlavor.PRIME8
    val activePhase = when {
        phase != SummaryPhase.IDLE -> phase
        st?.state == AgentState.DONE -> SummaryPhase.DONE
        st?.state == AgentState.READING -> SummaryPhase.WRITING_SUMMARY
        st?.state == AgentState.LISTENING -> SummaryPhase.LISTENING_LIVE
        else -> SummaryPhase.LOADING_MODEL
    }

    val colMod = if (EinkPolicy.motionAllowed(pal)) modifier.fillMaxWidth().animateContentSize() else modifier.fillMaxWidth()
    Column(colMod, verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StatusDot(
                color = if (isDone) PrimeMinutesPalette.Success else st?.let { stateColor(it.state) } ?: pal.Sky,
                pulsing = !isDone && agent.working,
            )
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.run_info_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = pal.Slate200,
                modifier = Modifier.weight(1f),
            )
            Text(
                stringResource(R.string.run_info_offline_badge),
                style = MaterialTheme.typography.labelSmall,
                color = pal.SuccessText,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(PrimeMinutesPalette.Success.copy(alpha = 0.14f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
        if (!runMeta?.modelLabel.isNullOrBlank()) {
            Text(
                runMeta!!.modelLabel,
                style = MaterialTheme.typography.labelMedium,
                color = pal.Slate400,
            )
        }

        val steps = computeRunInfoStepStates(activePhase, isDone, isPrime8)
        val isFailed = activePhase == SummaryPhase.FAILED

        RunInfoStepRow(
            label = stringResource(R.string.run_info_step_asr),
            done = steps.asrDone,
            active = activePhase == SummaryPhase.TRANSCRIBING,
            failed = isFailed && !steps.asrDone,
        )
        val prefillDetail = buildString {
            if (runMeta != null && runMeta.prefillTokens > 0) {
                val parts = maxOf(totalParts, runMeta.partsCount)
                append(stringResource(R.string.run_info_prefill_meta, parts, runMeta.prefillTokens))
            }
            if (runMeta?.readerDeferred == true || activePhase == SummaryPhase.DEFERRED_LOW_RAM) {
                if (isNotEmpty()) append(" · ")
                append(stringResource(R.string.run_info_step_prefill_deferred))
            }
        }.ifBlank { null }
        RunInfoStepRow(
            label = stringResource(R.string.run_info_step_prefill),
            detail = prefillDetail,
            done = steps.prefillDone,
            active = activePhase == SummaryPhase.PREFILLING || activePhase == SummaryPhase.LISTENING_LIVE || activePhase == SummaryPhase.DEFERRED_LOW_RAM,
            failed = isFailed && steps.asrDone && !steps.prefillDone,
        )
        if (isPrime8) {
            RunInfoStepRow(
                label = stringResource(R.string.run_info_step_title),
                done = steps.titleDone,
                active = activePhase == SummaryPhase.GENERATING_TITLE,
                failed = isFailed && steps.prefillDone && !steps.titleDone,
            )
            RunInfoStepRow(
                label = if (steps.writeDone) stringResource(R.string.run_info_step_write_done)
                else if (totalParts > 1) stringResource(R.string.summary_line_streaming_part, partIndex, totalParts)
                else stringResource(R.string.run_info_step_write),
                done = steps.writeDone,
                active = activePhase == SummaryPhase.WRITING_SUMMARY || activePhase == SummaryPhase.STRUCTURING,
                failed = isFailed && steps.titleDone && !steps.writeDone,
            )
        } else {
            RunInfoStepRow(
                label = if (steps.writeDone) stringResource(R.string.run_info_step_write_done)
                else if (totalParts > 1) stringResource(R.string.summary_line_streaming_part, partIndex, totalParts)
                else stringResource(R.string.run_info_step_write),
                done = steps.writeDone,
                active = activePhase == SummaryPhase.WRITING_SUMMARY || activePhase == SummaryPhase.STRUCTURING,
                failed = isFailed && steps.prefillDone && !steps.writeDone,
            )
            RunInfoStepRow(
                label = stringResource(R.string.run_info_step_title),
                done = steps.titleDone,
                active = activePhase == SummaryPhase.GENERATING_TITLE,
                failed = isFailed && steps.writeDone && !steps.titleDone,
            )
        }
        if (isDone && runMeta != null && runMeta.elapsedMs > 0L) {
            val sec = (runMeta.elapsedMs / 1000L).coerceAtLeast(1L).toInt()
            Text(
                stringResource(R.string.run_info_total, sec),
                style = MaterialTheme.typography.labelMedium,
                color = pal.Slate400,
            )
        }
    }
}

@Composable
private fun RunInfoStepRow(
    label: String,
    done: Boolean,
    active: Boolean,
    detail: String? = null,
    failed: Boolean = false,
) {
    val pal = LocalPrimeMinutesPalette.current
    val dotColor = when {
        failed -> Color(0xFFEF4444)
        done -> PrimeMinutesPalette.Success
        active -> pal.Sky
        else -> pal.Slate700
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        StatusDot(color = dotColor, pulsing = active, size = 8)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (done || active) pal.Slate200 else pal.Slate400,
            )
            if (!detail.isNullOrBlank()) {
                Text(detail, style = MaterialTheme.typography.labelSmall, color = pal.Slate400)
            }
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
fun CaptureAgentNotes(
    agent: AgentUiState,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    phase: SummaryPhase = SummaryPhase.IDLE,
    partIndex: Int = 1,
    readerDeferred: Boolean = false,
    hasUtterances: Boolean = true,
) {
    val pal = LocalPrimeMinutesPalette.current
    val st = agent.state
    if (st == null && phase == SummaryPhase.IDLE) return
    val isDeferred = readerDeferred || phase == SummaryPhase.DEFERRED_LOW_RAM
    val dotColor = if (isDeferred) PrimeMinutesPalette.Warning else st?.let { stateColor(it.state) } ?: pal.Sky
    val stripCopy = when {
        isDeferred -> stringResource(R.string.capture_strip_low_ram)
        phase == SummaryPhase.LOADING_MODEL || st?.state == AgentState.STARTING -> stringResource(R.string.capture_strip_loading)
        phase == SummaryPhase.WRITING_SUMMARY -> stringResource(R.string.capture_strip_writing_part, partIndex)
        !hasUtterances -> stringResource(R.string.capture_strip_ready)
        partIndex > 1 -> stringResource(R.string.capture_strip_listening_part, partIndex)
        else -> stringResource(R.string.capture_strip_listening)
    }
    val largeFont = largeText()
    val openLabel = stringResource(R.string.agent_title)
    studio.primeminutes.ui.components.DockedStrip(
        onClick = onOpen, onClickLabel = openLabel, modifier = modifier,
        leading = { StatusDot(dotColor, pulsing = !isDeferred && agent.working, size = 8) },
    ) {
        Text(
            stripCopy,
            style = MaterialTheme.typography.labelLarge,
            color = pal.Slate200,
            maxLines = if (largeFont) 2 else 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal data class RunInfoStepStates(
    val asrDone: Boolean,
    val prefillDone: Boolean,
    val writeDone: Boolean,
    val titleDone: Boolean,
)

internal fun computeRunInfoStepStates(
    phase: SummaryPhase,
    isDone: Boolean,
    isPrime8: Boolean,
): RunInfoStepStates {
    if (isDone || phase == SummaryPhase.DONE) {
        return RunInfoStepStates(asrDone = true, prefillDone = true, writeDone = true, titleDone = true)
    }
    if (phase == SummaryPhase.FAILED || phase == SummaryPhase.CANCELLED || phase == SummaryPhase.IDLE) {
        return RunInfoStepStates(asrDone = false, prefillDone = false, writeDone = false, titleDone = false)
    }
    val asrDone = phase in setOf(
        SummaryPhase.LOADING_MODEL,
        SummaryPhase.LISTENING_LIVE,
        SummaryPhase.PREFILLING,
        SummaryPhase.STRUCTURING,
        SummaryPhase.WRITING_SUMMARY,
        SummaryPhase.GENERATING_TITLE,
        SummaryPhase.FINALIZING,
    )
    val prefillDone = phase in setOf(
        SummaryPhase.STRUCTURING,
        SummaryPhase.WRITING_SUMMARY,
        SummaryPhase.GENERATING_TITLE,
        SummaryPhase.FINALIZING,
    )
    val writeDone = (phase == SummaryPhase.GENERATING_TITLE && !isPrime8) || phase == SummaryPhase.FINALIZING
    val titleDone = (phase == SummaryPhase.WRITING_SUMMARY && isPrime8) || phase == SummaryPhase.FINALIZING
    return RunInfoStepStates(asrDone = asrDone, prefillDone = prefillDone, writeDone = writeDone, titleDone = titleDone)
}

/** The phase to show: a finished meeting with a summary reads as done, whatever the state was left at. */
internal fun shownSummaryPhase(running: Boolean, hasSummary: Boolean, phase: SummaryPhase): SummaryPhase =
    if (!running && hasSummary && (phase == SummaryPhase.IDLE || phase == SummaryPhase.FAILED || phase == SummaryPhase.CANCELLED)) SummaryPhase.DONE
    else phase
