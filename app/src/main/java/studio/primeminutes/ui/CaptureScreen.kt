package studio.primeminutes.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.animation.core.animateFloat

import androidx.compose.ui.draw.alpha

import androidx.compose.foundation.shape.CircleShape

import androidx.compose.foundation.layout.IntrinsicSize

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.layout.onPlaced
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import studio.primeminutes.ui.confirm
import studio.primeminutes.ui.reject
import studio.primeminutes.ui.toggleOn
import studio.primeminutes.ui.toggleOff
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import studio.primeminutes.R
import studio.primeminutes.data.speakerColorOn
import studio.primeminutes.data.speakerLabel
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.PrimeMinutesPalette
import studio.primeminutes.ui.theme.Spacing
import studio.primeminutes.ui.theme.EinkPolicy
import studio.primeminutes.ui.theme.Motion
import studio.primeminutes.ui.theme.TypeRole

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.Canvas
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle

/**
 * Full-screen capture — the recording booth. A top bar (back · recording pill · ⋯), a scrolling
 * waveform, the live transcript filling everything from 0:00 (top-aligned: it grows down from the
 * top edge), the agent's line pinned above the controls, and a round stop button with a quiet
 * "next talk" beside it. The CPU / RAM / battery meters stay out of sight unless something needs
 * attention (heat, memory, battery, load) or the user pins them from the ⋯ menu.
 * Back leaves the recording running (Studio shows a live banner to return here).
 */
@Composable
fun CaptureScreen(
    isRecording: Boolean,
    recSeconds: Int,
    micLevel: Float,
    utterances: List<TranscriptEvent.Utterance>,
    /** Leading [utterances] that are settled; the rest are provisional (speaker may still change). */
    stable: Int = 0,
    /** The meeting-reading agent, when it runs live alongside the recording. */
    agent: AgentUiState? = null,
    /** Shown under the waiting state, e.g. a first-run model download (the mic records meanwhile). */
    notice: String? = null,
    onNextTalk: () -> Unit,
    onStop: () -> Unit,
    onBack: () -> Unit,
    summaryPhase: studio.primeminutes.core.events.SummaryPhase = studio.primeminutes.core.events.SummaryPhase.IDLE,
    partIndex: Int = 1,
    readerDeferred: Boolean = false,
    /** Tapping the AI-notes line / card opens the full Agent panel. */
    onOpenAgent: () -> Unit = {},
) {
    val pal = LocalPrimeMinutesPalette.current
    // A meeting is watched, not touched: keep the screen on while recording.
    val keepOnView = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(isRecording) {
        keepOnView.keepScreenOn = isRecording
        onDispose { keepOnView.keepScreenOn = false }
    }
    // Recording without models: nothing is listening to the words yet, and no AI is loading.
    val offline = notice == stringResource(R.string.capture_offline_banner)
    val ctx = LocalContext.current
    val summarizes = remember { studio.primeminutes.core.models.LlmRegistry.summarizerSupported(studio.primeminutes.core.config.ConfigStore.totalMem(ctx)) }
    var metersPinned by remember { mutableStateOf(studio.primeminutes.core.config.ThemeStore.loadCaptureMeters(ctx)) }
    val landscape = studio.primeminutes.ui.components.rememberIsLandscape()
    // The list position and the follow flag live here, above the portrait/landscape branches, so a
    // rotation keeps them, and the find bar (#54) can pause following while it is open.
    val listState = rememberLazyListState()
    val follow = remember { mutableStateOf(true) }
    val search = rememberCaptureSearch()
    val found = search.results(utterances)
    val closeSearch = { follow.value = search.close() }
    // Back closes the find bar first, then leaves the screen.
    androidx.activity.compose.BackHandler(enabled = search.isOpen, onBack = closeSearch)
    // Typing in the find bar: the agent line and the buttons would sit under the keyboard anyway, so
    // they step aside and the transcript gets the room above it.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val ime = WindowInsets.ime
    val imeUp by remember(ime, density) { androidx.compose.runtime.derivedStateOf { ime.getBottom(density) > 0 } }
    val typing = search.isOpen && imeUp
    Column(
        Modifier
            .fillMaxSize()
            .background(pal.Slate900Grad)
            .statusBarsPadding()
            .navigationBarsPadding()
            .then(if (search.isOpen) Modifier.imePadding() else Modifier),
    ) {
        // Before the first words (no transcript yet) the pill says what is happening — e.g. models
        // loading — instead of a clock nobody is waiting on (iOS shows the status the same way).
        val pillStatus = notice?.takeIf { it.isNotBlank() && utterances.isEmpty() && !offline }
        val onSearch = if (search.isOpen || utterances.isEmpty()) null else ({ search.open(follow.value); follow.value = false })
        CaptureTopBar(isRecording, recSeconds, pillStatus, metersPinned, onBack, onSearch) {
            metersPinned = !metersPinned
            studio.primeminutes.core.config.ThemeStore.saveCaptureMeters(ctx, metersPinned)
        }
        Column(Modifier.weight(1f).padding(horizontal = Spacing.lg)) {
            if (isRecording) CaptureMeters(metersPinned, Modifier.padding(bottom = Spacing.sm))
            if (landscape) {
                Row(Modifier.weight(1f)) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        WaveformStrip(micLevel, isRecording)
                        Spacer(Modifier.weight(1f))
                        if (!typing) {
                            agent?.takeIf { summarizes && !offline }?.let { AgentLine(it, utterances, onOpenAgent, summaryPhase, partIndex, readerDeferred) }
                            CaptureButtons(isRecording, onNextTalk, onStop, sideBySide = true)
                        }
                    }
                    Spacer(Modifier.width(Spacing.xl))
                    Column(Modifier.weight(1.2f).fillMaxHeight()) {
                        TranscriptPanel(utterances, stable, notice, listState, follow, search, found, closeSearch)
                    }
                }
                Spacer(Modifier.height(Spacing.sm))
            } else {
                WaveformStrip(micLevel, isRecording)
                Spacer(Modifier.height(Spacing.sm))
                TranscriptPanel(utterances, stable, notice, listState, follow, search, found, closeSearch)
                if (!typing) {
                    agent?.takeIf { summarizes && !offline }?.let { AgentLine(it, utterances, onOpenAgent, summaryPhase, partIndex, readerDeferred) }
                    CaptureButtons(isRecording, onNextTalk, onStop)
                }
                Spacer(Modifier.height(Spacing.sm))
            }
        }
    }
}

