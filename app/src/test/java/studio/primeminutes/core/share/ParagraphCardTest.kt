package studio.primeminutes.core.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale

/** Issue #102: what a paragraph's card says, that nothing of a long one is lost, and that old files go. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ParagraphCardTest {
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

    @Test fun aNormalParagraphIsOnePicture() {
        val b = ParagraphCard.render(ParagraphCard.content("週會", "預算通過，五月上線。".repeat(20) + "[1:48]"), "Prime Minutes", Locale.TAIWAN)
        assertEquals(1, b.size)
        assertEquals(ParagraphCard.WIDTH, b[0].width)
        assertEquals("a light background in any theme", android.graphics.Color.WHITE, b[0].getPixel(0, 0))
    }

    @Test fun aLongParagraphGoesOnInAnotherPicture() {
        val b = ParagraphCard.render(ParagraphCard.content("週會", "預算通過，五月上線。".repeat(300)), "Prime Minutes", Locale.TAIWAN)
        assertTrue("${b.size} pictures", b.size > 1)
        b.forEach { assertTrue("height ${it.height}", it.height <= ParagraphCard.MAX_HEIGHT) }
    }

    @Test fun everyLineIsOnExactlyOnePicture() {
        for (n in listOf(1, 9, 10, 11, 95)) {
            val p = ParagraphCard.pages(n, 100) { a, b -> (b - a + 1) * 10 }
            assertEquals((0 until n).toList(), p.flatten())
            assertTrue(p.all { it.count() <= 10 })
        }
        assertEquals("a line taller than a picture still advances", 3, ParagraphCard.pages(3, 5) { a, b -> (b - a + 1) * 10 }.size)
    }

    @Test fun aNewCardReplacesTheOldFilesAndItsNameTellsNothing() {
        val dir = File(tmp.root, "share_out")
        val pics = ParagraphCard.render(ParagraphCard.content("Secret deal", "Text."), "Prime Minutes", Locale.US)
        val first = ParagraphCard.write(dir, pics).single()
        val second = ParagraphCard.write(dir, pics).single()
        assertFalse(first.exists())
        assertTrue(second.length() > 0)
        assertNotEquals("a receiver must not show the previous card from its cache", first.name, second.name)
        assertTrue(second.name, Regex("card-[0-9a-f]{8}-1\\.png").matches(second.name))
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
