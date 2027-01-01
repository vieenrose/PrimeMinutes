package studio.primeminutes.ui

import studio.primeminutes.R
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import studio.primeminutes.ui.theme.Radius

/**
 * Minimal Markdown to [AnnotatedString] renderer for LLM summaries: bold, italic, inline
 * code, hash headings, and dash/star/plus list bullets. Compose's Text shows raw text, so
 * without this the model's markdown would appear as literal asterisks; this renders it.
 */
fun renderMarkdown(
    md: String,
    /** Accent for a tappable `[m:ss]` anchor. Null anchorColor/onSeek leaves anchors as plain text. */
    anchorColor: Color? = null,
    /** Seek the player to this many MILLISECONDS. Supplied only where a player exists. */
    onSeek: ((Int) -> Unit)? = null,
): AnnotatedString = buildAnnotatedString {
    val lines = joinHan(md.trim()).lines()
    lines.forEachIndexed { idx, raw ->
        val heading = Regex("^\\s{0,3}#{1,6}\\s+(.*)$").find(raw)
        val bullet = Regex("^(\\s*)[-*+]\\s+(.*)$").find(raw)
        when {
            heading != null ->
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    appendWithAnchors(heading.groupValues[1], anchorColor, onSeek)
                }
            bullet != null -> {
                append("•  ")
                appendWithAnchors(bullet.groupValues[2], anchorColor, onSeek)
            }
            else -> appendWithAnchors(raw, anchorColor, onSeek)
        }
        if (idx < lines.lastIndex) append("\n")
    }
}

/**
 * `[m:ss]` timestamps the summarizer puts on every bullet — the reader's way to CHECK a claim
 * against the recording.
 *
 * They used to render as inert text, which made the anchor a decoration: you read "[12:07]", then
 * dragged the scrubber there yourself. Now each one is a tap target that seeks the player, and it is
 * drawn as a control (accent colour, no brackets) rather than as machine output. The bracket syntax
 * belongs to the model's wire format, not to the reader.
 *
 * Falls back to plain text when no player is available (exports, previews), so the timestamp is
 * never lost — only its interactivity.
 */
private val ANCHOR_RE = Regex("""\[(\d+):(\d{2})(?::(\d{2}))?]""")

/** "[1:48, 12:00]": several times in one bracket, which the model sometimes writes; split into one anchor each. */
private val MULTI_RE = Regex("""\[(\d+:\d{2}(?::\d{2})?(?:\s*[,，、;；]\s*\d+:\d{2}(?::\d{2})?)+)]""")
private val SEP_RE = Regex("""\s*[,，、;；]\s*""")

internal fun splitAnchors(text: String): String =
    MULTI_RE.replace(text) { m -> m.groupValues[1].split(SEP_RE).joinToString(" ") { "[$it]" } }

private val SPACE_BEFORE_PUNCT = Regex("""^ +(?=[。，；、！？])""")

private const val HAN = "[\\u3400-\\u4DBF\\u4E00-\\u9FFF\\uF900-\\uFAFF]"
private val HAN_GAP = Regex("(?<=$HAN) +(?=$HAN)")

/** Drop the stray ASCII spaces a model leaves inside a Chinese run ("會 議" reads as two words). */
internal fun joinHan(text: String): String = HAN_GAP.replace(text, "")

private fun anchorSecs(g: List<String>): Int =
    if (g[3].isNotEmpty()) g[1].toInt() * 3600 + g[2].toInt() * 60 + g[3].toInt() else g[1].toInt() * 60 + g[2].toInt()

private fun AnnotatedString.Builder.appendWithAnchors(
    raw: String,
    anchorColor: Color?,
    onSeek: ((Int) -> Unit)?,
) {
    if (anchorColor == null || onSeek == null) { appendInline(raw); return }
    val text = splitAnchors(raw)
    var last = 0
    var prevAnchor = -1
    val matches = ANCHOR_RE.findAll(text).toList()
    for ((n, m) in matches.withIndex()) {
        val g = m.groupValues
        // Two groups is m:ss; three is h:mm:ss — the format the transcript switches to past an hour.
        val secs = anchorSecs(g)
        var gap = text.substring(last, m.range.first)
        // "[4:29] 。": the punctuation stays on the sentence, not after a space behind the mark.
        if (prevAnchor >= 0) gap = gap.replace(SPACE_BEFORE_PUNCT, "")
        last = m.range.last + 1
        // The next mark cites the same moment: keep only that later one.
        if (matches.getOrNull(n + 1)?.let { anchorSecs(it.groupValues) } == secs) {
            appendInline(gap.trimEnd(' '))
            continue
        }
        // Raised like a footnote mark, so the space the model puts before it would only open a gap.
        if (prevAnchor >= 0 && gap.isBlank()) {
            // "[0:44] [4:09]": with the space trimmed the two labels read as one ("0:444:09").
            append('\u202F')
        } else { appendInline(gap.trimEnd(' ')); append('\u202F') }
        prevAnchor = m.range.first
        append('\u2060') // word joiner: the mark never wraps to the next line alone
        val label = if (g[3].isNotEmpty()) "${g[1]}:${g[2]}:${g[3]}" else "${g[1]}:${g[2]}"
        withLink(
            LinkAnnotation.Clickable(
                tag = "anchor-$secs",
                styles = TextLinkStyles(
                    // [CiteText] swaps the range for a rounded capsule; this is the plain-Text look.
                    style = SpanStyle(color = anchorColor, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                ),
            ) { onSeek(secs * 1000) },
        ) { append('\u2009'); append(label); append('\u2009') }
        // Word joiner: the punctuation after a mark never starts the next line.
        if (text.substring(last).trimStart(' ').firstOrNull()?.let { it in "。，；、！？" } == true) append('\u2060')
    }
    var tail = text.substring(last)
    if (prevAnchor >= 0) tail = tail.replace(SPACE_BEFORE_PUNCT, "")
    appendInline(tail)
}

/** Append text, turning inline **bold** / __bold__ / *italic* / `code` into styled spans. */
private fun AnnotatedString.Builder.appendInline(text: String) {
    var i = 0
    while (i < text.length) {
        when {
            // Triple marker first: `***x***` / `___x___` is bold+italic. Must precede the `**` case,
            // which would otherwise consume `**` and leave stray literal asterisks around the run.
            text.startsWith("***", i) || text.startsWith("___", i) -> {
                val mark = text.substring(i, i + 3)
                val end = text.indexOf(mark, i + 3)
                if (end >= 0) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)) {
                        append(text.substring(i + 3, end))
                    }
                    i = end + 3
                } else { append(mark); i += 3 }
            }
            text.startsWith("**", i) || text.startsWith("__", i) -> {
                val mark = text.substring(i, i + 2)
                val end = text.indexOf(mark, i + 2)
                if (end >= 0) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(text.substring(i + 2, end)) }
                    i = end + 2
                } else { append(mark); i += 2 }
            }
            text[i] == '*' || text[i] == '_' -> {
                val end = text.indexOf(text[i], i + 1)
                if (end >= 0) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(text.substring(i + 1, end)) }
                    i = end + 1
                } else { append(text[i]); i++ }
            }
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end >= 0) {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(text.substring(i + 1, end)) }
                    i = end + 1
                } else { append('`'); i++ }
            }
            else -> { append(text[i]); i++ }
        }
    }
}

