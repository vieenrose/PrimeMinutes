package studio.primeminutes

import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.semantics.liveRegion
import studio.primeminutes.core.events.SummaryPhase
import studio.primeminutes.core.events.SummaryRunMeta
import studio.primeminutes.ui.theme.EinkPolicy

// Redesign (2026-10) pieces of the meeting screen: the header (title + meta + speaker chips), the
// one-line AI status, the summary prose, the Notes tab, the compact player and the "now playing"
// jump. Stateless: they take state and callbacks, like SessionComponents.

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.primeminutes.data.speakerColorOn
import studio.primeminutes.ui.renderMarkdown
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.PrimeMinutesPalette
import studio.primeminutes.ui.theme.Radius
import studio.primeminutes.ui.theme.Spacing
import studio.primeminutes.ui.theme.TypeRole

private const val HEADER_SPEAKERS = 3

/** The meeting header: tappable title (21/700, wraps), then date · length and the speakers as tinted chips. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MeetingHeader(
    title: String,
    meta: String,
    speakers: List<Pair<Int, String>>,
    onTitleClick: (() -> Unit)?,
    /** Set while no speaker has a name yet: offers to name them. */
    onNameSpeakers: (() -> Unit)? = null,
) {
    val pal = LocalPrimeMinutesPalette.current
    val renameLabel = stringResource(R.string.action_rename)
    Column(Modifier.fillMaxWidth().padding(top = Spacing.xs, bottom = Spacing.md)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Two lines at most; a secondary clause (after ；) stays in the stored title, not in the header.
            Text(
                title.substringBefore('；').ifBlank { title }, style = TypeRole.meetingTitle(), color = pal.Slate200,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).semantics { heading() }
                    .then(if (onTitleClick != null) Modifier.clickable(role = Role.Button, onClickLabel = renameLabel, onClick = onTitleClick) else Modifier)
                    .testTag("meeting-title"),
            )
            // A visual cue only: the title itself carries the rename action for TalkBack.
            if (onTitleClick != null) androidx.compose.material3.Icon(
                Icons.Outlined.Edit, contentDescription = null, tint = pal.Ink3,
                modifier = Modifier.padding(start = 6.dp).size(18.dp)
                    .pointerInput(onTitleClick) { detectTapGestures { onTitleClick() } },
            )
        }
        Spacer(Modifier.height(Spacing.xs))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (meta.isNotBlank()) Text(meta, style = TypeRole.meta(), color = pal.Slate400)
            var allSpeakers by androidx.compose.runtime.saveable.rememberSaveable(title) { androidx.compose.runtime.mutableStateOf(false) }
            val folds = speakers.size > HEADER_SPEAKERS
            if (folds) Text(
                androidx.compose.ui.res.pluralStringResource(R.plurals.speakers_count, speakers.size, speakers.size) + if (allSpeakers) " ▴" else " ▾",
                style = TypeRole.meta(), color = pal.Sky,
                modifier = Modifier.clip(CircleShape).clickable(role = Role.Button) { allSpeakers = !allSpeakers }
                    .heightIn(min = 48.dp).wrapContentHeight().padding(horizontal = Spacing.sm).testTag("meeting-speakers-toggle"),
            )
            if (!folds || allSpeakers) speakers.forEach { (id, name) -> TintTag(name, Color(speakerColorOn(id, pal.isDark))) }
            if (onNameSpeakers != null) Text(
                stringResource(R.string.speaker_name_action), style = TypeRole.meta(), color = pal.Sky,
                modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onNameSpeakers)
                    .heightIn(min = 48.dp).wrapContentHeight().padding(horizontal = Spacing.sm).testTag("meeting-name-speakers"),
            )
        }
    }
}

