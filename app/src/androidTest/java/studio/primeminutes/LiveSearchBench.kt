package studio.primeminutes

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.people.PeopleStore
import studio.primeminutes.ui.LiveTranscriptSearch

/**
 * Cost of the capture screen's find bar (#54) on a ~3 h recording, with the real script fold: the
 * first search over the whole transcript, then each replace-all snapshot (new String objects for
 * every line, as the engine sends) while the provisional line grows and new lines arrive. The work
 * runs on the main thread, never on the transcription threads. Logs "LiveSearchBench: …".
 *   adb shell am instrument -w -e class studio.primeminutes.LiveSearchBench <runner>
 */
@RunWith(AndroidJUnit4::class)
class LiveSearchBench {
    @Test fun aLongRecordingCostsLittlePerSnapshot() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val fold = PeopleStore.fold(app)
        val rnd = java.util.Random(54)
        val words = listOf("我們", "討論", "預算", "进度", "會議", "然後", "這個", "那個", "项目", "客戶", "問題", "下週", "確認",
            "budget", "timeline", "OK", "，", "。")
        fun line() = buildString { repeat(10 + rnd.nextInt(40)) { append(words[rnd.nextInt(words.size)]) } }
        val settled = MutableList(2400) { line() }   // a live line every ~4.5 s for 3 h
        val search = LiveTranscriptSearch(fold)
        search.setQuery("预算", Int.MAX_VALUE)
        var t = System.nanoTime()
        val first = search.result(settled.map { String(it.toCharArray()) })
        val firstMs = (System.nanoTime() - t) / 1e6
        val snapshots = 400
        var tail = line()
        val ms = DoubleArray(snapshots)
        for (k in 0 until snapshots) {
            if (k % 8 == 7) { settled += tail; tail = line() } else tail += words[rnd.nextInt(words.size)]
            val snap = settled.map { String(it.toCharArray()) } + tail
            t = System.nanoTime()
            search.result(snap)
            ms[k] = (System.nanoTime() - t) / 1e6
        }
        ms.sort()
        Log.i("LiveSearchBench", "lines=${settled.size + 1} chars=${settled.sumOf { it.length }} matches=${first.count} " +
            "first search ${"%.1f".format(firstMs)} ms; per snapshot p50 ${"%.2f".format(ms[snapshots / 2])} " +
            "p95 ${"%.2f".format(ms[snapshots * 95 / 100])} max ${"%.2f".format(ms.last())} ms; lines folded ${search.folds}")
        // Only the provisional line and the new ones are folded again, never the whole transcript.
        assertEquals(2400 + snapshots, search.folds)
    }
}
