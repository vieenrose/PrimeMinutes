package studio.primeminutes.reader

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.events.TranscriptEvent.Utterance
import studio.primeminutes.core.llm.CtlInfo
import studio.primeminutes.core.llm.DecodeControls
import studio.primeminutes.core.models.ChatTemplate
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.models.SamplerProfile
import studio.primeminutes.core.reader.GenerationGuard
import studio.primeminutes.core.reader.OnePassLane
import studio.primeminutes.core.reader.OptionC
import studio.primeminutes.core.reader.OptionCDecoder
import studio.primeminutes.core.reader.ReaderLlm
import studio.primeminutes.core.reader.ReaderProtocol
import studio.primeminutes.core.reader.RestartGuard
import java.util.concurrent.Executors

/**
 * The generation flow of SamplerProfile v2.1 (onepass_v2_1.py `RD_V2=1`): pass 1 with the `<eos>` mask, the v2.1 guard,
 * up to two continuation rounds from the (cut) reply, the natural finish; the lane's v2nocap post-processing.
 */
@RunWith(RobolectricTestRunner::class)
class OptionCDecoderTest {
    private class Call(val max: Int, val controls: DecodeControls?, val ban: Set<Int>, val seed: Int, val guarded: Boolean)

    /** Scripted replies: (text, ended on an end-of-turn id). The guarded call streams the text to the guard and stops when it asks. */
    private class Llm(replies: List<Pair<String, Boolean>>) : ReaderLlm {
        override val template: ChatTemplate = LlmRegistry.ALL.first().template
        private val queue = ArrayDeque(replies)
        val calls = ArrayList<Call>()
        val replaced = ArrayList<Pair<Int, String>>()
        var prompt = 0
        override var lastStop = true
        override val lastCtl: CtlInfo? = null
        override fun tokenize(text: String, special: Boolean): IntArray = IntArray(text.length) { text[it].code }
        override fun append(tokens: IntArray): Int { prompt += tokens.size; return prompt }
        override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String = "標題" + stop
        override fun generateControlled(maxTokens: Int, stop: String, sampler: SamplerProfile, controls: DecodeControls, ban: Set<Int>,
                                        guard: GenerationGuard?, seed: Int, onToken: (String) -> Unit): String {
            calls += Call(maxTokens, controls, ban, seed, guard != null)
            val (r, eos) = queue.removeFirstOrNull() ?: ("不該再呼叫" to true)
            var n = r.length; lastStop = eos
            if (guard != null) {
                n = 0
                while (n < r.length) { n++; if (guard.step(r.substring(0, n)).stop) { lastStop = false; break } }
            }
            val out = r.substring(0, n)
            return (if (guard != null) guard.finish(out) else out) + stop
        }
        override fun replaceReply(keep: Int, text: String) { replaced += keep to text }
        override fun seqLength(): Int = prompt
        override fun reset() { prompt = 0 }
    }

    private val rc2: ModelCard by lazy {
        ModelCard.parse(checkNotNull(javaClass.getResourceAsStream("/model_cards/prime6-v2-rc2.json")).use { it.readBytes().toString(Charsets.UTF_8) })
    }
    private val part = (0 until 12).joinToString("\n") { "[0:${"%02d".format(it * 5)}] S1: 這是一句相當長的發言內容第${it}句" }
    private val known = (0 until 12).map { "0:${"%02d".format(it * 5)}" }
    private val minP = OptionC.minProse(OptionC.cjkChars(part))

    private val pool = "預算編列審查通過修正草案委員會議決定執行單位辦理期限報告說明意見協商處理結果公布實施項目內容調整計畫財政部門經費補助地方政府規定條文適用範圍申請核准登記管理監督檢討改善成效評估資料提供答覆質詢發言順序"