/** A 6 dp tag: 12 % tint fill, solid text in the hue (speaker or note type). */
@Composable
internal fun TintTag(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(
        text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = color, maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.clip(RoundedCornerShape(Radius.Tag)).background(color.copy(alpha = PrimeMinutesPalette.SpeakerFillAlpha))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

/** The reader's line is shown while it works, over a summary, or to say it failed. A run stopped before its summary has
 *  no line: it would read "AI summary done" above "no summary yet". */
internal fun showsAgentLine(running: Boolean, hasSummary: Boolean, phase: SummaryPhase): Boolean =
    running || hasSummary || phase == SummaryPhase.FAILED

/** One line for the AI reader: a dot, phase-accurate status (or post-done provenance), and Details to open Summary Run Info. */
@Composable
internal fun AgentStatusLine(
    running: Boolean,
    onOpen: (() -> Unit)?,
    phase: SummaryPhase = if (running) SummaryPhase.WRITING_SUMMARY else SummaryPhase.DONE,
    partIndex: Int = 1,
    totalParts: Int = 1,
    doneMeta: SummaryRunMeta? = null,
) {
    val pal = LocalPrimeMinutesPalette.current
    val dotColor = when {
        phase == SummaryPhase.FAILED -> Color(0xFFEF4444)
        phase == SummaryPhase.DEFERRED_LOW_RAM -> PrimeMinutesPalette.Warning
        running -> PrimeMinutesPalette.Warning
        else -> PrimeMinutesPalette.Success
    }
    val statusText = when {
        running -> when (phase) {
            SummaryPhase.TRANSCRIBING -> stringResource(R.string.summary_line_transcribing)
            SummaryPhase.DEFERRED_LOW_RAM -> stringResource(R.string.capture_strip_low_ram)
            SummaryPhase.LOADING_MODEL -> stringResource(R.string.capture_strip_loading)
            SummaryPhase.PREFILLING -> stringResource(R.string.summary_line_prefilling)
            SummaryPhase.STRUCTURING -> stringResource(R.string.summary_line_structuring)
            SummaryPhase.WRITING_SUMMARY -> if (totalParts > 1) {
                stringResource(R.string.summary_line_streaming_part, partIndex, totalParts)
            } else {
                stringResource(R.string.summary_line_streaming)
            }
            SummaryPhase.GENERATING_TITLE -> stringResource(R.string.summary_line_naming)
            SummaryPhase.FINALIZING -> stringResource(R.string.top_status_finalizing)
            else -> stringResource(R.string.agent_status_reading)
        }
        phase == SummaryPhase.FAILED -> stringResource(R.string.phase_chip_failed)
        doneMeta != null && doneMeta.elapsedMs > 0L -> {
            val sec = (doneMeta.elapsedMs / 1000L).coerceAtLeast(1L).toInt()
            if (doneMeta.partsCount > 1) {
                stringResource(R.string.summary_line_done_parts, doneMeta.partsCount, sec)
            } else {
                stringResource(R.string.summary_line_done_single, sec)
            }
        }
        else -> stringResource(R.string.agent_status_summary_done)
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
        Spacer(Modifier.width(Spacing.sm))
        Text(
            statusText,
            style = TypeRole.meta(), color = pal.Slate400,
            modifier = Modifier.weight(1f).semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite },
        )
        if (onOpen != null) Text(
            stringResource(if (running) R.string.agent_see_process else R.string.summary_action_info),
            style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold,
            color = pal.Sky,
            modifier = Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onOpen)
                .heightIn(min = 48.dp).padding(horizontal = Spacing.sm, vertical = Spacing.sm).testTag("agent-see-process"),
        )
    }
}

/** The summary as prose: reading body (15.5 / 1.8), citation pills that seek, the AI disclaimer under it. */
@Composable
internal fun SummaryProse(summary: String, onSeek: ((Int) -> Unit)?, actions: studio.primeminutes.ui.ParagraphActions? = null) {
    val pal = LocalPrimeMinutesPalette.current
    Column(Modifier.fillMaxWidth()) {
        summary.split(Regex("\n\\s*\n")).filter { it.isNotBlank() }.forEachIndexed { idx, para ->
            androidx.compose.runtime.key("summary_blk_$idx") {
                studio.primeminutes.ui.ParagraphMenuBox(para.trim(), actions, Modifier.fillMaxWidth().padding(bottom = Spacing.md)) { m ->
                    studio.primeminutes.ui.CiteText(
                        studio.primeminutes.ui.colorSpeakerNames(
                            renderMarkdown(para.trim(), anchorColor = if (onSeek != null) pal.Sky else null, onSeek = onSeek),
                            studio.primeminutes.ui.LocalSpeakerNames.current,
                        ) { id -> Color(speakerColorOn(id, pal.isDark)) },
                        anchorColor = if (onSeek != null) pal.Sky else null,
                        style = TypeRole.readingBody(), color = pal.Slate200,
                        modifier = m.fillMaxWidth(),
                    )
                }
            }
        }
        Text(stringResource(R.string.summary_ai_caution), style = TypeRole.meta(), color = pal.Ink3)
    }
}

