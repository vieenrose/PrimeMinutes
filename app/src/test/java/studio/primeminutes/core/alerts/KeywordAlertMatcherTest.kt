package studio.primeminutes.core.alerts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.events.TranscriptEvent.Utterance

/** The name/keyword matcher (#53) on scripted live snapshots: pure JVM, no model, no Android. */
class KeywordAlertMatcherTest {
    private fun u(i: Int, text: String, start: Double, end: Double = start + 2.0) = Utterance(i, text, start, end)

    private fun matcher(vararg words: String, fold: (String) -> String = { it }) =
        KeywordAlertMatcher(fold).apply { setKeywords(words.toList()) }

    /** The words of each hit, in order. */
    private fun List<KeywordAlertMatcher.Hit>.words() = map { it.keywords }

    private val talk = listOf(
        u(0, "Good morning everyone", 0.0),
        u(1, "Luigi, can you take the budget?", 3.0),
        u(2, "Sure, I'll look at the budget numbers", 6.0),
        u(3, "Thanks Luigi", 9.0),
    )

    @Test fun provisionalLinesNeverAlert() {
        val m = matcher("Luigi")
        // Line 1 is still provisional (stable = 1): its speaker and text may change.
        assertTrue(m.scan(talk.take(2), stable = 1).isEmpty())
        // It settles: now it alerts.
        val hits = m.scan(talk.take(3), stable = 2)
        assertEquals(listOf(listOf("Luigi")), hits.words())
        assertEquals(1, hits.single().index)
        assertEquals(3.0, hits.single().startSec, 0.0)
        assertEquals("Luigi, can you take the budget?", hits.single().text)
    }

    @Test fun replaceAllSnapshotsAlertEachLineOnce() {
        val m = matcher("budget")
        val first = m.scan(talk.take(3), stable = 2)
        assertEquals(1, first.size)
        // Every later snapshot repeats the stable prefix, with a growing provisional tail.
        repeat(5) { assertTrue(m.scan(talk.take(3), stable = 2).isEmpty()) }
        assertTrue(m.scan(talk, stable = 2).isEmpty())
        // Line 2 (also "budget", 3 s later) is inside the repeat delay: no new alert when it settles.
        assertTrue(m.scan(talk, stable = 3).isEmpty())
    }

    @Test fun theFinalSnapshotNeverAlerts() {
        val m = matcher("Luigi", "budget")
        assertEquals(1, m.scan(talk.take(3), stable = 2).size)   // line 1: Luigi + budget
        m.end()
        // The final pass re-attributes everything and re-cuts the lines: even the never-settled tail
        // ("Thanks Luigi", far past the repeat delay) stays silent.
        val final = listOf(
            u(0, "Good morning everyone Luigi", 0.0),
            u(1, "can you take the budget? Sure", 4.0),
            u(2, "I'll look at the budget numbers", 7.0),
            u(3, "Thanks Luigi", 60.0),
        )
        assertTrue(m.scan(final, stable = final.size).isEmpty())
        assertFalse(m.active)
    }

    @Test fun aRecutLineWithinTheRepeatDelayDoesNotAlertTwice() {
        // Defence in depth when the end is not signalled: a line re-cut by the final pass, still
        // holding a word that alerted seconds earlier, is caught by the repeat delay.
        val m = matcher("Luigi")
        assertEquals(1, m.scan(talk.take(3), stable = 2).size)
        val recut = listOf(u(0, "Good morning everyone", 0.0), u(1, "Luigi", 2.5), u(2, "can you take the budget? Luigi", 3.5))
        assertTrue(m.scan(recut, stable = 3).isEmpty())
    }

    @Test fun caseIsIgnored() {
        assertEquals(1, matcher("LUIGI").scan(listOf(u(0, "thanks luigi", 0.0)), 1).size)
        assertEquals(1, matcher("luigi").scan(listOf(u(0, "THANKS LUIGI", 0.0)), 1).size)
    }

    @Test fun latinWordsMatchWholeWordsOnly() {
        fun hits(word: String, text: String) = matcher(word).scan(listOf(u(0, text, 0.0)), 1).size
        assertEquals(0, hits("art", "let's start"))
        assertEquals(0, hits("art", "the artist"))
        assertEquals(1, hits("art", "the art of it"))
        assertEquals(1, hits("art", "Art."))
        assertEquals(1, hits("Luigi", "Luigi's turn"))
        assertEquals(0, hits("3", "in 2023"))
        assertEquals(1, hits("Q3", "the Q3 numbers"))
        assertEquals(1, hits("action item", "one more action   item here"))   // runs of spaces
        assertEquals(1, hits("C++", "we write C++ code"))
        // A later occurrence counts when the first one is inside a longer word.
        assertEquals(1, hits("art", "starting with art"))
    }

    @Test fun latinWordsNextToChineseStillMatch() {
        // Chinese is written without spaces: a Han character is not part of the Latin word.
        assertEquals(1, matcher("Luigi").scan(listOf(u(0, "我們請Luigi說明", 0.0)), 1).size)
        assertEquals(1, matcher("API").scan(listOf(u(0, "這個API要改", 0.0)), 1).size)
    }

    @Test fun chineseWordsMatchAnywhere() {
        assertEquals(1, matcher("預算").scan(listOf(u(0, "今年的預算是多少", 0.0)), 1).size)
        // The recognizer may space Han characters; Chinese is not spaced.
        assertEquals(1, matcher("預算").scan(listOf(u(0, "今年的 預 算 是", 0.0)), 1).size)
        assertEquals(1, matcher("預 算").scan(listOf(u(0, "今年的預算", 0.0)), 1).size)
    }

