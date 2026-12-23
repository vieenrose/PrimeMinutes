package studio.primeminutes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import studio.primeminutes.core.audio.SkipSilence
import studio.primeminutes.core.events.SoftSplit
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.Bookmarks
import studio.primeminutes.core.power.PowerPolicy
import studio.primeminutes.core.power.PowerState
import studio.primeminutes.core.reader.Line
import studio.primeminutes.core.reader.OnePass
import studio.primeminutes.core.reader.ReaderProtocol
import studio.primeminutes.ui.components.WidthClass
import studio.primeminutes.ui.stackCaptureButtons
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class Wave3Test {
    @Test fun widthBreakpoints() {
        assertEquals(WidthClass.COMPACT, WidthClass.of(599))
        assertEquals(WidthClass.MEDIUM, WidthClass.of(600))
        assertEquals(WidthClass.MEDIUM, WidthClass.of(839))
        assertEquals(WidthClass.EXPANDED, WidthClass.of(840))
        assertFalse(WidthClass.twoPane(800, landscape = false, hasOverview = true))
        assertTrue(WidthClass.twoPane(840, landscape = false, hasOverview = true))
        assertTrue("a landscape phone keeps its panes", WidthClass.twoPane(780, landscape = true, hasOverview = true))
        assertFalse(WidthClass.twoPane(1280, landscape = true, hasOverview = false))
    }

    @Test fun silentGapsAreJumpedWithPadding() {
        val jumps = SkipSilence.jumps(listOf(5_000 to 6_000, 6_500 to 8_000, 12_000 to 13_000, 7_000 to 7_500))
        assertEquals(listOf(SkipSilence.Jump(0, 4_700), SkipSilence.Jump(8_300, 11_700)), jumps)
        assertNull("the pad after a word plays", SkipSilence.at(jumps, 8_100))
        assertEquals(jumps[1], SkipSilence.at(jumps, 9_000))
        assertNull("the landing point is outside the jump", SkipSilence.at(jumps, 11_700))
        assertTrue("1.2 s is not a gap", SkipSilence.jumps(listOf(0 to 1_000, 2_200 to 3_000)).isEmpty())
    }

    @Test fun aGapIsJumpedOnceEvenWhenTheSeekLandsShort() {
        val jumps = listOf(SkipSilence.Jump(5_000, 9_000), SkipSilence.Jump(12_000, 15_000))
        val skipper = SkipSilence.Skipper()
        assertEquals(jumps[0], skipper.next(jumps, 5_100))
        // A video lands on the sync frame before the gap and plays into it again.
        assertNull(skipper.next(jumps, 4_000))
        assertNull(skipper.next(jumps, 5_200))
        assertNull("the transcript moved the gap's edges", skipper.next(listOf(SkipSilence.Jump(4_900, 9_100)), 5_200))
        assertEquals("the next gap still jumps", jumps[1], skipper.next(jumps, 12_050))
        skipper.reset()   // the user seeked back
        assertEquals(jumps[0], skipper.next(jumps, 6_000))
        assertNull(skipper.next(jumps, 9_000 + SkipSilence.PAD_MS))
        assertEquals("passed, so it may be jumped again", jumps[0], skipper.next(jumps, 6_000))
    }

    @Test fun aPreviewIsNeverJumped() {
        val jumps = listOf(SkipSilence.Jump(5_000, 9_000))
        val skipper = SkipSilence.Skipper()
        assertNull(skipper.next(jumps, 5_100, suppressed = true))
        assertEquals("once the preview is over", jumps[0], skipper.next(jumps, 5_100))
    }

    @Test fun bookmarksDeduplicateAndFindTheirLines() {
        val marks = Bookmarks.add(Bookmarks.add(listOf(30.0), 31.0), 10.0)
        assertEquals(listOf(10.0, 30.0), marks)
        assertEquals(setOf(1, 2), Bookmarks.markedLines(listOf(0.0, 8.0, 25.0, 40.0), marks))
        assertEquals("a mark before the first line pins it", setOf(0), Bookmarks.markedLines(listOf(5.0), listOf(1.0)))
        assertTrue(Bookmarks.markedLines(emptyList(), marks).isEmpty())
    }

    @Test fun markedMomentsAreNamedInThePromptOfTheirPart() {
        val part = listOf(Line(0, "S1", "a"), Line(60, "S2", "b"), Line(120, "S1", "c"))
        assertNull("no mark, no change to the prompt", OnePass.highlightNote(part, emptyList()))
        assertNull(OnePass.highlightNote(part, listOf(500.0)))
        val note = OnePass.highlightNote(part, listOf(70.0, 80.0))!!
        assertEquals(1, Regex(Regex.escape("[${ReaderProtocol.formatTs(60)}]")).findAll(note).count())
        assertFalse(note.contains("[${ReaderProtocol.formatTs(120)}]"))
    }

    @Test fun hotOrLowPhonesUseTwoThreads() {
        assertEquals(4, PowerPolicy.llmThreads(4, PowerState()))
        assertEquals(4, PowerPolicy.llmThreads(4, PowerState(thermalStatus = 2, batteryPct = 15)))
        assertEquals(2, PowerPolicy.llmThreads(4, PowerState(thermalStatus = 3, batteryPct = 90, charging = true)))
        assertEquals(2, PowerPolicy.llmThreads(4, PowerState(batteryPct = 14)))
        assertEquals(4, PowerPolicy.llmThreads(4, PowerState(batteryPct = 14, charging = true)))
        assertEquals(1, PowerPolicy.llmThreads(1, PowerState(thermalStatus = 4)))
    }

    @Test fun onlyAnUnpluggedNearlyEmptyBatteryPauses() {
        assertTrue(PowerPolicy.shouldPause(PowerState(batteryPct = 4)))
        assertFalse(PowerPolicy.shouldPause(PowerState(batteryPct = 5)))
        assertFalse(PowerPolicy.shouldPause(PowerState(batteryPct = 2, charging = true)))
        assertFalse("an unknown level never pauses", PowerPolicy.shouldPause(PowerState()))
    }

    @Test fun aSentenceCutInTwoIsMarked() {
        assertTrue(SoftSplit.continues("我們下週要", 3.0, 3.1))
        assertTrue(SoftSplit.continues("we will ship", 3.0, 3.2))
        assertFalse(SoftSplit.continues("我們下週出貨。", 3.0, 3.1))
        assertFalse(SoftSplit.continues("好，", 3.0, 3.1))
        assertFalse(SoftSplit.continues("我們下週要", 3.0, 3.3))
        assertFalse(SoftSplit.continues("", 3.0, 3.0))
    }

    @Test fun noEllipsisAcrossAChangeOfSpeaker() {
        fun lines(second: Int) = listOf(
            TranscriptEvent.Utterance(0, "我們下週要", 0.0, 3.0, 0),
            TranscriptEvent.Utterance(1, "等一下", 3.1, 4.0, second),
        )
        assertTrue(SoftSplit.continues(lines(0), 0))
        assertFalse(SoftSplit.continues(lines(1), 0))
    }

    @Test fun captureButtonsStackOnTheCombinedTextScale() {
        assertFalse(stackCaptureButtons(1f, 1f))
        assertFalse(stackCaptureButtons(1.15f, 1f))
        assertTrue(stackCaptureButtons(1.25f, 1f))
        assertTrue("the in-app size alone", stackCaptureButtons(1f, 1.3f))
        assertTrue("neither scale alone is large", stackCaptureButtons(1.15f, 1.15f))
        assertFalse("a small system font offsets a large app one", stackCaptureButtons(0.85f, 1.3f))
    }

    @Test fun launcherShortcutsAreDeclaredAndTranslated() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/xml/shortcuts.xml"))
        val nodes = doc.getElementsByTagName("shortcut")
        val shortcuts = (0 until nodes.length).map { nodes.item(it) as Element }
        assertEquals(listOf("new_recording", "search_meetings"), shortcuts.map { it.getAttribute("android:shortcutId") })
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue("android.app.shortcuts" in manifest && "@xml/shortcuts" in manifest)
        assertTrue(".entry.ShortcutActivity" in manifest)
        val testId = File("src/testid/res/xml/shortcuts.xml").readText()
        assertEquals("the test builds' copy differs only by the package", File("src/main/res/xml/shortcuts.xml").readText(),
            testId.replace("\"studio.primeminutes.androidtest\"", "\"studio.primeminutes\""))
        for (s in shortcuts) {
            val intent = s.getElementsByTagName("intent").item(0) as Element
            assertEquals("a literal id: Android resolves no resource here", "studio.primeminutes", intent.getAttribute("android:targetPackage"))
            assertEquals("studio.primeminutes.entry.ShortcutActivity", intent.getAttribute("android:targetClass"))
            for (label in listOf("android:shortcutShortLabel", "android:shortcutLongLabel")) {
                val key = s.getAttribute(label).removePrefix("@string/")
                for (dir in listOf("values", "values-zh-rTW", "values-zh-rCN"))
                    assertTrue("$key missing in $dir", "name=\"$key\"" in File("src/main/res/$dir/strings.xml").readText())
            }
        }
    }
}
