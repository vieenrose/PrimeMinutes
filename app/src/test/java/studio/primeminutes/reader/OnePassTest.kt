package studio.primeminutes.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.events.TranscriptEvent.Utterance
import studio.primeminutes.core.events.TranscriptEvent.UtteranceSnapshot
import studio.primeminutes.core.models.ChatTemplate
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.models.SamplerProfile
import studio.primeminutes.core.reader.Line
import studio.primeminutes.core.reader.OnePass
import studio.primeminutes.core.reader.OnePassLane
import studio.primeminutes.core.reader.ReaderLlm
import java.util.concurrent.Executors

/** The one-pass lane (v6): watermark, speaker-change parts, append-only prefill, merge6, post-processing. */
@RunWith(RobolectricTestRunner::class)
class OnePassTest {
    private fun u(i: Int, start: Double, end: Double, spk: Int, text: String = "第${i}句話") = Utterance(i, text, start, end, spk)

    @Test fun watermarkOnlyMovesForwardAndWaitsForStableAgedUtterances() {
        val w = OnePass.Watermark(provisionalSec = 10.0)
        val a = listOf(u(0, 0.0, 4.0, 0), u(1, 4.0, 9.0, 1), u(2, 9.0, 15.0, 0), u(3, 15.0, 22.0, 1))
        // stable = 3, but utterance 2 ends within 10 s of the live edge (22 s): only 0 and 1 are final.
        assertEquals(listOf(0, 1), w.advance(UtteranceSnapshot(a, stable = 3)).map { it.index })
        // A later snapshot revising the provisional ones (speaker of 2 changed): taken lines stay taken.
        val b = listOf(u(0, 0.0, 4.0, 0), u(1, 4.0, 9.0, 1), u(2, 9.0, 15.0, 1), u(3, 15.0, 22.0, 1), u(4, 22.0, 40.0, 0))
        assertEquals(listOf(2, 3), w.advance(UtteranceSnapshot(b, stable = 4)).map { it.index })
        // A snapshot with a lower stable index never moves the watermark back.
        assertEquals(emptyList<Int>(), w.advance(UtteranceSnapshot(b, stable = 2)).map { it.index })
        assertEquals(4, w.taken)
        // Stop: only what starts after the watermark is flushed.
        assertEquals(listOf(4), w.flush(b).map { it.index })
    }

    private fun line(s: Int, spk: String) = Line(s, spk, "x")

    @Test fun partsEndAtTheLastSpeakerChangeThatFits() {
        val lines = listOf(line(0, "S1"), line(1, "S1"), line(2, "S2"), line(3, "S2"), line(4, "S1"), line(5, "S1"), line(6, "S1"))
        val sizes = List(lines.size) { 10 }
        // 50 tokens: lines 0..4 fit, the cut is at the last speaker change inside (line 4, S1 starts).
        assertEquals(listOf(0..3, 4..6), OnePass.planParts(lines, sizes, 50))
        // A monologue longer than a part is cut inside it.
        val mono = List(7) { line(it, "S1") }
        assertEquals(listOf(0..2, 3..5, 6..6), OnePass.planParts(mono, List(7) { 10 }, 30))
        // Everything fits: one part.
        assertEquals(listOf(0..6), OnePass.planParts(lines, sizes, 1000))
    }

    @Test fun merge6MergesAdjacentShortestAndKeepsSentences() {
        val text = (1..8).joinToString("\n\n") { k -> "## 主題$k\n" + "句子$k。".repeat(if (k == 4 || k == 5) 1 else 5) }
        val out = OnePass.merge("計畫：八個主題\n\n$text", 6)
        val (pre, secs) = OnePass.sections(out)
        assertEquals("計畫：八個主題", pre)
        assertEquals(6, secs.size)
        // 4+5 (shortest pair) merged first, then the shortest adjacent pair of what is left.
        assertTrue(secs.any { "主題4、主題5" in it.heading })
        // every sentence still there, in order
        val all = secs.joinToString("") { it.body }.replace("\n", "")
        assertEquals((1..8).joinToString("") { k -> "句子$k。".repeat(if (k == 4 || k == 5) 1 else 5) }, all)
        // six or fewer: unchanged
        val six = (1..6).joinToString("\n\n") { "## T$it\n句。" }
        assertEquals(six, OnePass.merge(six, 6))
    }

    @Test fun partCleanupCutsMetaRepairsTimesAndStripsLists() {
        val raw = "## 預算\n- 預算定為三萬 [1:02]。\n1. 下週再議 [9:59]。\n（注：以上摘要僅根據逐字稿）\n多餘<turn|>"
        val meta = LlmRegistry.byId(LlmRegistry.PRIME6_ID).card.onePass!!.metaCut
        val out = OnePass.cleanPart(raw, listOf("1:02", "2:00"), "<turn|>", meta, stripLists = true)
        assertEquals("## 預算\n預算定為三萬 [1:02]。\n下週再議。", out)
    }

