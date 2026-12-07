package studio.primeminutes.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCardTest {
    @Test fun everyShippedModelHasACard() {
        LlmRegistry.OFFERED.forEach { assert(it.isOnePass && it.card.name.startsWith("prime6-")) { it.id } }
    }

    /** Static acceptance check: every shipped card's calls fit the context and its turns can end. */
    @Test fun callsFitTheContextAndTurnsCanStop() {
        LlmRegistry.OFFERED.forEach { spec ->
            val c = spec.card
            assert(c.title.maxTokens < spec.maxCtx && c.ask.answerTokens < spec.auxCtx && c.onePass!!.maxTokens < spec.maxCtx)
            assert(c.template.stopIds.isNotEmpty()) { "${spec.id}: no stop id, a turn would run to its token cap" }
        }
    }

    /** The title grammar `[^\n#\[\]「」"]{4,36}` from the card, the same on both Prime6 cards. */
    @Test fun titleGrammarFromTheCard() {
        val cards = LlmRegistry.OFFERED.map { it.card }
        cards.forEach { c ->
            assertEquals(c.name, 36, c.title.maxChars)
            assertEquals(c.name, 4, c.title.minChars)
            assertEquals(c.name, "\n#[]「」\"", c.title.excludeChars)
            assertEquals(c.name, 64, c.title.maxTokens)
        }
        assertEquals(1, cards.map { it.title.copy(label = null) to it.title.label?.pattern }.distinct().size)
    }

    @Test fun titleCleanCutsAndStrips() {
        val t = LlmRegistry.ALL.first().card.title
        assertEquals("會議重點與後續安排", t.clean("會議重點與後續安排\n多的"))
        assertEquals("尾牙節目與預算", t.clean("標題：尾牙「節目」與預算"))
        assertEquals("季度營收檢討", t.clean("# 季度營收[檢討]"))
        val long = "一二三四五六七八九十".repeat(6)
        assertEquals(36, t.clean(long)!!.length)
        assertNull(t.clean("「短」"))
        assertNull(t.clean("  \n "))
    }

    /** Both Prime6 cards ask the engine for the same number of SWA snapshots (the title fork). */
    @Test fun swaSnapshotsFromTheCard() {
        LlmRegistry.OFFERED.forEach { assertEquals(it.id, 4, it.card.onePass!!.swaSnapshots) }
        val base = """{"schema":1,"name":"t","mode":"one_pass",
            "template":{"bos":"<bos>","bos_id":2,"system":"S","user":"U","model":"M","end":"E","sep":"\n","stop_ids":[1]},
            "sampler":{"top_k":1,"top_p":1,"temp":0},
            "one_pass":{"prompt":"{transcript}","max_tokens":100,"swa_snapshots":99},
            "title":{"prompt":"{outline}","max_tokens":8},
            "ask":{"answer_tokens":10,"no_excerpts":"-","system":{"en":"x"}}}"""
        assertEquals(16, ModelCard.parse(base).onePass!!.swaSnapshots)
        assertEquals(0, ModelCard.parse(base.replace(",\"swa_snapshots\":99", "")).onePass!!.swaSnapshots)
        assertTrue(ModelCard.parse(base).title.excludeChars.contains('#'))
    }
}
