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
        val text = (1..8).joinToString("\n\n") { k -> "## 主題$k\n\n" + "句子$k [1:0$k]。".repeat(if (k == 4 || k == 5) 1 else 5) }
        val out = OnePass.merge(text, 6)
        val (_, secs) = OnePass.sections(out)
        assertEquals(6, secs.size)
        // 4+5 (shortest pair, anchors and spaces not counted) merged first, titled A；B
        assertTrue(secs.any { "主題4；主題5" in it.heading })
        val all = secs.joinToString("") { it.body }.replace("\n", "")
        assertEquals((1..8).joinToString("") { k -> "句子$k [1:0$k]。".repeat(if (k == 4 || k == 5) 1 else 5) }, all)
        val six = (1..6).joinToString("\n\n") { "## T$it\n\n句。" }
        assertEquals(six, OnePass.merge(six, 6))
    }

    @Test fun planBodyCharsMetaGuardAndTitleOutline() {
        val raw = "# 計畫：預算（0:10–1:00）；人事（2:00–3:00）\n\n## 預算\n\n預算定為三萬 [0:10]。下週再議。\n\n## 人事\n\n小王加入 [2:00]。"
        val (plan, body) = OnePass.splitPlan(raw)
        assertEquals("# 計畫：預算（0:10–1:00）；人事（2:00–3:00）", plan)
        assertEquals(2, OnePass.planItems(raw)); assertEquals(2, OnePass.sectionCount(raw))
        assertEquals(body.replace(" [0:10]", "").replace(" [2:00]", "").length, OnePass.bodyChars(raw))
        assertEquals("- 預算：預算定為三萬\n- 人事：小王加入", OnePass.titleOutline(body))
        // meta guard on appended text: cut at the last newline before the match, nothing when there is none
        assertEquals("又說了一句 [0:30]。" to true, OnePass.metaGuard("又說了一句 [0:30]。\n（備註：字數 1500）", Regex("備註|字數")))
        assertEquals("" to true, OnePass.metaGuard("以上符合要求", Regex("符合要求")))
        assertEquals("正文" to false, OnePass.metaGuard("正文", Regex("備註")))
        assertEquals("會議重點與後續安排", OnePass.titleOf("會議重點與後續安排\n多的"))
        assertEquals(null, OnePass.titleOf("「短"))
    }

    @Test fun partCleanupDropsPlanRepairsTimesAndStripsLists() {
        val raw = "# 計畫：預算（1:02–9:59）\n\n## 預算\n\n- 預算定為三萬 [1:02]。\n1. 下週再議 [9:59]。<turn|>多餘"
        val (plan, out) = OnePass.cleanPart(raw, listOf("1:02", "2:00"), "<turn|>", 6, "；", stripLists = true)
        assertEquals("# 計畫：預算（1:02–9:59）", plan)
        assertEquals("## 預算\n\n預算定為三萬 [1:02]。\n下週再議。", out)
    }

    /** A fake model: a token per character; records prefill calls and generation prompts. */
    private class Llm(private val replies: (Int) -> String) : ReaderLlm {
        override val template: ChatTemplate = ModelCard.DEFAULT.template
        val seq = StringBuilder()
        val appends = ArrayList<String>()
        val prompts = ArrayList<String>()
        val bans = ArrayList<Set<Int>>()
        var stops = ArrayDeque<Boolean>()
        override var lastStop = true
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
        override fun generateWith(maxTokens: Int, stop: String, sampler: SamplerProfile, ban: Set<Int>, seed: Int, onToken: (String) -> Unit): String {
            bans += ban; lastStop = stops.removeFirstOrNull() ?: true
            prompts += seq.toString(); val r = replies(prompts.size); seq.append(r); return r + stop
        }
        override fun seqLength(): Int = seq.length
        override fun reset() { seq.clear() }
        override fun resetCache() { resets++; seq.clear() }
    }

    private fun card(partTokens: Int): ModelCard {
        val c = LlmRegistry.byId(LlmRegistry.PRIME6_ID).card
        return c.copy(onePass = c.onePass!!.copy(prompt = "讀:\n{transcript}\n寫", partTokens = partTokens, maxTokens = 100, feedSliceTokens = 1))   // per-turn appends: these tests check turn boundaries
    }

    @Test fun liveFeedIsAppendOnlyAndPartsMatchThePlanner() = runBlocking {
        // 12 utterances, speakers change every 3; each rendered line is 18 characters (= tokens here).
        val utts = (0 until 12).map { i -> u(i, i * 10.0, i * 10.0 + 9, (i / 3) % 2, "第%02d句".format(i)) }
        val llm = Llm { k -> "## 第${k}部分\n\n" + "內容寫得夠長 [${k - 1}:00]。".repeat(30) }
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
        assertTrue(llm.bans.all { it.isEmpty() })                       // stopped replies long enough: no rounds
        assertTrue(res.minutes!!.startsWith("## 第1部分"))
        assertTrue(llm.prompts.last().contains("- 第1部分：內容寫得夠長"))   // the title reads the outline
        assertEquals(null, res.title)                                    // "## …" breaks the title grammar: no title
    }

    @Test fun batchModeIsTheSamePath() = runBlocking {
        val utts = (0 until 9).map { i -> u(i, i * 10.0, i * 10.0 + 9, i % 2) }
        val llm = Llm { k -> "## 主題$k\n\n說了第${k}件事 [0:00]。" }
        val lane = OnePassLane(llm, card(partTokens = 0), 32768, {}, executor = Executors.newSingleThreadExecutor())
        lane.start()
        lane.feedAll(utts)
        val res = lane.finish(utts, withTitle = false)
        lane.close()
        assertEquals(1, res.parts)                                         // 32k: one part
        assertEquals(9, lane.partLines.single().size)
        // 9 short lines: min length 7 % of ~150 chars = 10, already reached
        assertEquals("## 主題1\n\n說了第1件事 [0:00]。", res.minutes)
        assertEquals(null, res.title)
    }

    /** ML07G: a reply that stops short is continued with <turn|>/<eos> banned, then without; ## banned once
     *  every plan item has its section; the meta guard ends it. */
    @Test fun minLengthRoundsBanEndThenSectionsAndStopOnMeta() = runBlocking {
        val utts = (0 until 40).map { i -> u(i, i * 10.0, i * 10.0 + 9, i % 2, "這是一句相當長的發言內容第${i}句".repeat(3)) }
        val replies = ArrayDeque(listOf(
            "# 計畫：甲（0:00–1:00）\n\n## 甲\n\n短 [0:00]。",          // stops far below the minimum
            "\n多寫一些內容 [0:10]。",                                      // round 1, banned
            "\n再補一句 [0:20]。\n（備註：字數已達要求）",                   // round 1, unbanned: meta guard cuts and ends
        ))
        val llm = Llm { replies.removeFirstOrNull() ?: "不該再呼叫" }
        val lane = OnePassLane(llm, card(partTokens = 0), 32768, {}, executor = Executors.newSingleThreadExecutor())
        lane.start(); lane.feedAll(utts)
        val res = lane.finish(utts, withTitle = false)
        lane.close()
        assertEquals(3, llm.bans.size)
        assertEquals(emptySet<Int>(), llm.bans[0])
        assertEquals(setOf(1, 106, 1408, 11722), llm.bans[1])   // 1 section = 1 plan item: ## banned too
        assertEquals(setOf(1408, 11722), llm.bans[2])
        assertEquals("## 甲\n\n短 [0:00]。\n多寫一些內容 [0:10]。\n再補一句 [0:20]。", res.minutes)
    }

    /** The exact bytes iOS `OnePassLane` feeds: `<bos><|turn>user\n` + head ({len} from the meeting's duration,
     *  banker's rounding) + `[m:ss] Sx: text\n` per line (h:mm:ss past an hour) + tail ({len} from 0) +
     *  `<turn|>\n<|turn>model\n`; then the title prompt in its own fresh cache. */
    @Test fun promptAssemblyMatchesIos() = runBlocking {
        val utts = listOf(u(0, 0.4, 4.0, 0, "大家好"), u(1, 5.9, 9.0, 0, "開始吧"), u(2, 3723.2, 3725.0, 1, "好的"))
        val llm = Llm { "## 開場\n\n大家好 [0:00]。" }
        val c = card(partTokens = 0).let { it.copy(onePass = it.onePass!!.copy(prompt = "讀{len}:\n{transcript}\n寫{len}")) }
        val lane = OnePassLane(llm, c, 32768, {}, expectedSeconds = 1800, executor = Executors.newSingleThreadExecutor())
        lane.start(); lane.feedAll(utts)
        val res = lane.finish(utts, withTitle = true)
        lane.close()
        // 1800 s: 800 + 250 = 1050 -> 1000 (half to even); the tail's {len} is the meeting's start: same here.
        assertEquals("<bos><|turn>user\n讀900 至 1100:\n[0:00] S1: 大家好\n[0:05] S1: 開始吧\n[1:02:03] S2: 好的\n\n寫900 至 1100<turn|>\n<|turn>model\n",
            llm.prompts[0])
        // Head, then one append per speaker turn, then the tail: append-only.
        assertEquals(listOf("<bos><|turn>user\n讀900 至 1100:\n", "[0:00] S1: 大家好\n[0:05] S1: 開始吧\n", "[1:02:03] S2: 好的\n", "\n寫900 至 1100<turn|>\n<|turn>model\n"),
            llm.appends.take(4))
        assertEquals(c.title.prompt.replace("{outline}", "- 開場：大家好").replace("{notes}", "- 開場：大家好").let { "<bos><|turn>user\n$it<turn|>\n<|turn>model\n" },
            llm.prompts[1])
        assertEquals(1, res.parts)
    }

    /** A turn longer than `pending_max_tokens` is prefilled before its speaker changes (iOS). */
    @Test fun longTurnIsFlushedAtPendingMax() = runBlocking {
        val utts = (0 until 4).map { i -> u(i, i * 10.0, i * 10.0 + 9, 0, "第%02d句".format(i)) }   // 15 tokens each
        val llm = Llm { "## 甲\n\n內容 [0:00]。" }
        val c = card(partTokens = 0).let { it.copy(onePass = it.onePass!!.copy(pendingMaxTokens = 20)) }
        val lane = OnePassLane(llm, c, 32768, {}, executor = Executors.newSingleThreadExecutor())
        lane.start(); lane.feedAll(utts)
        lane.finish(utts, withTitle = false)
        lane.close()
        assertEquals(listOf("[0:00] S1: 第00句\n[0:10] S1: 第01句\n", "[0:20] S1: 第02句\n[0:30] S1: 第03句\n"), llm.appends.subList(1, 3))
    }

    /** Live prefill in slices (owner decision 2026-12-05, `feed_slice_tokens`): settled turns are held until a
     *  slice is full, so short turns never run the prefill graph one at a time; the rest goes in at the close. */
    @Test fun turnsArePrefilledInSlices() = runBlocking {
        val utts = (0 until 6).map { i -> u(i, i * 10.0, i * 10.0 + 9, i % 2, "第%02d句".format(i)) }   // a turn per line
        val llm = Llm { "## 甲\n\n內容 [0:00]。" }
        val c = card(partTokens = 0).let { it.copy(onePass = it.onePass!!.copy(feedSliceTokens = 30)) }
        val lane = OnePassLane(llm, c, 32768, {}, executor = Executors.newSingleThreadExecutor())
        lane.start(); lane.feedAll(utts)
        lane.finish(utts, withTitle = false)
        lane.close()
        val segs = llm.appends.drop(1).takeWhile { it.startsWith("[") }
        assertEquals((0 until 6).joinToString("") { i -> "[0:%02d] S%d: 第%02d句\n".format(i * 10, i % 2 + 1, i) }, segs.joinToString(""))
        assert(segs.size < 6) { segs }
    }
}
