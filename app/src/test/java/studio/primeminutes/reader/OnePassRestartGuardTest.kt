package studio.primeminutes.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.events.TranscriptEvent.Utterance
import studio.primeminutes.core.models.ChatTemplate
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.models.SamplerProfile
import studio.primeminutes.core.reader.GenerationGuard
import studio.primeminutes.core.reader.OnePassLane
import studio.primeminutes.core.reader.ReaderLlm
import studio.primeminutes.core.reader.RestartGuard
import java.util.concurrent.Executors

/**
 * The one-pass lane with the card's restart guard (onepass_v6_guard.py `RD_RESTART_GUARD=v1`): a restart in the
 * first reply ends the part without extension; a restart in a min-length round ends the rounds; the meta guard still
 * goes first; with the guard off (every shipped card) nothing changes.
 */
@RunWith(RobolectricTestRunner::class)
class OnePassRestartGuardTest {
    private fun u(i: Int) = Utterance(i, "這是一句相當長的發言內容第${i}句".repeat(3), i * 10.0, i * 10.0 + 9, i % 2)
    private val utts = (0 until 40).map(::u)

    /** A fake model: scripted replies; with [stream], the guarded call feeds the guard character by character and stops
     *  when it asks (as MfaSession does per token), recording how much it generated. */
    private class Llm(replies: List<String>, private val stream: Boolean = false) : ReaderLlm {
        override val template: ChatTemplate = LlmRegistry.ALL.first().template
        private val queue = ArrayDeque(replies)
        val seq = StringBuilder()
        val bans = ArrayList<Set<Int>>()
        val temps = ArrayList<Float>()
        val generated = ArrayList<Int>()
        var guarded = 0
        override var lastStop = true
        override fun tokenize(text: String, special: Boolean): IntArray = IntArray(text.length) { text[it].code }
        override fun append(tokens: IntArray): Int { seq.append(String(CharArray(tokens.size) { tokens[it].toChar() })); return seq.length }
        override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String = "標題" + stop
        override fun generateWith(maxTokens: Int, stop: String, sampler: SamplerProfile, ban: Set<Int>, seed: Int, onToken: (String) -> Unit): String {
            bans += ban; temps += sampler.temp
            val r = queue.removeFirstOrNull() ?: "不該再呼叫"
            generated += r.length; lastStop = true; seq.append(r)
            return r + stop
        }
        override fun generateGuarded(maxTokens: Int, stop: String, sampler: SamplerProfile, guard: GenerationGuard, seed: Int, onToken: (String) -> Unit): String {
            guarded++
            if (!stream) return super.generateGuarded(maxTokens, stop, sampler, guard, seed, onToken)
            bans += emptySet<Int>(); temps += sampler.temp
            val r = queue.removeFirst()
            var n = 0
            while (n < r.length) { n++; if (guard.step(r.substring(0, n)).stop) break }
            generated += n; lastStop = n == r.length
            return guard.finish(r.substring(0, n))
        }
        override fun seqLength(): Int = seq.length
        override fun reset() { seq.clear() }
        override fun resetCache() { seq.clear() }
    }