    @Test fun fullWidthFormsFold() {
        assertEquals(1, matcher("ＬＵＩＧＩ").scan(listOf(u(0, "thanks luigi", 0.0)), 1).size)
        assertEquals(1, matcher("Q3").scan(listOf(u(0, "看一下Ｑ３的數字", 0.0)), 1).size)
    }

    @Test fun bothSidesAreFolded() {
        // A stand-in for PeopleStore.fold (OpenCC t2s): Traditional → Simplified, character by character.
        val t2s = mapOf('預' to '预', '會' to '会', '議' to '议')
        val fold: (String) -> String = { s -> s.map { t2s[it] ?: it }.joinToString("") }
        // A Traditional keyword finds Simplified speech, and the other way round.
        assertEquals(1, matcher("預算", fold = fold).scan(listOf(u(0, "今年的预算", 0.0)), 1).size)
        assertEquals(1, matcher("会议", fold = fold).scan(listOf(u(0, "這次會議", 0.0)), 1).size)
        // The hit names the word as the user typed it, and the line as it is shown.
        val hit = matcher("預算", fold = fold).scan(listOf(u(0, "今年的预算", 0.0)), 1).single()
        assertEquals(listOf("預算"), hit.keywords)
        assertEquals("今年的预算", hit.text)
    }

    @Test fun theSameWordWaitsTheRepeatDelay() {
        val m = matcher("Luigi")
        val lines = listOf(
            u(0, "Luigi", 10.0),        // alerts
            u(1, "Luigi again", 25.0),  // 15 s later: too soon
            u(2, "and Luigi", 39.9),    // 29.9 s after the last alert: still too soon
            u(3, "Luigi, you there?", 40.0), // 30 s after it: alerts again
            u(4, "Luigi!", 50.0),       // 10 s after that: too soon
        )
        val hits = m.scan(lines, stable = lines.size)
        assertEquals(listOf(0, 3), hits.map { it.index })
    }

    @Test fun eachWordHasItsOwnRepeatDelay() {
        val m = matcher("Luigi", "budget")
        val lines = listOf(u(0, "Luigi", 0.0), u(1, "the budget", 5.0), u(2, "Luigi and the budget", 10.0))
        val hits = m.scan(lines, stable = 3)
        assertEquals(listOf(listOf("Luigi"), listOf("budget")), hits.words())
    }

    @Test fun severalWordsOnOneLineMakeOneAlert() {
        val hits = matcher("Luigi", "budget").scan(listOf(u(0, "Luigi, the budget please", 0.0)), 1)
        assertEquals(listOf(listOf("Luigi", "budget")), hits.words())
    }

    @Test fun anEmptyListIsOff() {
        val m = KeywordAlertMatcher()
        assertFalse(m.active)
        assertTrue(m.scan(talk, stable = talk.size).isEmpty())
        m.setKeywords(listOf("", "   "))
        assertFalse(m.active)
        assertTrue(m.scan(talk, stable = talk.size).isEmpty())
    }

    @Test fun wordsAddedMidRecordingWatchOnlyTheLinesToCome() {
        val m = KeywordAlertMatcher()
        assertTrue(m.scan(talk.take(3), stable = 2).isEmpty())   // nothing watched: lines 0-1 pass
        m.setKeywords(listOf("Luigi"))
        // Line 1 ("Luigi, can you…") settled before the word was added: no alert from the past.
        val hits = m.scan(talk, stable = 4)
        assertEquals(listOf(3), hits.map { it.index })   // "Thanks Luigi", settled after
    }

    @Test fun nameAndKeywordSpelledAlikeAlertOnce() {
        val hits = matcher("Luigi", "luigi").scan(listOf(u(0, "Luigi", 0.0)), 1)
        assertEquals(listOf(listOf("Luigi")), hits.words())
    }

    @Test fun aShrinkingStableCountIsIgnored() {
        val m = matcher("Luigi")
        assertEquals(1, m.scan(talk, stable = 2).size)
        assertTrue(m.scan(talk, stable = 1).isEmpty())
        assertTrue(m.scan(talk.take(1), stable = 9).isEmpty())   // stable past the list: clamped
    }

    @Test fun parseSplitsWhatTheUserTyped() {
        assertEquals(listOf("預算", "時程", "Luigi", "Q3", "launch"), KeywordAlertMatcher.parse("預算、時程，Luigi, Q3;launch"))
        assertEquals(listOf("a", "b"), KeywordAlertMatcher.parse(" a \n\n b ；a "))
        assertEquals(emptyList<String>(), KeywordAlertMatcher.parse(" ,， "))
    }

    @Test fun lineAtFindsTheJumpTarget() {
        assertEquals(-1, KeywordAlertMatcher.lineAt(emptyList(), 3.0))
        assertEquals(1, KeywordAlertMatcher.lineAt(talk, 3.0))     // a line's own start
        assertEquals(1, KeywordAlertMatcher.lineAt(talk, 4.5))     // inside it
        assertEquals(3, KeywordAlertMatcher.lineAt(talk, 99.0))    // past the end: the last line
        assertEquals(0, KeywordAlertMatcher.lineAt(talk, -1.0))
    }
}