    /** A fake model: a token per character; records prefill calls and generation prompts. */
    private class Llm(private val replies: (Int) -> String) : ReaderLlm {
        override val template: ChatTemplate = ModelCard.DEFAULT.template
        val seq = StringBuilder()
        val appends = ArrayList<String>()
        val prompts = ArrayList<String>()
        val minChars = ArrayList<Int>()
        var resets = 0
        private val pending = HashMap<Int, String>()
        private var nextId = 0
        override fun tokenize(text: String, special: Boolean): IntArray {
            // Remember the text behind each token array so append can rebuild the prompt.
            val id = nextId++; pending[id] = text
            return IntArray(text.length).also { if (it.isNotEmpty()) it[0] = -id - 1 }
        }
        private fun text(t: IntArray): String {
            val sb = StringBuilder(); var i = 0
            while (i < t.size) { val s = pending.getValue(-t[i] - 1); sb.append(s); i += s.length }
            return sb.toString()
        }
        override fun append(tokens: IntArray): Int { val t = text(tokens); appends += t; seq.append(t); return seq.length }
        override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String {
            prompts += seq.toString(); return replies(prompts.size) + stop
        }
        override fun generateWith(maxTokens: Int, stop: String, sampler: SamplerProfile, minChars: Int, onToken: (String) -> Unit): String {
            this.minChars += minChars; return generateContinue(maxTokens, stop, sampler.temp, onToken)
        }
        override fun seqLength(): Int = seq.length
        override fun reset() { seq.clear() }
        override fun resetCache() { resets++; seq.clear() }
    }

    private fun card(partTokens: Int): ModelCard {
        val c = LlmRegistry.byId(LlmRegistry.PRIME6_ID).card
        return c.copy(onePass = c.onePass!!.copy(prompt = "讀:\n{transcript}\n寫", partTokens = partTokens, maxTokens = 100))
    }

    @Test fun liveFeedIsAppendOnlyAndPartsMatchThePlanner() = runBlocking {
        // 12 utterances, speakers change every 3; each rendered line is 18 characters (= tokens here).
        val utts = (0 until 12).map { i -> u(i, i * 10.0, i * 10.0 + 9, (i / 3) % 2, "第%02d句".format(i)) }
        val llm = Llm { k -> "## 第${k}部分\n內容 [${k - 1}:00]。" }
        val lane = OnePassLane(llm, card(partTokens = 100), 32768, {}, provisionalSec = 0.0, executor = Executors.newSingleThreadExecutor())
        lane.start()
        // Live snapshots growing one utterance at a time, each one stable up to the previous.
        for (n in 1..12) lane.feed(UtteranceSnapshot(utts.take(n), stable = n - 1))
        val res = lane.finish(utts, withTitle = true)
        lane.close()
        val lines = utts.map { studio.primeminutes.core.reader.ReaderLane.toLine(it)!! }
        val want = OnePass.planParts(lines, lines.map { it.render().length + 1 }, 100)
        assertEquals(want.map { r -> lines.slice(r) }, lane.partLines)
        assertTrue(lane.partLines.size >= 2)
        // Every part ends at a speaker change (none here is a monologue longer than a part).
        lane.partLines.dropLast(1).forEachIndexed { k, p -> assertTrue(p.last().speaker != lane.partLines[k + 1].first().speaker) }
        // Each part prompt: head, its lines in order, tail — the cache only ever grew within a part.
        val parts = lane.partLines.size
        llm.prompts.take(parts).forEachIndexed { k, p ->
            assertEquals("<bos><|turn>user\n讀:\n" + lane.partLines[k].joinToString("") { it.render() + "\n" } + "\n寫<turn|>\n<|turn>model\n", p)
        }
        assertEquals(parts, res.parts)
        assertEquals(parts + 1, llm.prompts.size)                      // + one title call
        assertTrue(llm.minChars.all { it in 1..1500 })                    // min length: 7 % of each part
        assertTrue(res.minutes!!.startsWith("## 第1部分"))
        assertTrue(res.title!!.isNotBlank())
    }

    @Test fun batchModeIsTheSamePath() = runBlocking {
        val utts = (0 until 9).map { i -> u(i, i * 10.0, i * 10.0 + 9, i % 2) }
        val llm = Llm { k -> "## 主題$k\n說了第${k}件事 [0:00]。" }
        val lane = OnePassLane(llm, card(partTokens = 0), 32768, {}, executor = Executors.newSingleThreadExecutor())
        lane.start()
        lane.feedAll(utts)
        val res = lane.finish(utts, withTitle = false)
        lane.close()
        assertEquals(1, res.parts)                                         // 32k: one part
        assertEquals(9, lane.partLines.single().size)
        assertEquals("## 主題1\n說了第1件事 [0:00]。", res.minutes)
        assertEquals(null, res.title)
    }
}
