package studio.primeminutes.ui

import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import studio.primeminutes.R
import studio.primeminutes.core.share.ParagraphCard
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.Spacing
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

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

/** What one drawing of [card] gave; its files go when the preview is done with them, unless handed over. */
internal class StagedCard(private val card: ParagraphCard.Content, private val locale: Locale, val result: Result<List<ParagraphCard.Picture>>, private val handedOver: AtomicBoolean) {
    fun shows(card: ParagraphCard.Content, locale: Locale) = this.card == card && this.locale == locale

    /** The pictures, to the first who asks: a second tap would empty what the first one is sending. */
    fun handOver(): List<ParagraphCard.Picture>? = result.getOrNull()?.takeIf { handedOver.compareAndSet(false, true) }
}

/**
 * The very pictures that will be sent, seen before any other app is: written to files under [root], shown from
 * them, and those files are handed to [onShare]. Closed otherwise, they go.
 */
@Composable
internal fun ParagraphCardPreview(card: ParagraphCard.Content, locale: Locale, root: File, onShare: (List<ParagraphCard.Picture>) -> Unit, onDismiss: () -> Unit) {
    val appName = stringResource(R.string.app_name)
    val notice = stringResource(R.string.card_ai_notice)
    val pal = LocalPrimeMinutesPalette.current
    val staged by produceState<StagedCard?>(null, card, locale) {
        value = null
        val handedOver = AtomicBoolean()
        val dir = ParagraphCard.stage(root)
        try {
            val result = try {
                Result.success(withContext(Dispatchers.IO) { ParagraphCard.write(dir, card, appName, locale, notice) { ensureActive() } })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w("ParagraphCard", "no picture", e); Result.failure(e) }   // an Error is not one of ours to hide
            value = StagedCard(card, locale, result, handedOver)
            awaitCancellation()
        } finally {
            if (!handedOver.get()) withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
        }
    }
    // Until the state above starts over, it still holds the pictures of the card before.
    val current = staged?.takeIf { it.shows(card, locale) }
    val pictures = current?.result?.getOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.card_preview_title)) },
        text = {
            LazyColumn(Modifier.testTag("card-preview"), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                if (current == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (current?.result?.isFailure == true) item { Text(stringResource(R.string.card_failed)) }
                if (pictures != null) {
                    if (pictures.size > 1) item { Text(stringResource(R.string.card_pages, pictures.size), style = MaterialTheme.typography.bodyMedium) }
                    items(pictures, key = { it.file.name }) { CardPicture(it, Modifier.border(1.dp, pal.Hairline)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { current?.handOver()?.let(onShare) }, enabled = pictures != null, modifier = Modifier.testTag("card-share")) {
                Text(stringResource(R.string.share_go))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** One picture at half size, read only while it is on screen; TalkBack reads the words on it. */
@Composable
private fun CardPicture(p: ParagraphCard.Picture, modifier: Modifier) {
    val spoken = stringResource(R.string.card_preview_desc, p.text)
    val shown by produceState<ImageBitmap?>(null, p) {
        value = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(p.file.path, BitmapFactory.Options().apply { inSampleSize = 2 }) }?.asImageBitmap()
    }
    Box(modifier.fillMaxWidth().aspectRatio(p.width.toFloat() / p.height).semantics { contentDescription = spoken }) {
        shown?.let { Image(it, contentDescription = null, contentScale = ContentScale.FillWidth, modifier = Modifier.fillMaxSize()) }
    }
}