/** Block-stabilized streaming summary renderer: settled blocks never re-measure as activeTail grows. */
@Composable
internal fun SummaryProse(
    completedParts: List<String>,
    settledBlocks: List<String>,
    activeTail: String,
    isStreaming: Boolean,
    onSeek: ((Int) -> Unit)?,
    totalPartsEst: Int = 1,
    currentPartIndex: Int = 1,
) {
    val pal = LocalPrimeMinutesPalette.current
    val showCursor = isStreaming && EinkPolicy.motionAllowed(pal)
    Column(Modifier.fillMaxWidth()) {
        completedParts.forEachIndexed { partIdx, partText ->
            partText.split(Regex("\n\\s*\n")).filter { it.isNotBlank() }.forEachIndexed { blkIdx, para ->
                androidx.compose.runtime.key("part_${partIdx}_blk_${blkIdx}") {
                    studio.primeminutes.ui.CiteText(
                        studio.primeminutes.ui.colorSpeakerNames(
                            renderMarkdown(para.trim(), anchorColor = if (onSeek != null) pal.Sky else null, onSeek = onSeek),
                            studio.primeminutes.ui.LocalSpeakerNames.current,
                        ) { id -> Color(speakerColorOn(id, pal.isDark)) },
                        anchorColor = if (onSeek != null) pal.Sky else null,
                        style = TypeRole.readingBody(), color = pal.Slate200,
                        modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.md),
                    )
                }
            }
        }
        if (isStreaming && completedParts.isNotEmpty() && currentPartIndex > completedParts.size && totalPartsEst > 1) {
            Text(
                stringResource(R.string.summary_multipart_footer, currentPartIndex, totalPartsEst),
                style = TypeRole.meta(),
                color = pal.Slate400,
                modifier = Modifier.padding(vertical = Spacing.sm),
            )
        }
        settledBlocks.filter { it.isNotBlank() }.forEachIndexed { blkIdx, para ->
            androidx.compose.runtime.key("part_${currentPartIndex}_settled_${blkIdx}") {
                studio.primeminutes.ui.CiteText(
                    studio.primeminutes.ui.colorSpeakerNames(
                        renderMarkdown(para.trim(), anchorColor = pal.Slate400, onSeek = null),
                        studio.primeminutes.ui.LocalSpeakerNames.current,
                    ) { id -> Color(speakerColorOn(id, pal.isDark)) },
                    anchorColor = pal.Slate400,
                    style = TypeRole.readingBody(), color = pal.Slate200,
                    modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.md),
                )
            }
        }
        if (activeTail.isNotBlank()) {
            val tailDisplay = if (showCursor) "$activeTail ▍" else activeTail
            studio.primeminutes.ui.CiteText(
                studio.primeminutes.ui.colorSpeakerNames(
                    renderMarkdown(tailDisplay.trim(), anchorColor = pal.Slate400, onSeek = null),
                    studio.primeminutes.ui.LocalSpeakerNames.current,
                ) { id -> Color(speakerColorOn(id, pal.isDark)) },
                anchorColor = pal.Slate400,
                style = TypeRole.readingBody(), color = pal.Slate200,
                modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.md),
            )
        }
        if (!isStreaming) {
            Text(stringResource(R.string.summary_ai_caution), style = TypeRole.meta(), color = pal.Ink3)
        }
    }
}

