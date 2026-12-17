package studio.primeminutes.core.alerts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.events.TranscriptEvent.Utterance
import studio.primeminutes.core.events.TranscriptEvent.UtteranceSnapshot

/** One recording's watch (#53) between the pipeline and the app: settings read live, end of capture, errors. */
class KeywordWatchTest {
    private class Sink(var words: List<String>) : KeywordAlertSink {
        val log = ArrayList<String>()
        val hits = ArrayList<KeywordAlertMatcher.Hit>()
        var throwOnAlert = false
        override fun words() = words
        override fun begin(run: Long) { log += "begin $run" }
        override fun alert(run: Long, hit: KeywordAlertMatcher.Hit) {
            if (throwOnAlert) error("notification service gone")
            log += "alert $run ${hit.index}"; hits += hit
        }
        override fun end(run: Long) { log += "end $run" }
        override fun failed(t: Throwable) { log += "failed" }
    }

    private val lines = listOf(
        Utterance(0, "hello everyone", 0.0, 2.0),
        Utterance(1, "Luigi, the budget please", 2.0, 4.0),
        Utterance(2, "the budget is late", 40.0, 42.0),
        Utterance(3, "thanks Luigi", 80.0, 82.0),
    )

    private fun snap(n: Int, stable: Int) = UtteranceSnapshot(lines.take(n), stable)

    @Test fun alertsCarryTheRecordingAndEndClosesIt() {
        val sink = Sink(listOf("Luigi"))
        val w = KeywordWatch(sink, run = 42L)
        w.onSnapshot(snap(2, 1), captureOver = false)
        w.onSnapshot(snap(3, 2), captureOver = false)   // line 1 settles
        w.onSnapshot(snap(3, 2), captureOver = false)   // the same snapshot again: nothing new
        w.close()
        assertEquals(listOf("begin 42", "alert 42 1", "end 42"), sink.log)
    }

    @Test fun nothingAlertsOnceTheCaptureIsOver() {
        val sink = Sink(listOf("Luigi", "budget"))
        val w = KeywordWatch(sink, run = 1L)
        w.onSnapshot(snap(3, 2), captureOver = false)   // line 1: Luigi + budget
        // The engine drains, then sends its final re-attribution with every line stable.
        w.onSnapshot(snap(4, 3), captureOver = true)
        w.onSnapshot(snap(4, 4), captureOver = true)
        assertEquals(listOf(1), sink.hits.map { it.index })
    }

    @Test fun aSettingsEditAppliesFromTheNextSettledLine() {
        val sink = Sink(emptyList())
        val w = KeywordWatch(sink, run = 1L)
        w.onSnapshot(snap(3, 2), captureOver = false)   // lines 0-1 settle with nothing watched
        sink.words = listOf("budget")                    // the user adds a word mid-recording
        w.onSnapshot(snap(4, 3), captureOver = false)   // line 2 settles
        sink.words = emptyList()                         // and clears the list again
        w.onSnapshot(snap(4, 4), captureOver = false)
        assertEquals(listOf(2), sink.hits.map { it.index })
    }

    @Test fun anErrorStopsTheWatchNotTheRecording() {
        val sink = Sink(listOf("Luigi")).apply { throwOnAlert = true }
        val w = KeywordWatch(sink, run = 1L)
        w.onSnapshot(snap(3, 2), captureOver = false)   // must not throw into the pipeline
        sink.throwOnAlert = false
        w.onSnapshot(snap(4, 4), captureOver = false)   // stopped for this recording
        w.close()
        assertTrue(sink.hits.isEmpty())
        assertEquals(listOf("begin 1", "failed", "end 1"), sink.log)
    }
}