@Composable
private fun CaptureTopBar(
    isRecording: Boolean,
    recSeconds: Int,
    status: String?,
    metersPinned: Boolean,
    onBack: () -> Unit,
    /** Opens the find bar; null hides the button (no transcript yet, or the bar is open). */
    onSearch: (() -> Unit)?,
    onToggleMeters: () -> Unit,
) {
    val pal = LocalPrimeMinutesPalette.current
    Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = Spacing.xs)) {
        IconButton(onClick = onBack, modifier = Modifier.align(Alignment.CenterStart)) {
            Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = pal.Slate200)
        }
        // Centred: as much room on both sides as the wider end takes (two buttons with search).
        RecordingPill(isRecording, recSeconds, status,
            Modifier.align(Alignment.Center).padding(horizontal = if (onSearch != null) 100.dp else 52.dp))
        if (onSearch != null) IconButton(onClick = onSearch, modifier = Modifier.align(Alignment.CenterEnd).padding(end = 48.dp)) {
            Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.search_transcript), tint = pal.Slate200)
        }
        Box(Modifier.align(Alignment.CenterEnd)) {
            var open by remember { mutableStateOf(false) }
            IconButton(onClick = { open = true }) {
                Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.cd_more_options), tint = pal.Slate200)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.menu_show_meters)) },
                    trailingIcon = { if (metersPinned) Icon(Icons.Filled.Check, contentDescription = null) },
                    onClick = { open = false; onToggleMeters() },
                )
            }
        }
    }
}

/** Centred pill: pulsing red dot + elapsed time (tabular, no shift per tick). */
@Composable
private fun RecordingPill(isRecording: Boolean, recSeconds: Int, status: String?, modifier: Modifier = Modifier) {
    val pal = LocalPrimeMinutesPalette.current
    val cd = stringResource(R.string.a11y_rec_pill, recSeconds / 60, recSeconds % 60)
    Row(
        modifier.clip(CircleShape).background(pal.InsetSurface)
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .clearAndSetSemantics {
                if (status != null) { contentDescription = status; liveRegion = LiveRegionMode.Polite }
                else if (isRecording) contentDescription = cd
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isRecording) {
            RecDot()
            Spacer(Modifier.width(Spacing.sm))
        }
        Text(
            status ?: if (isRecording) studio.primeminutes.fmtSec(recSeconds) else stringResource(R.string.capture_title),
            style = if (status != null) MaterialTheme.typography.titleSmall
                else MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            fontWeight = FontWeight.Medium,
            color = pal.Slate200,
            maxLines = 1,
        )
    }
}

