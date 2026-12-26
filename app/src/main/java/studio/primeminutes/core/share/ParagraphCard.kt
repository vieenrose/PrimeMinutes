package studio.primeminutes.core.share

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import studio.primeminutes.ui.joinHan
import studio.primeminutes.ui.renderMarkdown
import studio.primeminutes.ui.splitAnchors
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * One summary paragraph as a picture to send (issue #102): the meeting title, the paragraph, its times,
 * the app's name, on a light background whatever the app's theme. Drawn on the phone, nothing else is on it.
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
    private const val MARGIN = 72
    private const val GAP = 36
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

    /** The card's pictures, most often one. Too long for one: the paragraph goes on, nothing is dropped. */
    fun render(card: Content, appName: String, locale: Locale): List<Bitmap> {
        val inner = WIDTH - 2 * MARGIN
        val title = layout(card.title, paint(46f, 0xFF0F172A.toInt(), locale, bold = true), inner, 1.2f)
        val body = layout(card.text, paint(44f, 0xFF1E293B.toInt(), locale), inner, 1.45f)
        val times = layout(card.times.joinToString("  ·  "), paint(34f, 0xFF0369A1.toInt(), locale), inner, 1.3f)
        val foot = paint(30f, 0xFF64748B.toInt(), locale)
        val titleH = if (card.title.isEmpty()) 0 else title.height + GAP
        val timesH = if (card.times.isEmpty()) 0 else GAP + times.height
        val footH = GAP + 2 + GAP + layout(appName, foot, inner, 1f).height
        // A title edited to fill a whole picture must still leave the paragraph room to advance.
        val room = maxOf(MAX_HEIGHT - 2 * MARGIN - titleH - timesH - footH, MAX_HEIGHT / 3)
        val pages = pages(body.lineCount, room) { a, b -> body.getLineBottom(b) - body.getLineTop(a) }
        return pages.mapIndexed { i, lines ->
            val top = body.getLineTop(lines.first)
            val h = body.getLineBottom(lines.last) - top
            val last = i == pages.lastIndex
            val bmp = Bitmap.createBitmap(WIDTH, 2 * MARGIN + titleH + h + (if (last) timesH else 0) + footH, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.drawColor(Color.WHITE)
            c.translate(MARGIN.toFloat(), MARGIN.toFloat())
            if (titleH > 0) { title.draw(c); c.translate(0f, titleH.toFloat()) }
            c.save()
            c.clipRect(0, 0, inner, h)
            c.translate(0f, -top.toFloat())
            body.draw(c)
            c.restore()
            c.translate(0f, h.toFloat())
            if (last && timesH > 0) { c.translate(0f, GAP.toFloat()); times.draw(c); c.translate(0f, times.height.toFloat()) }
            c.drawRect(0f, GAP.toFloat(), inner.toFloat(), GAP + 2f, paint(1f, 0xFFE2E8F0.toInt(), locale))
            c.translate(0f, 2f * GAP + 2)
            layout(if (pages.size > 1) "$appName  ·  ${i + 1}/${pages.size}" else appName, foot, inner, 1f).draw(c)
            bmp
        }
    }

    /** Lines 0 until [count] in runs no taller than [room]; every line is in exactly one run. */
    internal fun pages(count: Int, room: Int, height: (Int, Int) -> Int): List<IntRange> {
        val out = ArrayList<IntRange>()
        var from = 0
        for (i in 0 until count) if (i > from && height(from, i) > room) { out += from until i; from = i }
        return out + listOf(from..maxOf(from, count - 1))
    }

    /** Writes [pictures] into [dir], emptied first. The names say nothing of the meeting, nor when it was sent. */
    fun write(dir: File, pictures: List<Bitmap>): List<File> {
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }
        val id = UUID.randomUUID().toString().take(8)
        return pictures.mapIndexed { i, b ->
            File(dir, "$PREFIX$id-${i + 1}.png").also { f ->
                f.outputStream().use { check(b.compress(Bitmap.CompressFormat.PNG, 100, it)) { "PNG" } }
            }
        }
    }

    /** Removes the cards sent more than [age] ago: the app that received one has long read it. */
    fun deleteOld(dir: File, now: Long = System.currentTimeMillis(), age: Long = 60 * 60_000L) {
        dir.listFiles()?.filter { it.name.startsWith(PREFIX) && now - it.lastModified() > age }?.forEach { it.delete() }
    }

    private fun paint(size: Float, ink: Int, locale: Locale, bold: Boolean = false) = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        textLocale = locale
        color = ink
        textSize = size
        typeface = if (bold) Typeface.create(Typeface.DEFAULT, Typeface.BOLD) else Typeface.DEFAULT
    }

    private fun layout(text: String, paint: TextPaint, width: Int, spacing: Float): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, spacing).setIncludePad(true).build()
}
