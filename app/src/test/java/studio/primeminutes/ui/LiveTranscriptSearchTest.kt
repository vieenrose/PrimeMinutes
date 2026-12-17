package studio.primeminutes.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Find in the live transcript (#54): matching, highlight ranges, the fold cache, and the current match across snapshots. */
class LiveTranscriptSearchTest {
    /** A stand-in for PeopleStore.fold: a few 繁→简 characters, and the real width changes of the T→S table. */
    private val script = mapOf(
        "會" to "会", "議" to "议", "開" to "开", "陣" to "阵", "歲" to "岁",
        "嗰" to "𠮶",   // TSCharacters: one UTF-16 unit → a supplementary character (two)
        "𡻕" to "岁",   // and the other way round
        "Æ" to "AE",    // a fold that expands one character into two
    )
    private fun fold(s: String) = script[s] ?: s

    private fun search(lines: List<String>, query: String, fromLine: Int = Int.MAX_VALUE): Pair<LiveTranscriptSearch, LiveSearchResult> {
        val s = LiveTranscriptSearch(::fold)
        s.setQuery(query, fromLine)
        return s to s.result(lines)
    }

    private fun LiveSearchResult.texts(lines: List<String>) = hits.map { lines[it.line].substring(it.start, it.end) }

    // --- matching ------------------------------------------------------------------------------

    @Test fun traditionalQueryFindsSimplifiedWordsAndCaseIsIgnored() {
        val lines = listOf("今天的会议很长", "The Budget is 80k", "BUDGET again, budget")
        assertEquals(listOf(LiveHit(0, 3, 5)), search(lines, "會議").second.hits)
        val r = search(lines, "budget").second
        assertEquals(listOf(LiveHit(1, 4, 10), LiveHit(2, 0, 6), LiveHit(2, 14, 20)), r.hits)
        assertEquals(listOf("Budget", "BUDGET", "budget"), r.texts(lines))
    }

    @Test fun simplifiedQueryFindsTraditionalWords() {
        val lines = listOf("我們開會")
        assertEquals(listOf("開會"), search(lines, "开会").second.texts(lines))
    }

    @Test fun matchesDoNotOverlap() =
        assertEquals(listOf(LiveHit(0, 0, 2), LiveHit(0, 2, 4)), search(listOf("aaaaa"), "aa").second.hits)

    @Test fun blankQueryMatchesNothingAndSpacesAroundAreIgnored() {
        assertEquals(0, search(listOf("a b"), "   ").second.count)
        assertEquals(listOf(LiveHit(0, 4, 10)), search(listOf("the budget."), " budget ").second.hits)
    }

    @Test fun sameQueryAfterTrimKeepsTheCurrentMatch() {
        val lines = listOf("budget", "budget", "budget")
        val (s, _) = search(lines, "budget")
        s.prev()
        assertEquals(1, s.result(lines).current)
        assertFalse(s.setQuery("budget ", Int.MAX_VALUE))
        assertEquals(1, s.result(lines).current)
        assertTrue(s.setQuery("budge", Int.MAX_VALUE))
    }

    // --- highlight ranges map back to the displayed text -------------------------------------

    @Test fun highlightsMapBackWhenTheFoldChangesWidth() {
        // 𡻕 (2 units) folds to 岁 (1), 嗰 (1) to 𠮶 (2): folded and displayed offsets disagree after them.
        val lines = listOf("𡻕末嗰陣開會")
        assertEquals(listOf(LiveHit(0, 5, 7)), search(lines, "開會").second.hits)
        assertEquals(listOf("開會"), search(lines, "开会").second.texts(lines))
        assertEquals(listOf("𡻕末"), search(lines, "歲末").second.texts(lines))
        assertEquals(listOf("嗰陣"), search(lines, "嗰阵").second.texts(lines))
        assertEquals(listOf("嗰"), search(lines, "𠮶").second.texts(lines))
    }

    @Test fun aMatchInsideAnExpansionCoversTheWholeCharacter() {
        val lines = listOf("Æsir")
        assertEquals(listOf("Æ"), search(lines, "e").second.texts(lines))
        assertEquals(listOf("Æsir"), search(lines, "esir").second.texts(lines))
        assertEquals(listOf("Æs"), search(lines, "aes").second.texts(lines))
    }

    @Test fun capitalsNeverChangeWidth() {
        // String.lowercase() writes İ as two units (i + combining dot); per code point it stays one.
        val lines = listOf("İstanbul, İSTANBUL")
        assertEquals(listOf("İstanbul", "İSTANBUL"), search(lines, "istanbul").second.texts(lines))
    }

    @Test fun foldedLineMapsEveryCharacterBack() {
        val f = CodePointFold(::fold).line("a嗰b")
        assertEquals("a𠮶b", f.folded)
        assertEquals(listOf(0, 1, 1, 2), (0..3).map(f::sourceStart))
        assertEquals(listOf(1, 2, 2, 3), (1..4).map(f::sourceEnd))
        // One to one (the usual case): no map, offsets are the same.
        val g = CodePointFold(::fold).line("會議 OK")
        assertEquals("会议 ok", g.folded)
        assertEquals(3, g.sourceStart(3))
        assertEquals(5, g.sourceEnd(5))
    }

    @Test fun eachCodePointGoesThroughTheScriptFoldOnce() {
        val f = CodePointFold(::fold)
        f.fold("會會會議")
        f.line("議會 會議")
        assertEquals(3, f.computed)   // 會, 議, space
    }

    // --- the fold cache: a snapshot refolds only what changed --------------------------------

    @Test fun snapshotsFoldOnlyNewAndChangedLines() {
        val s = LiveTranscriptSearch(::fold)
        s.setQuery("budget", Int.MAX_VALUE)
        s.result(listOf("one budget", "two", "three bud"))
        assertEquals(3, s.folds)
        // The settled lines come back as new String objects with the same text: kept.
        val r = s.result(listOf(String("one budget".toCharArray()), String("two".toCharArray()), "three budget", "four budget"))
        assertEquals(5, s.folds)
        assertEquals(listOf(0, 2, 3), r.hits.map { it.line })
        // A new query matches again but folds nothing.
        s.setQuery("two", Int.MAX_VALUE)
        assertEquals(listOf(LiveHit(1, 0, 3)), s.result(listOf("one budget", "two", "three budget", "four budget")).hits)
        assertEquals(5, s.folds)
        // A shorter snapshot (the final one re-attributes everything) drops the lines past its end.
        assertEquals(1, s.result(listOf("one budget", "two")).count)
        assertEquals(5, s.folds)
    }

    @Test fun nothingIsFoldedWhileTheQueryIsEmpty() {
        val s = LiveTranscriptSearch(::fold)
        assertEquals(0, s.result(listOf("one", "two")).count)
        assertEquals(0, s.folds)
    }

    // --- list items: the optional notice row comes first ------------------------------------

    @Test fun noticeShiftsItemIndexes() {
        assertEquals(0, LiveTranscriptSearch.itemOf(0, notice = false))
        assertEquals(1, LiveTranscriptSearch.itemOf(0, notice = true))
        assertEquals(8, LiveTranscriptSearch.itemOf(7, notice = true))
        assertEquals(7, LiveTranscriptSearch.lineOf(8, notice = true, lineCount = 10))
        assertEquals(0, LiveTranscriptSearch.lineOf(0, notice = true, lineCount = 10))    // the notice row
        assertEquals(9, LiveTranscriptSearch.lineOf(11, notice = true, lineCount = 10))   // the end spacer
        assertEquals(9, LiveTranscriptSearch.lineOf(10, notice = false, lineCount = 10))
        assertEquals(0, LiveTranscriptSearch.lineOf(3, notice = false, lineCount = 0))
    }

    // --- the current match --------------------------------------------------------------------

    private val meeting = listOf("intro", "the budget", "costs", "budget cut", "lunch", "budget, budget")

    @Test fun aNewQueryStartsFromWhatWasJustSaid() {
        assertEquals(LiveHit(5, 8, 14), search(meeting, "budget").second.currentHit)            // following: the latest
        assertEquals(LiveHit(3, 0, 6), search(meeting, "budget", fromLine = 4).second.currentHit)  // the last one in view
        assertEquals(LiveHit(1, 4, 10), search(meeting, "budget", fromLine = 0).second.currentHit) // none above: the first below
    }

    @Test fun nextAndPreviousWrapAround() {
        val (s, r) = search(meeting, "budget")
        assertEquals(3, r.current)
        s.next(); assertEquals(0, s.result(meeting).current)
        s.prev(); assertEquals(3, s.result(meeting).current)
        s.prev(); assertEquals(2, s.result(meeting).current)
        s.next(); s.next(); s.next(); assertEquals(1, s.result(meeting).current)
    }

    @Test fun stepsDoNothingWithoutMatches() {
        val (s, r) = search(meeting, "dessert")
        assertEquals(-1, r.current)
        s.next(); s.prev()
        assertNull(s.result(meeting).currentHit)
    }

    @Test fun newMatchesChangeTheCountNotTheCurrentMatch() {
        val (s, _) = search(meeting, "budget", fromLine = 2)
        assertEquals(LiveHit(1, 4, 10), s.result(meeting).currentHit)
        val more = meeting + listOf("budget again", "the budget is final")
        val r = s.result(more)
        assertEquals(6, r.count)
        assertEquals(0, r.current)
        assertEquals(LiveHit(1, 4, 10), r.currentHit)
    }

    @Test fun aMatchAppearingAboveMovesTheCounterNotTheMatch() {
        val (s, r0) = search(meeting, "budget", fromLine = 4)
        assertEquals(LiveHit(3, 0, 6), r0.currentHit)
        assertEquals(1, r0.current)
        // The provisional line 2 is revised and now says it too.
        val revised = meeting.toMutableList().also { it[2] = "budget costs" }
        val r = s.result(revised)
        assertEquals(LiveHit(3, 0, 6), r.currentHit)
        assertEquals(2, r.current)
    }

    @Test fun aSplitLineKeepsTheMatch() {
        val before = listOf("hello", "we discussed the budget and the plan")
        val (s, r0) = search(before, "budget")
        assertEquals(LiveHit(1, 17, 23), r0.currentHit)
        val after = listOf("hello", "we discussed", "the budget and the plan", "budget later")
        val r = s.result(after)
        assertEquals(LiveHit(2, 4, 10), r.currentHit)
        assertEquals(2, r.count)
    }

    @Test fun mergedLinesKeepTheMatch() {
        val before = listOf("budget first", "we discussed", "the budget", "and the budget")
        val (s, _) = search(before, "budget", fromLine = 2)
        assertEquals(LiveHit(2, 4, 10), s.result(before).currentHit)
        // The final snapshot re-attributes everything and joins lines 1 and 2.
        val r = s.result(listOf("budget first", "we discussed the budget", "and the budget"))
        assertEquals(LiveHit(1, 17, 23), r.currentHit)
    }

    @Test fun aVanishedMatchGivesWayToTheNearestOneWhichThenStays() {
        val lines = listOf("budget one", "two", "the budget three", "four", "budget five")
        val (s, _) = search(lines, "budget", fromLine = 2)
        assertEquals(LiveHit(2, 4, 10), s.result(lines).currentHit)
        // The provisional text is revised: that word is gone. The nearest match (line 4) is current…
        val revised = lines.toMutableList().also { it[2] = "the bud three" }
        assertEquals(LiveHit(4, 0, 6), s.result(revised).currentHit)
        // …and stays current when the word comes back above it.
        assertEquals(LiveHit(4, 0, 6), s.result(lines).currentHit)
    }

    @Test fun matchesThatAllVanishComeBackToTheSameOne() {
        val lines = listOf("x budget", "y budget")
        val (s, _) = search(lines, "budget")
        s.prev()
        assertEquals(LiveHit(0, 2, 8), s.result(lines).currentHit)
        assertEquals(-1, s.result(listOf("x", "y")).current)
        assertEquals(LiveHit(0, 2, 8), s.result(lines).currentHit)
    }

    @Test fun aQueryWithNoMatchYetPicksTheFirstOneThatArrives() {
        val (s, r0) = search(listOf("intro", "costs"), "budget", fromLine = 1)
        assertEquals(-1, r0.current)
        val r = s.result(listOf("intro", "costs", "budget now", "budget again"))
        assertEquals(LiveHit(2, 0, 6), r.currentHit)
    }

    @Test fun hitsInReturnsOneLinesMatches() {
        val r = search(meeting, "budget").second
        assertEquals(listOf(LiveHit(5, 0, 6), LiveHit(5, 8, 14)), r.hitsIn(5))
        assertEquals(listOf(LiveHit(1, 4, 10)), r.hitsIn(1))
        assertTrue(r.hitsIn(0).isEmpty())
        assertTrue(r.hitsIn(42).isEmpty())
    }
}