/** Pulsing red "on air" dot (static on e-ink). */
@Composable
private fun RecDot() {
    val pal = LocalPrimeMinutesPalette.current
    val a = if (!EinkPolicy.motionAllowed(pal)) 1f else {
        val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "rec")
        t.animateFloat(1f, 0.25f, androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(Motion.medium4 + Motion.short4), androidx.compose.animation.core.RepeatMode.Reverse), label = "rec-a").value
    }
    Box(Modifier.size(10.dp).alpha(a).clip(CircleShape).background(PrimeMinutesPalette.Red))
}

private const val WAVE_BARS = 64

/**
 * Scrolling level strip: one bar per 50 ms from [micLevel], newest on the right. The samples live in
 * a ring buffer and only a frame counter is state, so the Canvas redraws without recomposing the
 * screen. E-ink gets the static 5-step meter instead (no 20 Hz repaint).
 */
@Composable
private fun WaveformStrip(micLevel: Float, active: Boolean) {
    val pal = LocalPrimeMinutesPalette.current
    val mod = Modifier.fillMaxWidth().height(40.dp).semantics { invisibleToUser() }
    if (!EinkPolicy.motionAllowed(pal)) {
        Box(mod, contentAlignment = Alignment.Center) { MicLevelBars(micLevel, pal.Record, scale = 2f) }
        return
    }
    val level = androidx.compose.runtime.rememberUpdatedState(micLevel)
    val ring = remember { FloatArray(WAVE_BARS) }
    var head by remember { mutableStateOf(0) }   // total samples written; drives the redraw
    LaunchedEffect(active) {
        while (active) {
            ring[head % WAVE_BARS] = level.value.coerceIn(0f, 1f)
            head++
            kotlinx.coroutines.delay(50)
        }
    }
    val color = pal.Record
    Canvas(mod) {
        val n = head
        val slot = size.width / WAVE_BARS
        val barW = slot * 0.55f
        val minH = 4.dp.toPx()
        for (k in 0 until WAVE_BARS) {
            // k = 0 is the oldest visible bar (left edge).
            val idx = n - WAVE_BARS + k
            val v = if (idx < 0) 0f else ring[idx % WAVE_BARS]
            val h = (minH + v * (size.height - minH)).coerceAtMost(size.height)
            val alpha = if (k < WAVE_BARS * 35 / 100) 0.35f else 1f
            drawRoundRect(
                color.copy(alpha = alpha),
                topLeft = Offset(k * slot + (slot - barW) / 2, (size.height - h) / 2),
                size = Size(barW, h),
                cornerRadius = CornerRadius(barW / 2),
            )
        }
    }
}

/** The agent's line (then card of latest notes), pinned above the controls; tap opens the Agent panel. */
@Composable
private fun AgentLine(
    agent: AgentUiState,
    utterances: List<TranscriptEvent.Utterance>,
    onOpen: () -> Unit,
    phase: studio.primeminutes.core.events.SummaryPhase = studio.primeminutes.core.events.SummaryPhase.IDLE,
    partIndex: Int = 1,
    readerDeferred: Boolean = false,
) {
    // The live notes name speakers as the booth does (S2 → 語者 2 / 说话人 2 / Speaker 2).
    val known = utterances.mapNotNull { u -> u.speaker }.toSet().ifEmpty { null }
    CompositionLocalProvider(LocalSpeakerRefs provides { t ->
        studio.primeminutes.core.reader.SpeakerRefs.resolveNeutral(t, named = { null }, known = known)
    }) {
        val pal = LocalPrimeMinutesPalette.current
        CaptureAgentNotes(
            agent = agent,
            onOpen = onOpen,
            modifier = if (EinkPolicy.motionAllowed(pal)) Modifier.animateContentSize() else Modifier,
            phase = phase,
            partIndex = maxOf(partIndex, agent.state?.window ?: 1),
            readerDeferred = readerDeferred,
            hasUtterances = utterances.isNotEmpty(),
        )
    }
}