    /** [n] one-sentence lines, each from its own run of the pool (no replayed 8-gram, no shared opening) and one anchor. */
    private fun filler(n: Int, tag: String = ""): String {
        var x = 7 + tag.sumOf { it.code } * 31
        return (0 until n).joinToString("\n") {
            val sb = StringBuilder()
            repeat(18) { x = (x * 1103515245 + 12345) and 0x7fffffff; sb.append(pool[(x shr 8) % pool.length]) }
            "$sb [0:${"%02d".format((it % 5) * 5)}]。"
        }
    }
    private val plan = "# 計畫：甲（0:00–0:30）；乙（0:30–1:00）\n\n"

    private fun decoder(llm: Llm, postHoc: Boolean = false) = OptionCDecoder(llm, rc2, rc2.onePass!!, postHoc)

    @Test fun minProseFollowsTheTranscript() {
        assertEquals(851, minP)    // 12 short lines of Chinese: the floor
    }

    /** Reaches the minimum in one reply: one call, no extension, the text as generated. */
    @Test fun noExtensionWhenLongEnough() {
        val reply = plan + "## 甲\n\n" + filler(45, "甲") + "\n\n## 乙\n\n" + filler(12, "乙")
        assertTrue(OptionC.bodyChars(reply) >= minP)
        val llm = Llm(listOf(reply to true))
        val d = decoder(llm)
        val raw = d.decode(part, known, {})
        assertEquals(reply, raw)
        assertEquals(1, llm.calls.size)
        assertEquals(minP, llm.calls[0].controls!!.minProseChars)
        assertEquals(3000, llm.calls[0].max)
        assertTrue(llm.calls[0].guarded)
        assertNull(d.info!!.cut)
    }

    /** A reply cut by the guard below the minimum is continued from the CUT text (replaceReply), mask = missing characters. */
    @Test fun cutBelowMinimumIsContinuedFromTheCutText() {
        val good = plan + "## 甲\n\n" + filler(12, "甲") + "\n"
        val loop = "委員重複說明預算編列的細節內容 [0:10]。".repeat(6)
        val reply = good + loop + "\n"                                           // 5th sentence on one anchor: sent_replay
        val ext = "\n補充" + filler(45, "補")
        val llm = Llm(listOf(reply to false, ext to true))
        val d = decoder(llm)
        val raw = d.decode(part, known, {})
        val cut = RestartGuard.cutV21(reply)
        assertEquals("sent_replay", cut.reason)
        assertEquals(1, llm.replaced.size)
        assertEquals(cut.text, llm.replaced[0].second)                           // the cut text, not the generated one
        assertEquals(0, llm.replaced[0].first)                                   // the fake's prompt length
        val rem = minP - OptionC.bodyChars(cut.text)
        assertTrue(rem > 0)
        assertEquals(rem, llm.calls[1].controls!!.minProseChars)
        assertEquals(maxOf(96, (1.6 * rem).toInt() + 96), llm.calls[1].max)
        assertEquals(emptySet<Int>(), llm.calls[1].ban)                          // no 待辦 / late citation yet: `##` allowed
        assertEquals(1 + 1000 * 0 + 1, llm.calls[1].seed - rc2.sampler.seed + 1) // seed0 + 1000 * round + 1
        assertTrue(raw.startsWith(cut.text) && raw.endsWith(ext.trimEnd()))
        assertEquals("pass1:sent_replay", d.info!!.pass1Cut)
        assertEquals(1, d.info!!.rounds.size)
    }

    /** Gate A (ivod_17061): every round starts from the reply's TEXT re-tokenized, even when no cut changed it — the
     *  reference's server tokenizes the rendered prompt, and generated tokens can tokenize differently. */
    @Test fun everyRoundStartsFromTheRetokenizedText() {
        val short = plan + "## 甲\n\n" + filler(3, "甲")
        val ext1 = "\n" + filler(4, "補一")
        val ext2 = "\n" + filler(45, "補二")
        val llm = Llm(listOf(short to true, ext1 to true, ext2 to true))
        val raw = decoder(llm, postHoc = true).decode(part, known, {})
        assertEquals(listOf(0 to short, 0 to short + ext1), llm.replaced)        // before round 0 and round 1, unchanged text included
        assertEquals(short + ext1 + ext2, raw)
    }

