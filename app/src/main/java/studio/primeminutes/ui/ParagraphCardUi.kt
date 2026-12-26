package studio.primeminutes.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import studio.primeminutes.R
import studio.primeminutes.core.share.ParagraphCard
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.Spacing
import java.util.Locale

/** What a long press on a summary paragraph offers; each gets the paragraph as shown. */
class ParagraphActions(
    val onCopy: (String) -> Unit,
    /** Null while the summary cannot be edited. */
    val onEdit: (() -> Unit)?,
    val onShareCard: (String) -> Unit,
)

/** [paragraph]'s own menu, opened under the finger by a long press (TalkBack: its long-press action). */
@Composable
internal fun ParagraphMenuBox(paragraph: String, actions: ParagraphActions?, modifier: Modifier = Modifier, content: @Composable (Modifier) -> Unit) {
    if (actions == null) { Box(modifier) { content(Modifier) }; return }
    var at by remember { mutableStateOf<Offset?>(null) }
    val haptic = LocalHapticFeedback.current
    val label = stringResource(R.string.cd_paragraph_actions)
    Box(modifier.pointerInput(Unit) {
        detectTapGestures(onLongPress = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); at = it })
    }) {
        content(Modifier.semantics { onLongClick(label) { at = Offset.Zero; true } })
        Box(Modifier.offset { at?.let { IntOffset(it.x.toInt(), it.y.toInt()) } ?: IntOffset.Zero }) {
            DropdownMenu(expanded = at != null, onDismissRequest = { at = null }) {
                @Composable fun item(text: Int, icon: ImageVector, tag: String, go: () -> Unit) = DropdownMenuItem(
                    text = { Text(stringResource(text)) },
                    leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    onClick = { at = null; go() }, modifier = Modifier.testTag(tag),
                )
                item(R.string.paragraph_copy, Icons.Filled.ContentCopy, "paragraph-copy") { actions.onCopy(paragraph) }
                actions.onEdit?.let { edit -> item(R.string.cd_edit_summary, Icons.Filled.Edit, "paragraph-edit", edit) }
                item(R.string.paragraph_share_card, Icons.Filled.Image, "paragraph-share-card") { actions.onShareCard(paragraph) }
            }
        }
    }
}

/** The very pictures that will be sent, seen before any other app is. */
@Composable
internal fun ParagraphCardPreview(card: ParagraphCard.Content, locale: Locale, onShare: (List<Bitmap>) -> Unit, onDismiss: () -> Unit) {
    val appName = stringResource(R.string.app_name)
    val pal = LocalPrimeMinutesPalette.current
    val drawn by produceState<Result<List<Bitmap>>?>(null, card, locale) {
        value = withContext(Dispatchers.Default) { runCatching { ParagraphCard.render(card, appName, locale) } }
    }
    val pictures = drawn?.getOrNull()
    val spoken = stringResource(R.string.card_preview_desc,
        (listOf(card.title, card.text) + card.times + appName).filter { it.isNotBlank() }.joinToString("\n"))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.card_preview_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                if (drawn == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (drawn?.isFailure == true) Text(stringResource(R.string.card_failed))
                if (pictures != null) {
                    if (pictures.size > 1) Text(stringResource(R.string.card_pages, pictures.size), style = MaterialTheme.typography.bodyMedium)
                    Column(
                        Modifier.testTag("card-preview").clearAndSetSemantics { contentDescription = spoken },
                        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
                    ) {
                        pictures.forEach {
                            Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.FillWidth,
                                modifier = Modifier.fillMaxWidth().border(1.dp, pal.Hairline))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { pictures?.let(onShare) }, enabled = pictures != null, modifier = Modifier.testTag("card-share")) {
                Text(stringResource(R.string.share_go))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