/** The live transcript, on a surface that fills all remaining height from 0:00. Lines start at the
 *  TOP edge and grow downward; once the list overflows it follows the newest words unless the user
 *  scrolled up (then a "Latest" chip brings them back). The find bar, when open, sits above it. */
@Composable
private fun ColumnScope.TranscriptPanel(
    utterances: List<TranscriptEvent.Utterance>,
    stable: Int,
    notice: String?,
    listState: androidx.compose.foundation.lazy.LazyListState,
    follow: androidx.compose.runtime.MutableState<Boolean>,
    search: CaptureSearchState,
    found: LiveSearchResult,
    onCloseSearch: () -> Unit,
) {
    val pal = LocalPrimeMinutesPalette.current
    // The find bar, over the transcript. Text search only: no search by meaning, no Ask (both need a model).
    if (search.isOpen) TranscriptSearchBar(
        query = search.query,
        onQuery = { q -> search.type(q, lastLineInView(listState, !notice.isNullOrBlank(), utterances.size)) },
        matchCount = found.count,
        matchPos = found.current.coerceAtLeast(0),
        onPrev = search::prev,
        onNext = search::next,
        onClose = onCloseSearch,
    )
    Surface(
        color = pal.PanelSurface,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 12.dp, bottomEnd = 12.dp),
        modifier = Modifier.fillMaxWidth().weight(1f),
    ) {
        if (utterances.isEmpty()) {
            Column(Modifier.fillMaxSize().padding(Spacing.lg), verticalArrangement = Arrangement.Top) {
                if (notice != stringResource(R.string.capture_offline_banner)) Row(verticalAlignment = Alignment.CenterVertically) {
                    if (EinkPolicy.motionAllowed(pal)) {
                        CircularProgressIndicator(Modifier.size(14.dp), color = pal.Slate400, strokeWidth = 2.dp)
                        Spacer(Modifier.width(Spacing.sm))
                    }
                    Text(stringResource(R.string.capture_listening_hint), color = pal.Slate400, style = MaterialTheme.typography.bodyMedium)
                }
                notice?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = pal.Slate400, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
        } else {
            TranscriptList(utterances, stable, notice, listState, follow, search, found)
        }
    }
}

@Composable
private fun TranscriptList(
    utterances: List<TranscriptEvent.Utterance>,
    stable: Int,
    notice: String?,
    listState: androidx.compose.foundation.lazy.LazyListState,
    /** Following the newest words unless the user scrolled away from the end (paused while searching). */
    follow: androidx.compose.runtime.MutableState<Boolean>,
    search: CaptureSearchState,
    found: LiveSearchResult,
) {
    val pal = LocalPrimeMinutesPalette.current
    val searching = search.isOpen
    val searchingNow = androidx.compose.runtime.rememberUpdatedState(searching)
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .collect { (scrolling, more) ->
                // The find bar's own jumps (or the user reading around a match) never resume following.
                if (searchingNow.value) return@collect
                if (scrolling) follow.value = !more else if (!more) follow.value = true
            }
    }
    // Follow the newest words. The last line grows in place, so key on its length too. Instant jump,
    // not animate: e-ink hates animated scrolls. While everything fits, this is a no-op and the list
    // stays top-aligned.
    LaunchedEffect(utterances.size, utterances.lastOrNull()?.text?.length, follow.value, searching) {
        if (follow.value && !searching) listState.scrollToItem(utterances.lastIndex + 1, scrollOffset = Int.MAX_VALUE / 2)
    }
    // The find bar: show the current match on a step or a new query (never on a snapshot, so new
    // matches only change the count). Runs again when the list comes back after a rotation.
    val hasNotice = !notice.isNullOrBlank()
    val currentHit = androidx.compose.runtime.rememberUpdatedState(found.currentHit)
    val noticeNow = androidx.compose.runtime.rememberUpdatedState(hasNotice)
    val margin = with(androidx.compose.ui.platform.LocalDensity.current) { 24.dp.toPx() }
    val animate = EinkPolicy.motionAllowed(pal)
    LaunchedEffect(search.jumps) {
        if (!searchingNow.value) return@LaunchedEffect
        listState.revealHit({ currentHit.value }, { LiveTranscriptSearch.itemOf(it.line, noticeNow.value) }, search.drawn, margin, animate)
    }
    val marks by studio.primeminutes.core.library.LiveBookmarks.marks.collectAsState()
    val marked = remember(marks, utterances) {
        studio.primeminutes.core.library.Bookmarks.markedLines(utterances.map { it.startSec }, marks)
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            verticalArrangement = Arrangement.Top,
            modifier = Modifier.fillMaxSize()
                .then(if (pal.isEink) Modifier else Modifier.fadeTop(14.dp))
                .padding(horizontal = Spacing.md, vertical = Spacing.sm)
                .then(if (searching) Modifier.onPlaced { search.drawn.list = it } else Modifier),
        ) {
            notice?.takeIf { it.isNotBlank() }?.let { n ->
                item {
                    Text(n, color = pal.Slate400, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = Spacing.xs).semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
            items(utterances.size) { i ->
                val hits = if (searching) found.hitsIn(i) else emptyList()
                val current = found.currentHit?.takeIf { it.line == i }
                UtteranceRow(utterances, i, stable, last = i == utterances.lastIndex, hits, current, if (current != null) search.drawn else null,
                    bookmarked = i in marked)
            }
            item { Spacer(Modifier.height(1.dp)) }
        }
        if (!follow.value && !searching) {
            Surface(
                onClick = { follow.value = true },
                shape = CircleShape, color = pal.Sky, contentColor = pal.OnSky,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = Spacing.sm),
            ) {
                Text(stringResource(R.string.capture_jump_latest), style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
            }
        }
        // Name and keyword alerts (#53): their chip over the transcript, and the jumps to a line.
        KeywordAlertOverlay(listState, utterances, notice = !notice.isNullOrBlank()) {
            follow.value = false
            search.keepPaused()
        }
    }
}