    /** `##` is banned in a round once 待辦 exists or the reply cites a time past 82 % of the part. */
    @Test fun sectionBanFromLateCitationOrTodo() {
        val late = plan + "## 甲\n\n" + filler(3, "甲") + "晚期內容 [0:51]。"       // part ends at 0:55: 51 >= 0.82 * 55
        val llm = Llm(listOf(late to true, ("\n" + filler(30, "補")) to true))
        decoder(llm).decode(part, known, {})
        assertEquals(setOf(1408, 11722), llm.calls[1].ban)
        val early = plan + "## 甲\n\n" + filler(3, "甲")
        val llm2 = Llm(listOf(early to true, ("\n" + filler(30, "補")) to true))
        decoder(llm2).decode(part, known, {})
        assertEquals(emptySet<Int>(), llm2.calls[1].ban)
    }

    /** The meta guard ends the rounds (the card's regex read `re.M`: a self-note on a later line is caught). */
    @Test fun metaGuardEndsTheRounds() {
        val short = plan + "## 甲\n\n" + filler(3, "甲")
        val llm = Llm(listOf(short to true, ("\n補一句內容 [0:10]。\n\n\n備註：字數已達要求") to true))
        val d = decoder(llm)
        val raw = d.decode(part, known, {})
        assertEquals(2, llm.calls.size)
        assertTrue(d.info!!.metaCut)
        assertTrue(raw.endsWith("補一句內容 [0:10]。"))
        assertFalse(raw.contains("備註"))
    }

    /** Gate A online golden vector (moneyshow_20260616__p0): the reference's round 0 replays facts and then writes meta lines;
     *  the meta guard runs first and keeps the text up to them, the restart guard never stops it. Online (production) and
     *  post-hoc must both give the reference's reply: rounds are never guarded online. */
    @Test fun roundsRunTheMetaGuardBeforeTheRestartGuard() {
        val v = JSONObject(checkNotNull(javaClass.getResourceAsStream("/restart_guard/moneyshow_20260616_p0_online.json")).use { it.readBytes().toString(Charsets.UTF_8) })
        val tx = v.getString("transcript")
        val kn = tx.lines().mapNotNull(ReaderProtocol::parseLine).map { ReaderProtocol.formatTs(it.startS) }.toSet()
        assertEquals(v.getInt("min_prose"), OptionC.minProse(OptionC.cjkChars(tx)))
        // postHoc=true reproduces the reference server 0-diff (meta guard runs before restart guard on rounds).
        run {
            val llm = Llm(listOf(v.getString("pass1") to true, v.getString("round0") to true))
            val d = decoder(llm, postHoc = true)
            val raw = d.decode(tx, kn, {})
            assertEquals("postHoc=true", v.getString("raw"), raw)
            assertEquals(listOf(false, false), llm.calls.map { it.guarded })
            assertEquals(v.getInt("rem"), llm.calls[1].controls!!.minProseChars)
            assertTrue(d.info!!.metaCut)
            assertEquals("pass1:sent_replay", d.info!!.cut)
        }
        // postHoc=false (production, item 245): tsRollback stops the [21:40] -> [1:20] restart in pass 1 and skips the looping round.
        run {
            val llm = Llm(listOf(v.getString("pass1") to true, v.getString("round0") to true))
            val d = decoder(llm, postHoc = false)
            val raw = d.decode(tx, kn, {})
            assertEquals(1, llm.calls.size)
            assertEquals(listOf(true), llm.calls.map { it.guarded })
            assertEquals("pass1:ts_rollback", d.info!!.cut)
            assertTrue(raw.endsWith("[21:40]。"))
        }
    }