/**
 * The compact player (56 dp): play, the speaker-lane scrubber, "1:48 / 7:38", speed; the chevron expands
 * to the full controls (±5 s, volume). Flat, hairline on top.
 */
@Composable
internal fun CompactPlayer(
    utterances: List<studio.primeminutes.core.events.TranscriptEvent.Utterance>,
    positionMs: Int, durationMs: Int, dragMs: Int?, isPlaying: Boolean, buffering: Boolean, activeIndex: Int,
    speed: Float, onSpeed: () -> Unit,
    expanded: Boolean, onExpand: () -> Unit,
    onPlayPause: () -> Unit, onSeekTo: (Int) -> Unit, onDragChange: (Int?) -> Unit,
    focusSpeaker: Int? = null,
) {
    val pal = LocalPrimeMinutesPalette.current
    val shown = dragMs ?: positionMs
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(contentAlignment = Alignment.Center) {
            Surface(
                onClick = onPlayPause, shape = CircleShape, color = pal.Sky,
                // OnSky, not white: white on the dark theme's light blue is only 2.5:1.
                modifier = Modifier.size(48.dp).testTag("player-play"),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = stringResource(if (isPlaying) R.string.cd_pause else R.string.cd_play),
                        tint = pal.OnSky, modifier = Modifier.size(24.dp),
                    )
                }
            }
            if (buffering) CircularProgressIndicator(Modifier.size(48.dp), color = pal.Sky, strokeWidth = 2.dp)
        }
        Spacer(Modifier.width(Spacing.md))
        Column(Modifier.weight(1f)) {
            TimelineStrip(
                utterances = utterances, durationMs = durationMs, activeIndex = activeIndex, progressMs = shown,
                onSeekTo = onSeekTo, onDragChange = onDragChange,
                modifier = Modifier.fillMaxWidth().height(14.dp),
                focusSpeaker = focusSpeaker,
            )
            Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
                Text(fmtMs(shown), style = MaterialTheme.typography.labelSmall, color = pal.Slate400)
                Spacer(Modifier.weight(1f))
                Text(fmtMs(durationMs), style = MaterialTheme.typography.labelSmall, color = pal.Slate400)
            }
        }
        Spacer(Modifier.width(Spacing.sm))
        SpeedChip(speed, onSpeed)
        IconButton(onClick = onExpand) {
            Icon(if (expanded) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
                contentDescription = stringResource(R.string.player_more), tint = pal.Slate400)
        }
    }
}

@Composable
internal fun SpeedChip(speed: Float, onSpeed: () -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    val sp = if (speed % 1f == 0f) "${speed.toInt()}×" else "${speed}×"
    val spLabel = stringResource(R.string.player_speed, sp)
    Box(
        Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onSpeed)
            .semantics { contentDescription = spLabel }.testTag("player-speed"),
        contentAlignment = Alignment.Center,
    ) {
        Text(sp, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = pal.Slate200,
            maxLines = 1, softWrap = false,
            modifier = Modifier.clip(CircleShape).background(pal.Fill).padding(horizontal = 6.dp, vertical = 4.dp))
    }
}

/** The floating "目前播放" pill: back to the line that is playing when it scrolled out of view. */
@Composable
internal fun NowPlayingJump(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val pal = LocalPrimeMinutesPalette.current
    Surface(
        onClick = onClick, shape = CircleShape, color = pal.Slate800,
        shadowElevation = if (pal.isEink) 0.dp else 3.dp,
        border = androidx.compose.foundation.BorderStroke(1.dp, pal.Hairline),
        modifier = modifier.heightIn(min = 48.dp).testTag("jump-now-playing"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
            Icon(Icons.Filled.MyLocation, contentDescription = null, tint = pal.Sky, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.jump_now_playing), style = MaterialTheme.typography.labelLarge, color = pal.Slate200, fontWeight = FontWeight.SemiBold)
        }
    }
}

/**
 * The citation preview: the few transcript turns around a cited moment, docked just above the player
 * (never over it). The cited turn — then the playing one — is highlighted as in the transcript; ✕ or a
 * downward swipe closes it, 「看完整逐字稿 →」 opens the transcript at the cited line.
 */