@Composable
private fun UtteranceRow(
    utterances: List<TranscriptEvent.Utterance>,
    i: Int,
    stable: Int,
    last: Boolean,
    /** The find bar's matches in this line, and the current one when it is here. */
    hits: List<LiveHit> = emptyList(),
    current: LiveHit? = null,
    /** Set on the line holding the current match: its layout tells the list where the match is. */
    drawn: DrawnHit? = null,
    bookmarked: Boolean = false,
) {
    val pal = LocalPrimeMinutesPalette.current
    val u = utterances[i]
    // Text is live; a speaker tag appears only once the line is settled (i < stable) — never a guess
    // that may still flip. Tag only where the speaker changes.
    val settled = i < stable
    val showTag = settled && u.speaker != null && (i == 0 || utterances[i - 1].speaker != u.speaker)
    Column(Modifier.fillMaxWidth().padding(top = if (showTag && i > 0) 12.dp else 2.dp, bottom = 2.dp)) {
        if (showTag) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 2.dp)) {
                studio.primeminutes.TranscriptSpeakerChip(stringResource(R.string.speaker_n, u.speaker + 1), u.speaker)
                Spacer(Modifier.width(6.dp))
                Text(
                    studio.primeminutes.fmtSec(u.startSec.toInt()),
                    color = pal.Slate400,
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                )
                if (bookmarked) BookmarkPin()
            }
        } else if (bookmarked) BookmarkPin()
        val caret = last && !settled
        val caretOn = if (caret && EinkPolicy.motionAllowed(pal)) {
            val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "caret")
            t.animateFloat(1f, 0f, androidx.compose.animation.core.infiniteRepeatable(
                androidx.compose.animation.core.tween(500, easing = { f -> if (f < 0.5f) 0f else 1f }),
                androidx.compose.animation.core.RepeatMode.Reverse), label = "caret-a").value
        } else 1f
        val continues = i + 1 < stable && studio.primeminutes.core.events.SoftSplit.continues(utterances, i)
        val text = if (!caret && hits.isEmpty() && !continues) androidx.compose.ui.text.AnnotatedString(u.text) else
            androidx.compose.ui.text.buildAnnotatedString {
                append(u.text)
                // Matches: the current one in the accent, the others washed (as the session's find bar).
                if (hits.isNotEmpty()) markHits(
                    this, u.text.length, hits, current,
                    wash = androidx.compose.ui.text.SpanStyle(color = pal.Slate200, background = pal.Sky.copy(alpha = 0.35f)),
                    strong = androidx.compose.ui.text.SpanStyle(color = pal.OnSky, background = pal.Sky),
                )
                if (continues) withStyle(androidx.compose.ui.text.SpanStyle(color = pal.Slate400)) {
                    append(studio.primeminutes.core.events.SoftSplit.MARK)
                }
                if (caret) withStyle(androidx.compose.ui.text.SpanStyle(color = pal.Sky.copy(alpha = caretOn))) { append(" \u258F") }
            }
        Text(
            text, color = if (settled) pal.Slate200 else pal.Slate400, style = MaterialTheme.typography.bodyLarge,
            onTextLayout = { r -> drawn?.onLayout(i, r) },
            modifier = if (drawn != null) Modifier.onPlaced { drawn.onPlaced(i, it) } else Modifier,
        )
    }
}

