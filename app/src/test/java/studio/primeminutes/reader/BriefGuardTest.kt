package studio.primeminutes.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.models.ChatTemplate
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.models.SamplerProfile
import studio.primeminutes.core.reader.BriefGuard
import studio.primeminutes.core.reader.BriefWriter
import studio.primeminutes.core.reader.GenerationGuard
import studio.primeminutes.core.reader.ReaderLlm

class BriefGuardTest {
    private val g = BriefGuard(ModelCard.BriefGuardCard())

    private fun text(n: Int, end: String = "。") = "會".repeat(n - end.length) + end

    @Test fun noBoostBeforeTheRampOrMidSentence() {
        assertEquals(0f, g.step(text(300)).eosBoost)
        assertEquals(0f, g.step(text(445)).eosBoost)
        assertEquals(0f, g.step("會".repeat(470)).eosBoost)            // mid-sentence
        assertFalse(g.step(text(470)).stop)
    }

    @Test fun rampIsLinearFromStartToEndAfterASentenceEnd() {
        assertEquals(1.5f, g.step(text(446)).eosBoost, 1e-4f)
        assertEquals(24f, g.step(text(488)).eosBoost, 1e-4f)
        assertEquals(24f, g.step(text(495)).eosBoost, 1e-4f)         // held past ramp_end
        assertEquals(1.5f + 22.5f * 21 / 42, g.step(text(467)).eosBoost, 1e-3f)
        // A sentence end followed by its anchor still counts.
        assertTrue(g.step(text(460) + "[12:34]").eosBoost > 1.5f)
        assertTrue(g.atSentenceEnd("好。 [1:02:03] "))
    }

    @Test fun hardCapAndTimestampCapStop() {
        assertTrue(g.step(text(500)).stop)
        val seven = (1..7).joinToString("") { "事項$it。[0$it:00]" }
        assertTrue(g.step(seven).stop)
        assertFalse(g.step((1..6).joinToString("") { "事項$it。[0$it:00]" }).stop)
    }

    @Test fun finishCutsToCapsAndASentenceEnd() {
        val seven = (1..7).joinToString("") { "事項$it。[0$it:00]" }
        assertEquals((1..6).joinToString("") { "事項$it。[0$it:00]" }, g.finish(seven))
        val long = text(490) + "還沒寫完的句子還沒寫完的句子"
        val f = g.finish(long)
        assertTrue(f.length <= 500 && f.endsWith("。"))
        assertEquals("沒有句號的短文", g.finish("沒有句號的短文"))
    }

    /** A fake model whose reply is fixed; records what was prompted and whether the guard was used. */
    private class Llm(private val reply: String) : ReaderLlm {
        override val template: ChatTemplate = LlmRegistry.ALL.first().template
        val prompts = ArrayList<String>()
        val guarded = ArrayList<Boolean>()
        private val seq = StringBuilder()
        private val pending = HashMap<Int, String>()
        private var nextId = 0
        override fun tokenize(text: String, special: Boolean): IntArray {
            val id = nextId++; pending[id] = text
            return IntArray(text.length).also { if (it.isNotEmpty()) it[0] = -id - 1 }
        }
        override fun append(tokens: IntArray): Int {
            var i = 0
            while (i < tokens.size) { val s = pending.getValue(-tokens[i] - 1); seq.append(s); i += s.length }
            return seq.length
        }
        override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String {
            prompts += seq.toString(); guarded += false; return reply + stop
        }
        override fun generateWith(maxTokens: Int, stop: String, sampler: SamplerProfile, ban: Set<Int>, seed: Int, onToken: (String) -> Unit): String {
            prompts += seq.toString(); guarded += false; return reply + stop
        }
        override fun generateGuarded(maxTokens: Int, stop: String, sampler: SamplerProfile, guard: GenerationGuard, seed: Int, onToken: (String) -> Unit): String {
            prompts += seq.toString(); guarded += true; return guard.finish(reply)
        }
        override fun seqLength(): Int = seq.length
        override fun reset() { seq.clear() }
    }

    @Test fun briefUsesTheGuardTitleDoesNot() {
        val card = LlmRegistry.byId(LlmRegistry.PRIME8_ID).card
        val reply = (1..8).joinToString("") { "事項$it。[0$it:00]" }
        val llm = Llm(reply)
        val r = BriefWriter(llm, card, 32768).write("[0:01] S1: 開會\n[0:05] S2: 好", withTitle = true)
        assertEquals(listOf(false, true), llm.guarded)
        assertEquals(6, BriefGuard.TS.findAll(r.brief!!).count())
        // Both prompts: header first, the whole transcript, then their task suffix (shared prefix).
        llm.prompts.forEach { p -> assertTrue(p.contains(card.systemHeader!! + "[逐字稿]\n[0:01] S1: 開會\n[0:05] S2: 好\n[任務")) }
        assertTrue(llm.prompts[0].contains("全場會議標題"))
        assertTrue(llm.prompts[1].contains("精簡執行簡報500字"))
        assertEquals(card.title.clean(reply), r.title)
        assertEquals(19, r.title!!.length)   // cut before the 。 at the 20th character (item 243: no trailing separator)
    }

    @Test fun outlineTitleUnchangedForPrime6() {
        val card = LlmRegistry.byId(LlmRegistry.PRIME6_ID).card
        val llm = Llm("標題：預算與時程\n多餘")
        assertEquals("預算與時程", BriefWriter.titleCall(llm, card, 32768, null, "- 預算：定為三萬"))
        assertTrue(llm.prompts.single().contains("- 預算：定為三萬") && !llm.prompts.single().contains("系統模式"))
        assertNull(BriefWriter.titleCall(Llm("x"), card, 32768, "transcript only", ""))
    }
}