    private fun card(guard: RestartGuard.Mode, temp: Float = 0f): ModelCard {
        val c = LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID).card
        return c.copy(sampler = c.sampler.copy(temp = temp),
            onePass = c.onePass!!.copy(prompt = "讀:\n{transcript}\n寫", maxTokens = 100, feedSliceTokens = 1, restartGuard = guard))
    }

    private fun run(llm: Llm, c: ModelCard): Pair<OnePassLane, OnePassLane.Result> = runBlocking {
        val lane = OnePassLane(llm, c, 32768, {}, executor = Executors.newSingleThreadExecutor())
        lane.start(); lane.feedAll(utts)
        val res = lane.finish(utts, withTitle = false)
        lane.close()
        lane to res
    }

    private val head = "# 計畫：甲（0:00–0:10）；乙（0:10–0:20）\n\n## 甲\n\n甲的內容 [0:00]。\n\n## 乙\n\n乙的內容 [0:10]。"

    /** A restart in the first reply: cut there, and the (short) part is not extended. */
    @Test fun firstReplyRestartIsCutAndNotExtended() {
        val llm = Llm(listOf("$head\n\n---\n\n## 甲\n\n又寫了一次甲 [0:00]。"))
        val (lane, res) = run(llm, card(RestartGuard.Mode.V1))
        assertEquals(1, llm.bans.size)                                          // no min-length round
        assertEquals("## 甲\n\n甲的內容 [0:00]。\n\n## 乙\n\n乙的內容 [0:10]。", res.minutes)
        assertEquals(listOf("pass1:divider"), lane.restartCuts)
        assertEquals(listOf(0f), llm.temps)                                     // T 0 reaches the call
    }

    /** Streaming as the engine does: the generation itself stops right after the restart line. */
    @Test fun firstReplyStopsGeneratingAtTheRestartLine() {
        val tail = "**會議摘要**\n\n" + "重新開始寫一份完整的摘要內容 [0:00]。".repeat(40)
        val reply = "$head\n\n$tail"
        val llm = Llm(listOf(reply), stream = true)
        val (lane, res) = run(llm, card(RestartGuard.Mode.V1))
        assertEquals(listOf(reply.indexOf("**會議摘要**\n") + "**會議摘要**\n".length), llm.generated)
        assertEquals("## 甲\n\n甲的內容 [0:00]。\n\n## 乙\n\n乙的內容 [0:10]。", res.minutes)
        assertEquals(listOf("pass1:bold_restart"), lane.restartCuts)
        assertEquals(1, llm.bans.size)
    }

    /** A restart in a min-length round: the reply is cut before it and the rounds end (no unbanned round after). */
    @Test fun extensionRoundRestartEndsTheRounds() {
        val llm = Llm(listOf(
            head,                                                                   // stops short: extended
            "\n補充一句新的內容 [0:20]。\n---\n## 甲\n重來一次 [0:00]。",            // round 1, banned: restart
        ))
        val (lane, res) = run(llm, card(RestartGuard.Mode.V1))
        assertEquals(2, llm.bans.size)
        assertEquals(setOf(1, 106, 1408, 11722), llm.bans[1])                      // EOS banned, ## banned (2 of 2 topics)
        assertEquals("## 甲\n\n甲的內容 [0:00]。\n\n## 乙\n\n乙的內容 [0:10]。\n補充一句新的內容 [0:20]。", res.minutes)
        assertEquals(listOf("ext:divider"), lane.restartCuts)
        assertEquals(listOf(0f, 0f), llm.temps)
    }

    /** onepass_v6_guard.py checks the meta guard first: a round with a restart line and then a self-note is meta-cut. */
    @Test fun metaGuardStillGoesFirst() {
        val llm = Llm(listOf(head, "\n補充一句 [0:20]。\n---\n重來 [0:00]。\n（備註：字數已達要求）"))
        val (lane, res) = run(llm, card(RestartGuard.Mode.V1))
        assertEquals(2, llm.bans.size)
        assertEquals(listOf<String?>(null), lane.restartCuts)
        assertTrue(res.minutes!!.endsWith("補充一句 [0:20]。\n---\n重來 [0:00]。"))
    }

    /** Guard off (every shipped card): the same restart reply is extended and kept as before. */
    @Test fun guardOffLeavesTheReplyAlone() {
        val replies = listOf("$head\n\n---\n\n## 甲\n\n又寫了一次甲 [0:00]。", "\n多寫一些 [0:20]。", "\n（備註：字數）")
        val off = Llm(replies)
        val (lane, res) = run(off, card(RestartGuard.Mode.NONE, temp = 0.7f))
        assertEquals(0, off.guarded)
        assertEquals(3, off.bans.size)                                              // pass 1 + a banned and an unbanned round
        assertTrue(res.minutes!!.contains("又寫了一次甲"))
        assertEquals(listOf<String?>(null), lane.restartCuts)
        assertEquals(listOf(0.7f, 0.7f, 0.7f), off.temps)
    }

    /** No restart in the reply: guard on gives exactly what guard off gives (same calls, same bans, same minutes). */
    @Test fun guardOnWithoutRestartIsIdentical() {
        val replies = listOf("# 計畫：甲（0:00–1:00）\n\n## 甲\n\n短 [0:00]。", "\n多寫一些內容 [0:10]。", "\n再補一句 [0:20]。\n（備註：字數已達要求）")
        val on = Llm(replies); val off = Llm(replies)
        val (_, a) = run(on, card(RestartGuard.Mode.V1))
        val (_, b) = run(off, card(RestartGuard.Mode.NONE))
        assertEquals(b.minutes, a.minutes)
        assertEquals(off.bans, on.bans)
        assertEquals(1, on.guarded); assertEquals(0, off.guarded)
    }
}