@Composable
private fun CaptureButtons(
    isRecording: Boolean,
    onNextTalk: () -> Unit,
    onStop: () -> Unit,
    /** Landscape: the buttons stay on one row even with large fonts (no height for two). */
    sideBySide: Boolean = false,
) {
    val pal = LocalPrimeMinutesPalette.current
    // Both buttons end a capture: felt parity with iOS (record switch `toggle`, saved meeting `success`).
    val haptics = LocalHapticFeedback.current
    // The first "Split & next" says what it does before doing it (it ends the current recording).
    val context = androidx.compose.ui.platform.LocalContext.current
    val hints = remember { context.getSharedPreferences("ui_hints", android.content.Context.MODE_PRIVATE) }
    var confirmSplit by remember { mutableStateOf(false) }
    if (confirmSplit) androidx.compose.material3.AlertDialog(
        onDismissRequest = { confirmSplit = false },
        title = { Text(stringResource(R.string.capture_next_talk)) },
        text = { Text(stringResource(R.string.split_next_hint)) },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = {
                confirmSplit = false
                hints.edit().putBoolean("split_next_seen", true).apply()
                haptics.toggleOn(); onNextTalk()
            }, modifier = Modifier.testTag("split-confirm")) { Text(stringResource(R.string.capture_next_talk)) }
        },
        dismissButton = { androidx.compose.material3.TextButton(onClick = { confirmSplit = false }) { Text(stringResource(R.string.cancel)) } },
    )
    // Large fonts: beside their icon the side labels wrap one Han character per line, so the icon goes on
    // top and, in portrait, the two buttons get their own row under Stop.
    val stacked = largeText()
    // ⏭ Next talk — quiet: auto-save this capture, defer its processing, roll into the next one.
    val splitButton: @Composable () -> Unit = {
        OutlinedButton(
            onClick = {
                if (hints.getBoolean("split_next_seen", false)) { haptics.toggleOn(); onNextTalk() } else confirmSplit = true
            },
            enabled = isRecording,
            border = androidx.compose.foundation.BorderStroke(1.dp, pal.Hairline),
            shape = sideButtonShape(stacked),
            contentPadding = PaddingValues(horizontal = if (stacked) Spacing.sm else Spacing.md, vertical = Spacing.sm),
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            SideButtonContent(Icons.Filled.SkipNext, stacked) {
                Text(stringResource(R.string.capture_next_talk), color = pal.Sky, maxLines = 2, textAlign = TextAlign.Center)
            }
        }
    }
    // ⏹ Stop & save — always safe: the capture is in the library before processing starts.
    val stopButton: @Composable () -> Unit = {
        val stopCd = stringResource(R.string.capture_stop)
        Column(
            // Beside the side buttons, a long label must not take their width.
            if (stacked && sideBySide) Modifier.width(96.dp) else Modifier,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                onClick = { haptics.toggleOff(); onStop() },
                enabled = isRecording,
                shape = CircleShape,
                color = PrimeMinutesPalette.Red,
                shadowElevation = 3.dp,
                modifier = Modifier.size(72.dp).semantics { contentDescription = stopCd },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Box(Modifier.size(24.dp).clip(RoundedCornerShape(5.dp)).background(Color.White))
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(stopCd, style = MaterialTheme.typography.labelMedium, color = pal.Slate200, maxLines = 2,
                textAlign = TextAlign.Center, modifier = Modifier.clearAndSetSemantics {})
        }
    }
    val side = Modifier.heightIn(min = 72.dp)
    if (stacked && !sideBySide) {
        Column(
            Modifier.fillMaxWidth().padding(top = Spacing.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            stopButton()
            Row(Modifier.fillMaxWidth().padding(top = Spacing.sm), verticalAlignment = Alignment.Top) {
                Box(side.weight(1f), contentAlignment = Alignment.Center) { BookmarkButton(isRecording, stacked) }
                Box(side.weight(1f), contentAlignment = Alignment.Center) { splitButton() }
            }
        }
    } else Row(
        Modifier.fillMaxWidth().padding(top = Spacing.sm),
        verticalAlignment = Alignment.Top,
    ) {
        Box(side.weight(1f), contentAlignment = Alignment.Center) { BookmarkButton(isRecording, stacked) }
        stopButton()
        Box(side.weight(1f), contentAlignment = Alignment.Center) { splitButton() }
    }
}

