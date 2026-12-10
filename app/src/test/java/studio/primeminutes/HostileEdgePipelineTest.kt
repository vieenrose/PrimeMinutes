package studio.primeminutes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.export.Cites
import studio.primeminutes.core.export.ExportNotes
import studio.primeminutes.core.export.TranscriptExport
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.reader.SummaryStreamSanitizer
import studio.primeminutes.core.session.PrimeMinutesSession

/**
 * E1/E2/E4 hostile-edge coverage of the pure-JVM pipeline helpers: silence/empty/zero-turn
 * inputs, ultra-short meetings, hostile Unicode, path-traversal titles, citation preservation.
 * Pure JVM: no Android framework API is touched.
 */
class HostileEdgePipelineTest {

    private fun u(i: Int, text: String, start: Double = 0.0, end: Double = 1.0, spk: Int? = null) =
        TranscriptEvent.Utterance(index = i, text = text, startSec = start, endSec = end, speaker = spk)

    private fun sanitized(vararg pieces: String, speakerRefs: Map<Int, String> = emptyMap()): SummaryStreamSanitizer.Snapshot {
        val s = SummaryStreamSanitizer(speakerRefs = speakerRefs)
        for (p in pieces) s.onToken(p)
        return s.flush()
    }

    private fun hasLoneSurrogate(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return true
                i += 2
            } else {
                if (Character.isLowSurrogate(c)) return true
                i++
            }
        }
        return false
    }

    // ---------- E1: silence / empty / zero-turn ----------

    @Test fun emptyAndWhitespaceOnlySanitizerInputFlushesEmpty() {
        assertEquals("", sanitized("").fullCleanText)
        val snap = sanitized("   \n\t  ")
        assertEquals("", snap.fullCleanText)
        assertTrue(snap.settledBlocks.isEmpty())
        assertEquals("", snap.activeTail)
        assertEquals("", sanitized("", "", "").fullCleanText)
    }

    @Test fun punctuationOnlyAndUnclosedPlanDoNotCrashSanitizer() {
        assertEquals("...", sanitized("...").fullCleanText)
        assertEquals("", sanitized("<plan>half a plan with no close").fullCleanText)
        assertEquals("", sanitized("<p").fullCleanText)
    }

    @Test fun zeroTurnTranscriptExportsEmpty() {
        assertTrue(TranscriptExport.turns(emptyList()).isEmpty())
        assertEquals(5, TranscriptExport.gutterWidth(emptyList()))
        val blanks = listOf(u(0, ""), u(1, "   "), u(2, "\n\n"), u(3, " \t "))
        assertTrue(TranscriptExport.turns(blanks).isEmpty())
        // Punctuation-only is still a turn (non-blank text), never a crash.
        assertEquals(listOf("..."), TranscriptExport.turns(listOf(u(0, "..."))).map { it.text })
    }

    @Test fun trivialEmptyAndLetterlessCiteText() {
        assertTrue(Cites.trivial(""))
        assertTrue(Cites.trivial("   "))
        assertTrue(Cites.trivial("..."))
        assertTrue(Cites.trivial("3"))
        assertTrue(Cites.trivial("-"))
        assertFalse(Cites.trivial("hello"))
        assertEquals("", Cites.clauseEndCites(""))
        assertEquals("", Cites.clauseEndCites("   ").trim())
    }

    @Test fun titleCleanRejectsEmptyAndLetterless() {
        val card = ModelCard.TitleCard(prompt = "p", maxTokens = 16)
        assertNull(card.clean(""))
        assertNull(card.clean("   \n\t"))
        assertNull(card.clean("..."))
        assertNull(card.clean("[0:12]"))
    }

    // ---------- E2: ultra-short (sub-30s) meetings ----------

    @Test fun minReplyCharsScalesDownForTinyPartsAndNeverNegative() {
        val card = ModelCard.OnePassCard(prompt = "x {transcript} y", maxTokens = 100)
        assertEquals(0, card.minReplyChars(0))
        assertEquals(0, card.minReplyChars(-500))
        assertEquals(7, card.minReplyChars(100))          // 7% of a 100-char part
        assertEquals(70, card.minReplyChars(1000))
        assertEquals(1500, card.minReplyChars(1_000_000)) // capped at minChars
    }

    @Test fun lengthRangeForUltraShortMeetingUsesBaseAndCaps() {
        val card = ModelCard.OnePassCard(prompt = "x {transcript} y", maxTokens = 100)
        assertEquals("700 至 900", card.lengthRange(0))
        assertEquals("700 至 900", card.lengthRange(10))
        assertEquals("700 至 900", card.lengthRange(29))
        assertEquals("700 至 900", card.lengthRange(-42))
        assertEquals("1200 至 1400", card.lengthRange(3600))
        assertEquals("2100 至 2300", card.lengthRange(100_000)) // capped at lenCap
    }

    @Test fun singleShortTurnClockAndGutter() {
        val turns = listOf(u(0, "hi", start = 0.0, end = 2.0, spk = 0))
        assertEquals(5, TranscriptExport.gutterWidth(turns))
        assertEquals("00:00", TranscriptExport.clock(0.0))
        assertEquals("00:00", TranscriptExport.clock(-30.0))
        assertEquals("00:00", TranscriptExport.clock(Double.NaN))
        assertEquals("00:29", TranscriptExport.clock(29.9))
        assertEquals("01:00:00", TranscriptExport.clock(3600.0))
        assertEquals("00:00", TranscriptExport.clock(Double.POSITIVE_INFINITY))
        assertEquals("00:00", TranscriptExport.clock(Double.NEGATIVE_INFINITY))
    }

    @Test fun titleCleanFirstLineHeadingAndLabelOnShortReplies() {
        val card = ModelCard.TitleCard(prompt = "p", maxTokens = 16)
        assertEquals("Heading", card.clean("# Heading\nsecond line ignored"))
        assertEquals("標題測試", card.clean("「標題測試」"))
        val labelled = ModelCard.TitleCard(prompt = "p", maxTokens = 16, label = Regex("^標題："))
        assertEquals("測試標題", labelled.clean("標題：測試標題"))
        assertEquals("a".repeat(36), card.clean("a".repeat(200)))
    }

    @Test fun citeSecondsAndMarkdownAnchorsForShortTimestamps() {
        assertEquals(0, ExportNotes.seconds("0:00"))
        assertEquals(754, ExportNotes.seconds("12:34"))
        assertEquals(3723, ExportNotes.seconds("1:02:03"))
        val starts = listOf(0.0, 12.0, 3723.0)
        assertEquals(
            "Done [0:12](#t-12) and [1:02:03](#t-3723).",
            ExportNotes.mdCites("Done [0:12] and [1:02:03].", starts),
        )
        assertEquals("Done `0:12`.", ExportNotes.mdCites("Done [0:12]."))
        assertEquals("t-0", ExportNotes.anchor(-5.0))
    }

    // ---------- E4: hostile Unicode, citations, filename traversal ----------

    @Test fun hostileUnicodeSurvivesSanitizerAndCitationsPreserved() {
        val family = "👨‍👩‍👧‍👦"
        val snap = sanitized("Family $family arrived at [12:34] and [[3]] done.")
        assertTrue(snap.fullCleanText.contains(family))
        assertTrue(snap.fullCleanText.contains("[12:34]"))
        assertTrue(snap.fullCleanText.contains("[[3]]"))
        assertFalse(hasLoneSurrogate(snap.fullCleanText))
    }

    @Test fun splitSurrogatePairAndSpeakerRefAcrossTokens() {
        val snap = sanitized("😀 half", " S", "1 spoke at [1:02:", "03].", speakerRefs = mapOf(1 to "Alice"))
        assertTrue(snap.fullCleanText.contains("😀"))
        // A token boundary inside a surrogate pair must reassemble, not corrupt.
        val split = sanitized("\uD83D", "\uDE00 done")
        assertEquals("😀 done", split.fullCleanText)
        assertTrue(snap.fullCleanText.contains("Alice"))
        assertTrue(snap.fullCleanText.contains("[1:02:03]"))
    }

    @Test fun controlNulAndRtlOverridePassThroughWithoutCrash() {
        val hostile = "a\u0000b\u0007c\u202Edef\u0301"
        val snap = sanitized(hostile)
        assertEquals(hostile, snap.fullCleanText)
        val cites = Cites.clauseEndCites("\u202Eevil [0:12] text. Next 👨‍👩‍👧‍👦 [1:02:03] end.")
        assertTrue(cites.contains("[0:12]"))
        assertTrue(cites.contains("[1:02:03]"))
        assertEquals("\u00A0[1:12]", Cites.itemCite("", "1:12"))
        assertTrue(Cites.itemCite("👨‍👩‍👧‍👦 meeting", "0:05").endsWith("[0:05]"))
    }

    @Test fun emojiZwjTitleCleanKeepsCodePointBoundaries() {
        val card = ModelCard.TitleCard(prompt = "p", maxTokens = 64)
        val family = "👨‍👩‍👧‍👦"
        val out = card.clean(family.repeat(10))!!
        assertEquals(36, out.codePointCount(0, out.length))
        assertEquals(family.repeat(5) + "👨", out)
        assertFalse(hasLoneSurrogate(out))
    }

    @Test fun traversalTitlesAreNeutralizedToSafeStems() {
        fun stem(title: String?): String = PrimeMinutesSession.suggestFileName(title, "pdf").removeSuffix(".pdf")
        assertEquals("etc_passwd", stem("../../etc/passwd"))
        assertEquals("abs_path", stem("/abs/path"))
        assertEquals("a_b_c_d_e_f_g_h_i_j", stem("a/b\\c:d*e?f\"g<h>i|j"))
        assertEquals("primeminutes_session", stem("../CON"))
        assertEquals("primeminutes_session", stem("aux.txt"))
        assertEquals("meeting", stem("meeting..."))
        for (t in listOf("..\\..\\win.ini", "....//....//etc", "C:\\temp\\x", "a:b:c")) {
            val s = stem(t)
            assertFalse("slash in '$s'", s.contains('/'))
            assertFalse("backslash in '$s'", s.contains('\\'))
            assertFalse("dotdot in '$s'", s.contains(".."))
            assertFalse("colon in '$s'", s.contains(':'))
        }
    }

    @Test fun hostileUnicodeTitlesFallBackOrStripCleanly() {
        fun name(title: String?): String = PrimeMinutesSession.suggestFileName(title, "pdf")
        assertEquals("Café_evil_name.pdf", name("Café\u202Eevil\u0000name"))
        assertEquals("Meeting.pdf", name("👨‍👩‍👧‍👦 Meeting"))
        assertEquals("primeminutes_session.pdf", name("👨‍👩‍👧‍👦"))
        assertEquals("abc.pdf", name("\u0301\u202E\u0301abc"))
        val hostile = name("👨‍👩‍👧‍👦\u202E\u0000\u0007../../etc/passwd")
        assertFalse(hostile.contains('\u202E'))
        assertFalse(hostile.contains('\u0000'))
        assertFalse(hostile.contains('/'))
        assertFalse(hostile.contains(".."))
    }

    @Test fun veryLongHostileTitleStillCapsAndStaysValid() {
        val title = ("../".repeat(2000)) + "x".repeat(5000) + "\u202E".repeat(100) + "👨‍👩‍👧‍👦".repeat(200)
        val out = PrimeMinutesSession.suggestFileName(title, "pdf")
        val stem = out.removeSuffix(".pdf")
        assertTrue(out.endsWith(".pdf"))
        assertTrue(stem.length <= 60)
        assertTrue(stem.toByteArray(Charsets.UTF_8).size <= 180)
        assertFalse(hasLoneSurrogate(stem))
        assertFalse(stem.contains('/'))
        assertFalse(stem.contains(".."))
    }
}
