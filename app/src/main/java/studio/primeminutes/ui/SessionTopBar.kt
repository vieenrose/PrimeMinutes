package studio.primeminutes.ui

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Summarize
import androidx.compose.material.icons.filled.Title
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FindReplace
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import studio.primeminutes.R
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.PrimeMinutesPalette
import studio.primeminutes.ui.theme.statusColor
import studio.primeminutes.ui.theme.Spacing
import androidx.compose.animation.core.animateFloat
import studio.primeminutes.core.events.SummaryEngineFlavor
import studio.primeminutes.core.events.SummaryPhase
import studio.primeminutes.ui.theme.EinkPolicy

/**
 * Prime Minutes 2.0 session top bar: back · title · search · ONE overflow. The nine-icon strip is gone —
 * re-run actions, exports and settings all live in the sectioned overflow menu, because they're
 * rare; permanent chrome is reserved for navigation and the transcript search. Status line and
 * the run progress bar sit under the bar, as before.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SessionTopBar(
    cover: androidx.compose.ui.graphics.ImageBitmap?,
    title: String?,
    status: String,
    running: Boolean,
    progress: Float,
    transcriptAvailable: Boolean,
    statusIsError: Boolean,
    onBack: () -> Unit,
    onStop: () -> Unit,
    // ⏭ while this session is a live/processing run of a saved capture: start recording the next
    // talk immediately — the interrupted processing stays pending for the queue.
    showNextTalk: Boolean,
    onNextTalk: () -> Unit,
    onSearch: () -> Unit,
    canReTranscribe: Boolean, onReTranscribe: () -> Unit,
    canReSummarize: Boolean, onReSummarize: () -> Unit,
    adjustingSpeakers: Boolean = false, onAdjustSpeakers: (() -> Unit)? = null,
    /** An interrupted run left a checkpoint: continue it instead of starting over. */
    canResume: Boolean = false, onResume: () -> Unit = {},
    canExport: Boolean,
    onSettings: () -> Unit,
    /** "Ask this meeting" in the ⋮ menu; null when the in-meeting Ask is not available. */
    onAskMeeting: (() -> Unit)? = null,
    /** "Share" (the one Share sheet: what, then where); null when the open meeting is not a library entry. */
    onShare: (() -> Unit)? = null,
    /** Tap on the title: edit it (null → not editable, e.g. no title yet). */
    onTitleClick: (() -> Unit)? = null,
    /** Undo / Redo of transcript hand-edits; the pair shows once there is something to undo or redo. */
    canUndo: Boolean = false, canRedo: Boolean = false,
    onUndo: () -> Unit = {}, onRedo: () -> Unit = {},
    /** Collapses the bar as the session content scrolls (null: pinned). */
    scrollBehavior: TopAppBarScrollBehavior? = null,
    /** Redesign ⋯ entries (null: not offered). Copy and edit of the summary moved here from its card. */
    onRename: (() -> Unit)? = null,
    onCopySummary: (() -> Unit)? = null,
    onEditSummary: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onReplace: (() -> Unit)? = null,
    /** Redesign: the title lives in the content header, the bar keeps back · search · share · ⋯. */
    showTitle: Boolean = true,
    summaryPhase: SummaryPhase = SummaryPhase.IDLE,
    partIndex: Int = 1,
    totalPartsEst: Int = 1,
    engineFlavor: SummaryEngineFlavor = SummaryEngineFlavor.PRIME6,
) {
    val pal = LocalPrimeMinutesPalette.current
    // statusBarsPadding: as a Scaffold topBar this composable owns its own inset — without it the
    // bar draws under the clock on edge-to-edge phones (unnoticed on Boox, whose status bar keeps
    // an opaque strip above the app).
    Column(Modifier.fillMaxWidth().background(pal.Slate900Grad).statusBarsPadding()) {
        // M3 top app bar; with [scrollBehavior] it slides away while the content scrolls up (the
        // status line, progress bar and the sticky tabs below stay put).
        TopAppBar(
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = pal.Slate200)
                }
            },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    cover?.let {
                        androidx.compose.foundation.Image(
                            bitmap = it,
                            contentDescription = null,
                            modifier = Modifier.padding(end = Spacing.sm).size(26.dp).clip(RoundedCornerShape(7.dp)),
                        )
                    }
                    if (showTitle) Text(
                        title ?: stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = pal.Slate200,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (onTitleClick != null) Modifier.clickable(onClick = onTitleClick) else Modifier,
                    )
                }
            },
            actions = {
                if (showNextTalk) {
                    IconButton(onClick = onNextTalk) {
                        Icon(Icons.Filled.SkipNext, contentDescription = stringResource(R.string.cd_next_talk), tint = pal.Sky)
                    }
                }
                if (running) {
                    // Labelled: a lone red square does not say that the work can be resumed or that it stops processing.
                    androidx.compose.material3.TextButton(onClick = onStop) {
                        Icon(Icons.Filled.Stop, contentDescription = stringResource(R.string.stop_resumable), tint = PrimeMinutesPalette.Red,
                            modifier = Modifier.size(18.dp))
                        Text(stringResource(R.string.stop), color = PrimeMinutesPalette.Red, maxLines = 1)
                    }
                }
                if (canUndo || canRedo) {
                    IconButton(onClick = onUndo, enabled = canUndo) {
                        Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = stringResource(R.string.undo),
                            tint = if (canUndo) pal.Slate200 else pal.Slate400.copy(alpha = 0.4f))
                    }
                    IconButton(onClick = onRedo, enabled = canRedo) {
                        Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = stringResource(R.string.redo),
                            tint = if (canRedo) pal.Slate200 else pal.Slate400.copy(alpha = 0.4f))
                    }
                }
                if (transcriptAvailable) {
                    IconButton(onClick = onSearch) {
                        Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.search_transcript), tint = pal.Slate200)
                    }
                }
                if (canExport && onShare != null) {
                    IconButton(onClick = onShare, modifier = Modifier.testTag("bar-share")) {
                        Icon(Icons.Filled.Share, contentDescription = stringResource(R.string.share_title), tint = pal.Slate200)
                    }
                }
                OverflowMenu(
                    canReTranscribe, onReTranscribe, canReSummarize, onReSummarize,
                    canResume, onResume,
                    canExport, onSettings, onAskMeeting, onShare,
                    onRename, onCopySummary, onEditSummary, onDelete, onReplace,
                    adjustingSpeakers, onAdjustSpeakers,
                )
            },
            windowInsets = androidx.compose.foundation.layout.WindowInsets(0),
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent),
            scrollBehavior = scrollBehavior,
        )
        // A healthy idle status ("Loaded session — N lines") is two-second information, not
        // permanent chrome: show it muted and let it disappear after a beat. Errors and live-run
        // status keep their color and stay put.
        var statusVisible by remember(status, running, statusIsError) { mutableStateOf(true) }
        LaunchedEffect(status, running, statusIsError) {
            if (status.isNotBlank() && !running && !statusIsError) {
                kotlinx.coroutines.delay(5000)
                statusVisible = false
            }
        }
        val pct = (progress * 100f).toInt().coerceIn(0, 99)
        val displayStatus = if (running && summaryPhase != SummaryPhase.IDLE) {
            when (summaryPhase) {
                SummaryPhase.LOADING_MODEL -> androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.capture_strip_loading)
                SummaryPhase.TRANSCRIBING -> androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.top_status_transcribing, pct)
                SummaryPhase.PREFILLING -> if (totalPartsEst > 1) {
                    androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.top_status_prefilling_part, partIndex, totalPartsEst, pct)
                } else {
                    androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.top_status_prefilling, pct)
                }
                SummaryPhase.STRUCTURING -> androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.top_status_structuring, pct)
                SummaryPhase.WRITING_SUMMARY -> when {
                    engineFlavor == SummaryEngineFlavor.PRIME8 -> androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.top_status_writing_brief, pct)
                    totalPartsEst > 1 -> androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.top_status_writing_part, partIndex, totalPartsEst, pct)
                    else -> androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.top_status_writing_single, pct)
                }
                SummaryPhase.GENERATING_TITLE -> androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.top_status_generating_title, pct)
                SummaryPhase.FINALIZING -> androidx.compose.ui.res.stringResource(studio.primeminutes.R.string.top_status_finalizing)
                else -> status
            }
        } else {
            status
        }
        val largeFont = largeText()
        if (displayStatus.isNotBlank() && statusVisible) {
            val idle = !running && !statusIsError
            Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    displayStatus,
                    style = if (idle) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium,
                    color = if (idle) pal.Slate400 else statusColor(running, transcriptAvailable, statusIsError),
                    maxLines = if (largeFont) 2 else 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (running && !largeFont) studio.primeminutes.ui.HwStatusLine(Modifier.padding(start = Spacing.sm))
            }
            if (running && largeFont) {
                studio.primeminutes.ui.HwStatusLine(Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            }
        } else if (!running && !statusIsError) {
            // The idle line has faded (or there is none): keep its height so the tabs below
            // don't jump between sessions or tabs.
            Spacer(Modifier.height(Spacing.lg))
        }
        if (running) {
            val barProgress = if (EinkPolicy.motionAllowed(pal)) {
                val animatedProgress by androidx.compose.animation.core.animateFloatAsState(
                    targetValue = progress.coerceIn(0f, 1f),
                    label = "top_bar_progress",
                )
                animatedProgress
            } else {
                progress.coerceIn(0f, 1f)
            }
            val showShimmer = EinkPolicy.motionAllowed(pal) &&
                (summaryPhase == SummaryPhase.LOADING_MODEL || summaryPhase == SummaryPhase.GENERATING_TITLE)
            Box(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg)) {
                LinearProgressIndicator(
                    progress = { barProgress },
                    color = pal.Sky, trackColor = pal.Slate700,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (showShimmer) {
                    val inf = androidx.compose.animation.core.rememberInfiniteTransition(label = "top_bar_shimmer")
                    val alpha by inf.animateFloat(
                        initialValue = 0.12f,
                        targetValue = 0.35f,
                        animationSpec = androidx.compose.animation.core.infiniteRepeatable<Float>(
                            animation = androidx.compose.animation.core.tween(900),
                            repeatMode = androidx.compose.animation.core.RepeatMode.Reverse,
                        ),
                        label = "shimmer_alpha",
                    )
                    Box(Modifier.fillMaxWidth().height(4.dp).background(pal.Sky.copy(alpha = alpha)))
                }
            }
        }
    }
}

