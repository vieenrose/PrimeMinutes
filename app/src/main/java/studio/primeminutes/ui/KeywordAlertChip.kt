package studio.primeminutes.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import studio.primeminutes.R
import studio.primeminutes.core.alerts.KeywordAlertMatcher
import studio.primeminutes.core.alerts.KeywordAlerts
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.reader.ReaderProtocol
import studio.primeminutes.ui.theme.EinkPolicy
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.Spacing

/**
 * Name and keyword alerts (#53) on the capture screen, over its live transcript:
 * - while the transcript is on screen (activity started) the capture screen counts as visible, so an
 *   alert vibrates and shows here instead of posting a notification;
 * - the latest alert's chip (word · m:ss): tap it to scroll to that line, ✕ to dismiss it;
 * - the jumps to a line that a chip or a notification asks for ([KeywordAlerts.jump]).
 * [notice]: whether a notice item sits above the first line; [onJump]: stop following the newest
 * words, which would scroll the list straight back down.
 */
@Composable
internal fun BoxScope.KeywordAlertOverlay(
    listState: LazyListState,
    utterances: List<TranscriptEvent.Utterance>,
    notice: Boolean,
    onJump: () -> Unit,
) {
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        var visible = false
        fun set(v: Boolean) { if (v != visible) { visible = v; KeywordAlerts.captureShown(ctx, v) } }
        // Screen off or another app in front stops the activity: alerts go to the notification then.
        val obs = LifecycleEventObserver { _, _ -> set(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs); set(false) }
    }
    val jump by KeywordAlerts.jump.collectAsState()
    // Keyed on the line count too: after a notification reopened the app, the line may arrive later.
    LaunchedEffect(jump, utterances.size) {
        val j = jump ?: return@LaunchedEffect
        val i = KeywordAlertMatcher.lineAt(utterances, j.sec)
        if (i < 0) return@LaunchedEffect
        onJump()
        listState.scrollToItem(LiveTranscriptSearch.itemOf(i, notice))   // instant, not animated: e-ink
        KeywordAlerts.consumeJump(j)
    }
    val alert by KeywordAlerts.latest.collectAsState()
    alert?.let { a ->
        KeywordAlertChip(
            a,
            onOpen = { KeywordAlerts.dismiss(a); KeywordAlerts.requestJump(a.run, a.startSec) },
            onDismiss = { KeywordAlerts.dismiss(a) },
            modifier = Modifier.align(Alignment.TopCenter).padding(top = Spacing.sm, start = Spacing.sm, end = Spacing.sm),
        )
    }
}

/** The alert's chip: what was said and when; announced politely by TalkBack. */
@Composable
private fun KeywordAlertChip(a: KeywordAlerts.Alert, onOpen: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val pal = LocalPrimeMinutesPalette.current
    val words = a.keywords.joinToString(", ")
    val time = ReaderProtocol.formatTs(a.startSec.toInt())
    val heard = stringResource(R.string.alerts_heard, words, time)
    Surface(
        shape = CircleShape,
        color = pal.Sky,
        contentColor = Color.White,
        shadowElevation = if (EinkPolicy.motionAllowed(pal)) 3.dp else 0.dp,
        modifier = modifier,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clickable(onClickLabel = stringResource(R.string.alerts_show_line), role = Role.Button, onClick = onOpen)
                    .heightIn(min = 48.dp)
                    .padding(start = 14.dp, end = 4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clearAndSetSemantics { contentDescription = heard; liveRegion = LiveRegionMode.Polite },
                ) {
                    Icon(Icons.Filled.NotificationsActive, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(words, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 200.dp))
                    Text(" · $time", style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"), maxLines = 1)
                }
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.alerts_dismiss), modifier = Modifier.size(18.dp))
            }
        }
    }
}