@Composable
internal fun CitePreviewPanel(
    utterances: List<studio.primeminutes.core.events.TranscriptEvent.Utterance>,
    window: IntRange, highlighted: Int,
    speakerLabel: (Int) -> String,
    maxHeight: androidx.compose.ui.unit.Dp,
    onSeek: (Double) -> Unit, onOpenTranscript: () -> Unit, onClose: () -> Unit,
) {
    val pal = LocalPrimeMinutesPalette.current
    val label = stringResource(R.string.cite_preview_label)
    var dragged by androidx.compose.runtime.remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val swipePx = with(androidx.compose.ui.platform.LocalDensity.current) { 48.dp.toPx() }
    Surface(
        color = pal.PanelSurface, shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, pal.Hairline),
        shadowElevation = if (pal.isEink) 0.dp else 2.dp,
        modifier = Modifier.fillMaxWidth().heightIn(max = maxHeight).testTag("cite-preview")
            .semantics { contentDescription = label; paneTitle = label }
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = { dragged = 0f },
                    onDragEnd = { if (dragged > swipePx) onClose(); dragged = 0f },
                    onDragCancel = { dragged = 0f },
                ) { _, dy -> dragged += dy }
            },
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.cite_preview_full), style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold, color = pal.Sky,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button, onClick = onOpenTranscript)
                        .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 10.dp).testTag("cite-preview-full"),
                )
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onClose, modifier = Modifier.testTag("cite-preview-close")) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cite_preview_close), tint = pal.Slate400)
                }
            }
            androidx.compose.material3.HorizontalDivider(color = pal.Hairline)
            // The highlighted turn is kept in view: long turns push it below the fold of a 30 % panel.
            val list = androidx.compose.foundation.lazy.rememberLazyListState()
            androidx.compose.runtime.LaunchedEffect(window, highlighted) {
                if (highlighted in window) runCatching { list.animateScrollToItem(highlighted - window.first) }
            }
            androidx.compose.foundation.lazy.LazyColumn(state = list, modifier = Modifier.fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = Spacing.sm)) {
                items(window.toList(), key = { it }) { i ->
                    val u = utterances.getOrNull(i) ?: return@items
                    val active = i == highlighted
                    Column(
                        Modifier.fillMaxWidth()
                            .background(if (active) pal.Slate200.copy(alpha = if (pal.isEink) 0.12f else 0.07f) else Color.Transparent)
                            .then(if (active) Modifier.semantics { selected = true } else Modifier)
                            .clickable { onSeek(u.startSec) }
                            .padding(vertical = 4.dp, horizontal = Spacing.md),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            u.speaker?.let { sid -> TranscriptSpeakerChip(speakerLabel(sid), sid); Spacer(Modifier.width(6.dp)) }
                            val timeStyle = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
                            if (active) Text("▶ ${fmt(u.startSec)}", style = timeStyle, fontWeight = FontWeight.Bold, color = pal.Slate200)
                            else Text(fmt(u.startSec), style = timeStyle, color = pal.Slate400)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(u.text, style = MaterialTheme.typography.bodyLarge, color = pal.Slate200,
                            maxLines = if (active) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/**
 * A tap anywhere in this content closes the citation preview (when [enabled]). Seen on the way down,
 * before the children: a citation tapped there closes the old preview, then opens its own. Scrolls
 * (a consumed move) do not count as taps.
 */
internal fun Modifier.citeDismissOnTap(enabled: Boolean, onDismiss: () -> Unit): Modifier =
    if (!enabled) this else pointerInput(Unit) {
        awaitEachGesture {
            val pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial
            val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
            val slop = viewConfiguration.touchSlop
            while (true) {
                val change = awaitPointerEvent(pass).changes.firstOrNull { it.id == down.id } ?: break
                if ((change.position - down.position).getDistance() > slop) break   // a scroll, not a tap
                if (!change.pressed) { onDismiss(); break }
            }
        }
    }