/**
 * A GitHub release body turned into what [renderMarkdown] can show: images and HTML tags dropped,
 * `[text](url)` reduced to its text, `---` rules removed, runs of blank lines folded into one.
 */
fun cleanReleaseNotes(md: String): String = md
    .replace("\r", "")
    .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
    .replace(Regex("!\\[[^\\]]*]\\([^)]*\\)"), "")
    .replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
    .replace(Regex("</?[a-zA-Z][^>]*>"), "")
    .lines().filter { !Regex("^\\s*([-*_])\\s*\\1\\s*\\1[\\s\\-*_]*$").matches(it) }
    .joinToString("\n")
    .replace(Regex("\n{3,}"), "\n\n")
    .trim()

/**
 * A [Text] of [renderMarkdown] output whose [m:ss] links are rounded capsules (6 dp corners, 20 dp
 * high) that seek on tap. [anchorColor] is the colour given to [renderMarkdown].
 */
@Composable
fun CiteText(
    text: AnnotatedString,
    anchorColor: Color?,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    onTextLayout: (TextLayoutResult) -> Unit = {},
) {
    val links = text.getLinkAnnotations(0, text.length).filter { (it.item as? LinkAnnotation.Clickable)?.tag?.let { t -> t.startsWith("anchor-") || t.startsWith("cite-") } == true }
    if (anchorColor == null || links.isEmpty()) {
        Text(text, style = style, color = color, modifier = modifier, maxLines = maxLines, overflow = overflow, onTextLayout = onTextLayout)
        return
    }
    val resources = androidx.compose.ui.platform.LocalResources.current
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val scale = MaterialTheme.typography.bodyLarge.fontSize.value / 16f
    val chip = style.copy(fontSize = (12f * scale).sp, lineHeight = (16f * scale).sp, fontWeight = FontWeight.SemiBold,
        fontFeatureSettings = "tnum", color = anchorColor)
    val inline = mutableMapOf<String, InlineTextContent>()
    val shown = buildAnnotatedString {
        var last = 0
        links.sortedBy { it.start }.forEachIndexed { i, range ->
            val link = range.item as LinkAnnotation.Clickable
            val label = text.text.substring(range.start, range.end).trim().removeSurrounding("[", "]")
            append(text.subSequence(last, range.start))
            val id = "cite-$i"
            val secs = link.tag.removePrefix("anchor-").substringAfterLast('@').toIntOrNull() ?: 0
            val spoken = resources.getString(R.string.cd_cite_seek, secs / 60, secs % 60)
            appendInlineContent(id, label)
            val size = measurer.measure(label, chip).size
            val height = with(density) { maxOf(20.dp.toPx(), size.height.toFloat()).toSp() }
            val width = with(density) { (size.width + 12.dp.toPx()).toSp() }
            inline[id] = InlineTextContent(Placeholder(width, height, PlaceholderVerticalAlign.TextCenter)) {
                Box(
                    Modifier.fillMaxSize().clip(RoundedCornerShape(Radius.Chip)).background(anchorColor.copy(alpha = 0.12f))
                        .clickable(role = Role.Button) { link.linkInteractionListener?.onClick(link) }
                        .semantics { contentDescription = spoken },
                    contentAlignment = Alignment.Center,
                ) { Text(label, style = chip, maxLines = 1) }
            }
            last = range.end
        }
        append(text.subSequence(last, text.length))
    }
    Text(shown, inlineContent = inline, style = style, color = color, modifier = modifier, maxLines = maxLines, overflow = overflow,
        onTextLayout = onTextLayout)
}