    /** At most two rounds; a reply that stopped, was extended and ran out of tokens gets the 300-token natural finish. */
    @Test fun twoRoundsThenNaturalFinish() {
        val short = plan + "## 甲\n\n" + filler(3, "甲")
        val llm = Llm(listOf(short to true, ("\n" + filler(2, "一")) to false, ("\n" + filler(2, "二")) to false, ("\n結尾。") to true))
        val d = decoder(llm)
        val raw = d.decode(part, known, {})
        assertEquals(4, llm.calls.size)
        assertEquals(300, llm.calls[3].max)
        assertEquals(0, llm.calls[3].controls!!.minProseChars)                   // no mask in the natural finish
        assertEquals(listOf(2, 1002, 0, 7).map { it + 0 }.drop(0).size, 4)
        assertEquals(rc2.sampler.seed + 7, llm.calls[3].seed)
        assertTrue(raw.endsWith("結尾。"))
        assertTrue(d.info!!.naturalFinish)
        assertEquals("stop", d.info!!.fin)
    }

    /** A pass that ran to the token budget is neither extended nor finished. */
    @Test fun lengthIsKept() {
        val long = plan + "## 甲\n\n" + filler(3, "甲")
        val llm = Llm(listOf(long to false))
        val d = decoder(llm, postHoc = true)
        val raw = d.decode(part, known, {})
        assertEquals(long, raw)
        assertEquals(1, llm.calls.size)
        assertFalse(llm.calls[0].guarded)
        assertEquals("length", d.info!!.fin)
    }

    /** Online and post-hoc guard end on the same text. */
    @Test fun onlineEqualsPostHoc() {
        val good = plan + "## 甲\n\n" + filler(14, "甲")
        val reply = good + "\n" + "委員重複說明預算編列的細節內容 [0:10]。".repeat(6) + "\n\n## 乙\n\n另外" + filler(4, "乙")
        val tail = "\n" + filler(25, "補")
        val on = decoder(Llm(listOf(reply to false, tail to true))).also { it.decode(part, known, {}) }
        val off = decoder(Llm(listOf(reply to true, tail to true)), postHoc = true).also { it.decode(part, known, {}) }
        assertEquals(off.info!!.rounds.size, on.info!!.rounds.size)
        assertEquals(off.info!!.pass1Cut, on.info!!.pass1Cut)
    }

    /** The lane under a v2.1 card: v2nocap post-processing (no timestamp repair, lists flattened) and the same minutes. */
    @Test fun laneWithV21Card() = runBlocking {
        val utts = (0 until 12).map { Utterance(it, "這是一句相當長的發言內容第${it}句", it * 5.0, it * 5.0 + 4, 0) }
        val reply = plan + "## 甲\n\n" + filler(45, "甲") + "\n\n## 乙\n\n" + filler(12, "乙") + "\n\n## 決定\n\n- 通過甲案 [0:05]\n- 無\n\n## 待辦\n\n- 無\n"
        val llm = Llm(listOf(reply to true))
        val c = rc2.copy(onePass = rc2.onePass!!.copy(prompt = "讀:\n{transcript}\n寫", feedSliceTokens = 1))
        val lane = OnePassLane(llm, c, 32768, {}, executor = Executors.newSingleThreadExecutor())
        lane.start(); lane.feedAll(utts)
        val res = lane.finish(utts, withTitle = false)
        lane.close()
        val m = res.minutes!!
        assertTrue(m.startsWith("## 甲\n"))
        assertTrue(m.contains("通過甲案 [0:05]。"))                                 // the list flattened to prose
        assertFalse(m.contains("- "))
        assertTrue(m.contains("## 決定"))
        assertFalse(m.contains("## 待辦"))                                          // an empty list section is dropped
        assertEquals(1, lane.optionCInfo.size)
        assertEquals(listOf<String?>(null), lane.restartCuts)
    }
}
