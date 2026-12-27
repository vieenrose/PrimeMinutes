package studio.primeminutes.core.share

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import studio.primeminutes.ui.StagedCard
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Issue #102: what a paragraph's card says, that nothing of a long one is lost, and that old files go. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ParagraphCardTest {
    private companion object { const val NOTICE = "AI 摘要，可能有誤" }
    @get:Rule val tmp = TemporaryFolder()

    @Test fun theTimesLeaveTheTextAndAreListedOnce() {
        val c = ParagraphCard.content("Weekly", "**Budget** is approved [1:48, 12:00]. Launch moves to May [1:48] .\n- *Tests* first [1:02:03]")
        assertEquals("Budget is approved. Launch moves to May.\n•  Tests first", c.text)
        assertEquals(listOf("1:48", "12:00", "1:02:03"), c.times)
    }

    @Test fun theCharactersThatHoldANameTogetherAreNotExported() {
        val c = ParagraphCard.content("語\u2060者\u00A0\u20601", "語\u2060者\u00A0\u20601 同意預算 [0:05]。")
        assertEquals("語者 1", c.title)
        assertEquals("語者 1 同意預算。", c.text)
    }

    private class Drawn(val width: Int, val height: Int, val corner: Int, val text: String)

    /** Every picture of a card. Each must be let go before the next: one in memory, however many there are. */
    private fun drawn(card: ParagraphCard.Content): List<Drawn> {
        val out = ArrayList<Drawn>(); var before: Bitmap? = null
        ParagraphCard.draw(card, "Prime Minutes", Locale.TAIWAN, NOTICE) { b, text ->
            assertTrue("the picture before is still in memory", before?.isRecycled != false)
            before = b
            out += Drawn(b.width, b.height, b.getPixel(0, 0), text)
        }
        assertTrue(before!!.isRecycled)
        out.forEach { assertTrue("height ${it.height}", it.height <= ParagraphCard.MAX_HEIGHT) }
        return out
    }

    @Test fun aNormalParagraphIsOnePicture() {
        val b = drawn(ParagraphCard.content("週會", "預算通過，五月上線。".repeat(20) + "[1:48]")).single()
        assertEquals(ParagraphCard.WIDTH, b.width)
        assertEquals("a light background in any theme", android.graphics.Color.WHITE, b.corner)
        assertTrue(b.text, b.text.startsWith("週會\n預算通過") && b.text.endsWith("\n1:48\nPrime Minutes\n$NOTICE"))
    }

    @Test fun aVeryLongParagraphIsDrawnOnePictureAtATimeAndLosesNothing() {
        val lines = (1..600).map { "• 第 $it 項：預算通過，五月上線。" }
        val b = drawn(ParagraphCard.Content("週會", lines.joinToString("\n"), emptyList()))
        assertTrue("${b.size} pictures", b.size > 10)
        assertTrue("each can be sent on alone", b.all { it.text.endsWith("\n$NOTICE") })
        assertEquals(lines, b.flatMap { it.text.lines() }.filter { it.startsWith("• ") })
    }

    @Test fun aVeryLongTitleIsShortened() {
        val b = drawn(ParagraphCard.content("很長的標題\n".repeat(400), "預算通過。[1:48]")).single()
        assertTrue(b.text.lines().first().endsWith("…"))
        assertTrue(b.text, "預算通過。\n1:48" in b.text)
    }

    @Test fun aVeryLongListOfTimesGoesOnInOtherPictures() {
        val times = (0 until 900).map { "${it / 60 + 1}:%02d:00".format(it % 60) }
        val b = drawn(ParagraphCard.content("週會", "預算通過。" + times.joinToString("") { "[$it]" }))
        assertTrue("${b.size} pictures", b.size > 2)
        assertEquals(times, b.flatMap { Regex("""\d+:\d\d:\d\d""").findAll(it.text).map { m -> m.value } })
    }

    /** The times take no room from the pictures that do not show them. */
    @Test fun theTimesDoNotShortenTheOtherPictures() {
        val text = "預算通過，五月上線。".repeat(300)
        val many = (0 until 200).map { "1:%02d:%02d".format(it / 60, it % 60) }
        val without = drawn(ParagraphCard.Content("週會", text, emptyList())); val with = drawn(ParagraphCard.Content("週會", text, many))
        assertEquals(without.dropLast(1).map { it.height }, with.take(without.size - 1).map { it.height })
    }

    @Test fun everyLineIsOnExactlyOnePicture() {
        for (n in listOf(1, 9, 10, 11, 95)) {
            val p = ParagraphCard.pages(n, 100) { a, b -> (b - a + 1) * 10 }
            assertEquals((0 until n).toList(), p.flatten())
            assertTrue(p.all { it.count() <= 10 })
        }
        assertEquals("a line taller than a picture still advances", 3, ParagraphCard.pages(3, 5) { a, b -> (b - a + 1) * 10 }.size)
    }

    private fun write(card: ParagraphCard.Content, dir: File = ParagraphCard.stage(tmp.root), before: () -> Unit = {}) =
        ParagraphCard.write(dir, card, "Prime Minutes", Locale.US, NOTICE, before)

    @Test fun whatIsPreviewedIsWhatIsSent() {
        val dir = File(tmp.root, "share_out")
        val card = ParagraphCard.content("Secret deal", "Text.")
        val preview = write(card).single()
        val seen = preview.file.readBytes()
        preview.file.setLastModified(1_000_000L)   // looked at for a long time
        val first = ParagraphCard.publish(dir, listOf(preview)).single()
        assertArrayEquals(seen, first.readBytes())
        assertFalse(preview.file.parentFile!!.exists())
        ParagraphCard.deleteOld(dir)
        assertTrue("just sent: its receiver has yet to read it", first.exists())
        val second = ParagraphCard.publish(dir, write(card)).single()
        assertFalse(first.exists())
        assertNotEquals("a receiver must not show the previous card from its cache", first.name, second.name)
        assertTrue(second.name, Regex("card-[0-9a-f]{8}-1\\.png").matches(second.name))
    }

    /** A quick second tap on Share: sending again would first empty what the open share sheet points at. */
    @Test fun aCardIsHandedOverOnce() {
        val card = ParagraphCard.content("Weekly", "Text."); val pictures = write(card)
        val staged = StagedCard(card, Locale.US, Result.success(pictures), AtomicBoolean())
        assertEquals(pictures, staged.handOver())
        assertNull(staged.handOver())
    }

    @Test fun thePicturesOfTheCardBeforeAreNotShownForTheNext() {
        val card = ParagraphCard.content("Weekly", "Text.")
        val staged = StagedCard(card, Locale.US, Result.success(emptyList()), AtomicBoolean())
        assertTrue(staged.shows(ParagraphCard.content("Weekly", "Text."), Locale.US))
        assertFalse(staged.shows(card.copy(title = "Renamed"), Locale.US))
        assertFalse(staged.shows(card, Locale.TAIWAN))
    }

    @Test fun whatAKilledPreviewLeftGoesAtOnceAndAnOpenOneStays() {
        val root = File(tmp.root, "card_preview")
        val left = File(root, "card-" + java.util.UUID.randomUUID()).apply { mkdirs(); File(this, "card-1.png").writeText("x") }
        val open = write(ParagraphCard.content("Weekly", "Text."), ParagraphCard.stage(root)).single()
        ParagraphCard.deleteStages(root)
        assertFalse(left.exists())
        assertTrue(open.file.exists())
    }

    @Test fun aCancelledCardLeavesNoFileAndIsNoFailure() {
        val dir = ParagraphCard.stage(tmp.root); var n = 0
        val long = ParagraphCard.content("週會", "預算通過，五月上線。".repeat(300))
        assertThrows(CancellationException::class.java) { write(long, dir) { if (++n == 2) throw CancellationException("closed") } }
        assertEquals("the rest is not drawn", 2, n)
        assertFalse(dir.exists())
    }

    @Test fun theGlyphsFollowTheSummaryUnderAnEnglishInterface() {
        assertEquals("Hans", ParagraphCard.locale("zh-Hans-CN", Locale.US).script)
        assertEquals("Hant", ParagraphCard.locale("zh-Hant-TW", Locale.US).script)
        assertEquals(Locale.US, ParagraphCard.locale(null, Locale.US))
    }

    @Test fun anOldCardIsDeletedAFreshOneAndOtherFilesStay() {
        val now = 10_000_000_000L
        fun file(name: String, at: Long) = tmp.newFile(name).apply { setLastModified(at) }
        val old = file("card-a-1.png", now - 2 * 60 * 60_000L)
        val fresh = file("card-b-1.png", now - 60_000L)
        val pdf = file("meeting.pdf", now - 2 * 60 * 60_000L)
        ParagraphCard.deleteOld(tmp.root, now)
        assertFalse(old.exists())
        assertTrue(fresh.exists() && pdf.exists())
    }
}