/** Whether the text on screen is large ([stackCaptureButtons]): every large-font layout asks this. */
@Composable
internal fun largeText(): Boolean = stackCaptureButtons(
    androidx.compose.ui.platform.LocalDensity.current.fontScale,
    studio.primeminutes.ui.theme.LocalFontScaleController.current.scale,
)

/** The system font scale and the app's own text size multiply; large text stacks the capture buttons. */
internal fun stackCaptureButtons(systemFontScale: Float, appFontScale: Float): Boolean =
    systemFontScale * appFontScale >= 1.25f

/** 標記重點: one tap keeps this moment; the label confirms it for a moment. */
@Composable
private fun BookmarkButton(enabled: Boolean, stacked: Boolean) {
    val pal = LocalPrimeMinutesPalette.current
    val haptics = LocalHapticFeedback.current
    var marked by remember { mutableStateOf<Int?>(null) }
    var taps by remember { mutableStateOf(0) }
    LaunchedEffect(taps) { if (marked != null) { kotlinx.coroutines.delay(1800); marked = null } }
    OutlinedButton(
        onClick = {
            studio.primeminutes.core.library.LiveBookmarks.mark()?.let { haptics.toggleOn(); marked = it.toInt(); taps++ }
        },
        enabled = enabled,
        border = androidx.compose.foundation.BorderStroke(1.dp, pal.Hairline),
        shape = sideButtonShape(stacked),
        contentPadding = PaddingValues(horizontal = if (stacked) Spacing.sm else Spacing.md, vertical = Spacing.sm),
        modifier = Modifier.heightIn(min = 48.dp).testTag("capture-bookmark"),
    ) {
        SideButtonContent(if (marked != null) Icons.Filled.Bookmark else Icons.Filled.BookmarkAdd, stacked) {
            Text(marked?.let { stringResource(R.string.bookmark_done, studio.primeminutes.fmtSec(it)) } ?: stringResource(R.string.bookmark_add),
                color = pal.Sky, maxLines = 2, textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/** A pill cuts into the corners of a tall, stacked button. */
@Composable
private fun sideButtonShape(stacked: Boolean) =
    if (stacked) RoundedCornerShape(16.dp) else androidx.compose.material3.ButtonDefaults.outlinedShape

/** The icon beside its label, or above it ([stacked]). */
@Composable
private fun SideButtonContent(icon: androidx.compose.ui.graphics.vector.ImageVector, stacked: Boolean, label: @Composable () -> Unit) {
    val content: @Composable () -> Unit = {
        Icon(icon, contentDescription = null, tint = LocalPrimeMinutesPalette.current.Sky, modifier = Modifier.size(20.dp))
        Spacer(Modifier.size(4.dp))
        label()
    }
    if (stacked) Column(horizontalAlignment = Alignment.CenterHorizontally) { content() } else content()
}

/** The pin on a transcript turn marked while recording. */
@Composable
internal fun BookmarkPin() {
    Icon(Icons.Filled.Bookmark, contentDescription = stringResource(R.string.bookmark_marked),
        tint = LocalPrimeMinutesPalette.current.Sky, modifier = Modifier.padding(start = 6.dp).size(16.dp).testTag("bookmark-pin"))
}

/** Dissolves the first [height] of a scrolling list into the ground, so a line cut by the panel's
 *  top edge fades instead of being sliced. */
private fun Modifier.fadeTop(height: androidx.compose.ui.unit.Dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        drawRect(
            Brush.verticalGradient(listOf(Color.Transparent, Color.Black), endY = height.toPx()),
            blendMode = BlendMode.DstIn,
        )
    }