@Composable
private fun OverflowMenu(
    canReTranscribe: Boolean, onReTranscribe: () -> Unit,
    canReSummarize: Boolean, onReSummarize: () -> Unit,
    canResume: Boolean, onResume: () -> Unit,
    canExport: Boolean,
    onSettings: () -> Unit,
    onAskMeeting: (() -> Unit)?,
    onShare: (() -> Unit)?,
    onRename: (() -> Unit)? = null,
    onCopySummary: (() -> Unit)? = null,
    onEditSummary: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onReplace: (() -> Unit)? = null,
    adjustingSpeakers: Boolean = false,
    onAdjustSpeakers: (() -> Unit)? = null,
) {
    val pal = LocalPrimeMinutesPalette.current
    var open by remember { mutableStateOf(false) }
    fun pick(action: () -> Unit): () -> Unit = { open = false; action() }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.cd_more_options), tint = pal.Slate200)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            // --- this meeting's text ---
            if (onRename != null) DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.Title, null, Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.action_rename)) }, onClick = pick(onRename))
            if (onCopySummary != null) DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.ContentCopy, null, Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.cd_copy_summary)) }, onClick = pick(onCopySummary))
            if (onEditSummary != null) DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.Edit, null, Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.cd_edit_summary)) }, onClick = pick(onEditSummary))
            if (onReplace != null) DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.FindReplace, null, Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.replace_title)) }, onClick = pick(onReplace), modifier = Modifier.testTag("menu-find-replace"))
            if (onRename != null || onCopySummary != null || onEditSummary != null || onReplace != null) HorizontalDivider()
            // --- re-run ---
            if (canResume) DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.PlayArrow, null, Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.action_resume)) }, onClick = pick(onResume))
            if (canReTranscribe) DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.re_transcribe)) }, onClick = pick(onReTranscribe))
            if (canReSummarize) DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.Summarize, null, Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.re_summarize)) }, onClick = pick(onReSummarize))
            if (canResume || canReTranscribe || canReSummarize) HorizontalDivider()
            if (onAdjustSpeakers != null) {
                DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.UnfoldMore, null, Modifier.size(18.dp)) },
                    text = { Text(stringResource(if (adjustingSpeakers) R.string.menu_adjust_speakers_done else R.string.menu_adjust_speakers)) },
                    onClick = pick(onAdjustSpeakers), modifier = Modifier.testTag("menu-adjust-speakers"))
                HorizontalDivider()
            }
            if (onAskMeeting != null) {
                DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.AutoAwesome, null, Modifier.size(18.dp)) },
                    text = { Text(stringResource(R.string.ask_meeting_title)) }, onClick = pick(onAskMeeting),
                    modifier = Modifier.testTag("menu-ask-meeting"))
                HorizontalDivider()
            }
            // --- sharing (disabled while running): one entry, the Share sheet picks what and where ---
            if (canExport && onShare != null) {
                DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.Share, null, Modifier.size(18.dp)) },
                    text = { Text(stringResource(R.string.share_title)) }, onClick = pick(onShare),
                    modifier = Modifier.testTag("menu-share"))
                HorizontalDivider()
            }
            DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.Tune, null, Modifier.size(18.dp)) },
                text = { Text(stringResource(R.string.cd_settings)) }, onClick = pick(onSettings))
            if (onDelete != null) {
                HorizontalDivider()
                DropdownMenuItem(leadingIcon = { Icon(Icons.Filled.Delete, null, Modifier.size(18.dp), tint = pal.Record) },
                    text = { Text(stringResource(R.string.action_delete), color = pal.Record) }, onClick = pick(onDelete))
            }
        }
    }
}


/**
 * Redesign: the meeting's segmented control 摘要 / 逐字稿 — a fill track with a raised
 * selected segment. Each segment is a [Role.Tab] with its selected state (TalkBack: "tab, selected").
 */
@Composable
fun SessionSegmented(selected: Int, labels: List<String>, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    val pal = LocalPrimeMinutesPalette.current
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(pal.Fill).padding(3.dp).selectableGroup()
            .testTag("session-segmented"),
    ) {
        labels.forEachIndexed { i, label ->
            val on = i == selected
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(9.dp))
                    .background(if (on) (if (pal.isDark) pal.Slate700 else pal.Slate800) else Color.Transparent)
                    .then(if (on && !pal.isDark) Modifier.border(1.dp, pal.Hairline, RoundedCornerShape(9.dp)) else Modifier)
                    .selectable(selected = on, role = Role.Tab, onClick = { onSelect(i) })
                    .padding(horizontal = Spacing.xs, vertical = Spacing.sm),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) pal.Slate200 else pal.Slate400)
            }
        }
    }
}
