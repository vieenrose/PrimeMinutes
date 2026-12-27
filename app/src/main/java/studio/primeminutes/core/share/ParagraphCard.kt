package studio.primeminutes.core.share

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import studio.primeminutes.ui.joinHan
import studio.primeminutes.ui.renderMarkdown
import studio.primeminutes.ui.splitAnchors
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * One summary paragraph as a picture to send (issue #102): the meeting title, the paragraph, its times,
 * the app's name and that AI wrote it, on a light background whatever the app's theme. Drawn on the phone, nothing else is on it.
 *
 * A paragraph too long for one readable picture continues on the next one: messaging apps scale a very
 * tall picture down until its text cannot be read, and text must never be cut without a word.
 */
object ParagraphCard {
    /** What a card says. [times] are the paragraph's `[m:ss]` marks, in order, each once. */
    data class Content(val title: String, val text: String, val times: List<String>)

    const val WIDTH = 1080
    /** Tallest picture (2.2 times as tall as wide): about 750 Han characters. */
    const val MAX_HEIGHT = 2400
    /** A longer title ends with an ellipsis: it is on every picture. */
    private const val TITLE_LINES = 3
    private const val MARGIN = 72
    private const val GAP = 36
    private const val NOTICE_GAP = 6
    private const val PREFIX = "card-"
    /** A time mark, with the space before it and the one it leaves before a punctuation mark. */
    private val ANCHOR = Regex("""[ \u00A0]*\[(\d+:\d{2}(?::\d{2})?)](?: +(?=[.,;:!?。，；：、！？]))?""")

    /** [paragraph] is the summary's Markdown as shown, speaker names already in place of S1, S2. */
    fun content(title: String, paragraph: String): Content {
        val md = splitAnchors(paragraph.trim())
        val times = ANCHOR.findAll(md).map { it.groupValues[1] }.distinct().toList()
        return Content(clean(title), clean(renderMarkdown(ANCHOR.replace(md, "")).text), times)
    }

    /** The characters the screen adds to hold a name on one line are of no use outside it. */
    fun clean(text: String): String = joinHan(text.replace("\u2060", "").replace('\u00A0', ' ').trim())

    /** One picture of a card, written to [file], and the words drawn on it. */
    data class Picture(val file: File, val width: Int, val height: Int, val text: String)

    /** The lines of the paragraph and of the times one picture shows. */
    private class Page(val body: IntRange?, val times: IntRange?)

    /**
     * Draws the card's pictures, most often one, and gives each to [each]. A picture is let go before the next is
     * drawn: however long the paragraph, one is in memory. Too long for one, the paragraph goes on in the next,
     * then its times; nothing of them is dropped and none is taller than [MAX_HEIGHT]. Only a title of more than
     * [TITLE_LINES] lines is shortened.
     */
    fun draw(card: Content, appName: String, locale: Locale, notice: String, each: (Bitmap, String) -> Unit) {
        val inner = WIDTH - 2 * MARGIN
        val title = layout(card.title.replace(Regex("\\s+"), " "), paint(46f, 0xFF0F172A.toInt(), locale, bold = true), inner, 1.2f, TITLE_LINES)
        val body = layout(card.text, paint(44f, 0xFF1E293B.toInt(), locale), inner, 1.45f)
        val times = layout(card.times.joinToString("  ·  "), paint(34f, 0xFF0369A1.toInt(), locale), inner, 1.3f)
        val foot = paint(30f, 0xFF64748B.toInt(), locale)
        val caution = layout(notice, paint(28f, 0xFF64748B.toInt(), locale), inner, 1f)
        val titleH = if (card.title.isEmpty()) 0 else title.height + GAP
        val footH = GAP + 2 + GAP + layout(appName, foot, inner, 1f).height + NOTICE_GAP + caution.height
        val room = MAX_HEIGHT - 2 * MARGIN - titleH - footH
        val pages = pages(body.lineCount, room) { a, b -> span(body, a..b) }.mapTo(ArrayList()) { Page(it, null) }
        if (card.times.isNotEmpty()) {
            val all = 0 until times.lineCount
            val last = pages.last().body!!
            if (span(body, last) + GAP + span(times, all) <= room) pages[pages.lastIndex] = Page(last, all)
            else pages(times.lineCount, room) { a, b -> span(times, a..b) }.mapTo(pages) { Page(null, it) }
        }
        pages.forEachIndexed { i, page ->
            val gap = if (page.body != null && page.times != null) GAP else 0
            val h = (page.body?.let { span(body, it) } ?: 0) + gap + (page.times?.let { span(times, it) } ?: 0)
            val name = if (pages.size > 1) "$appName  ·  ${i + 1}/${pages.size}" else appName
            val bmp = Bitmap.createBitmap(WIDTH, 2 * MARGIN + titleH + h + footH, Bitmap.Config.ARGB_8888)
            try {
                val c = Canvas(bmp)
                c.drawColor(Color.WHITE)
                c.translate(MARGIN.toFloat(), MARGIN.toFloat())
                if (titleH > 0) { title.draw(c); c.translate(0f, titleH.toFloat()) }
                page.body?.let { c.lines(body, it) }
                c.translate(0f, gap.toFloat())
                page.times?.let { c.lines(times, it) }
                c.drawRect(0f, GAP.toFloat(), inner.toFloat(), GAP + 2f, paint(1f, 0xFFE2E8F0.toInt(), locale))
                c.translate(0f, 2f * GAP + 2)
                layout(name, foot, inner, 1f).let { it.draw(c); c.translate(0f, (it.height + NOTICE_GAP).toFloat()) }
                caution.draw(c)
                each(bmp, listOf(title.shown(), page.body?.let { words(body, it) }, page.times?.let { words(times, it) }, name, notice)
                    .filterNot { it.isNullOrBlank() }.joinToString("\n"))
            } finally { bmp.recycle() }
        }
    }

    private fun span(of: Layout, lines: IntRange) = of.getLineBottom(lines.last) - of.getLineTop(lines.first)
    private fun words(of: Layout, lines: IntRange) = of.text.substring(of.getLineStart(lines.first), of.getLineEnd(lines.last))

    /** The text as drawn, an ellipsis in place of what did not fit. */
    private fun Layout.shown(): String {
        val last = lineCount - 1
        return if (getEllipsisCount(last) == 0) text.toString() else text.substring(0, getLineStart(last) + getEllipsisStart(last)) + "…"
    }

    /** Draws only [lines] of [of], and moves below them. */
    private fun Canvas.lines(of: StaticLayout, lines: IntRange) {
        save()
        clipRect(0, 0, of.width, span(of, lines))
        translate(0f, -of.getLineTop(lines.first).toFloat())
        of.draw(this)
        restore()
        translate(0f, span(of, lines).toFloat())
    }

    /** Lines 0 until [count] in runs no taller than [room]; every line is in exactly one run. */
    internal fun pages(count: Int, room: Int, height: (Int, Int) -> Int): List<IntRange> {
        val out = ArrayList<IntRange>()
        var from = 0
        for (i in 0 until count) if (i > from && height(from, i) > room) { out += from until i; from = i }
        return out + listOf(from..maxOf(from, count - 1))
    }

    /**
     * Writes the card's pictures into [dir], a new directory for this card alone, removed if one fails or
     * [before] a picture throws. The names say nothing of the meeting, nor when it was sent.
     */
    fun write(dir: File, card: Content, appName: String, locale: Locale, notice: String, before: () -> Unit = {}): List<Picture> {
        val id = UUID.randomUUID().toString().take(8)
        val out = ArrayList<Picture>()
        var done = false
        try {
            check(dir.mkdirs() || dir.isDirectory) { "directory" }
            draw(card, appName, locale, notice) { b, text ->
                before()
                val f = File(dir, "$PREFIX$id-${out.size + 1}.png")
                f.outputStream().use { check(b.compress(Bitmap.CompressFormat.PNG, 100, it)) { "PNG" } }
                out += Picture(f, b.width, b.height, text)
            }
            done = true
        } finally { if (!done) dir.deleteRecursively() }
        return out
    }

    /** A directory of its own under [root] for one card's [write]. */
    fun stage(root: File) = File(root, "$run-${UUID.randomUUID()}")

    /** Names this process's stages. */
    private val run = PREFIX + UUID.randomUUID().toString().take(8)

    /** Removes the stages a killed process left under [root]: a preview of this one may be on screen. */
    fun deleteStages(root: File) {
        root.listFiles()?.filterNot { it.name.startsWith("$run-") }?.forEach { it.deleteRecursively() }
    }

    /** The previewed [pictures] themselves become what is sent: moved into [dir], emptied first. */
    fun publish(dir: File, pictures: List<Picture>): List<File> {
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
        val now = System.currentTimeMillis()
        return pictures.map { p ->
            File(dir, p.file.name).also { check(p.file.renameTo(it)) { "move" }; it.setLastModified(now) }   // sent now, for [deleteOld]
        }.also { pictures.firstOrNull()?.file?.parentFile?.delete() }
    }

    /** Removes the cards sent more than [age] ago: the app that received one has long read it. */
    fun deleteOld(dir: File, now: Long = System.currentTimeMillis(), age: Long = 60 * 60_000L) {
        dir.listFiles()?.filter { it.name.startsWith(PREFIX) && now - it.lastModified() > age }?.forEach { it.deleteRecursively() }
    }

    /** The locale that picks the Han glyphs: the one the screen draws the summary with ([onScreen], the script of
     *  generated text), whatever the interface language [ui]. */
    fun locale(onScreen: String?, ui: Locale): Locale = onScreen?.let(Locale::forLanguageTag) ?: ui

    private fun paint(size: Float, ink: Int, locale: Locale, bold: Boolean = false) = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        textLocale = locale
        color = ink
        textSize = size
        typeface = if (bold) Typeface.create(Typeface.DEFAULT, Typeface.BOLD) else Typeface.DEFAULT
    }

    private fun layout(text: String, paint: TextPaint, width: Int, spacing: Float, maxLines: Int = Int.MAX_VALUE): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, spacing).setIncludePad(true)
            .setMaxLines(maxLines).setEllipsize(if (maxLines == Int.MAX_VALUE) null else TextUtils.TruncateAt.END).build()
}
