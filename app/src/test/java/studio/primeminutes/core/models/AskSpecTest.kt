package studio.primeminutes.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ask runs on the Gemma meeting agent (owner decision 2026-12-06), on Prime6 only behind `askOnV6`. */
class AskSpecTest {
    private val gb = 1024L * 1024 * 1024
    private val e2b = LlmRegistry.E2B_MOBILE_ID
    private val e4b = LlmRegistry.E4B_MOBILE_V2_ID

    @Test fun gemmaByRamAndInstall() {
        for (choice in LlmRegistry.V6_IDS) {
            assertEquals(e2b, LlmRegistry.askSpec(choice, 4 * gb, false) { true }.id)
            assertEquals(e2b, LlmRegistry.askSpec(choice, 6 * gb, false) { true }.id)
            assertEquals(e4b, LlmRegistry.askSpec(choice, 8 * gb, false) { true }.id)
            assertEquals(e2b, LlmRegistry.askSpec(choice, 8 * gb, false) { it.id != e4b }.id)   // E4B not installed
            assertEquals(e2b, LlmRegistry.askSpec(choice, 8 * gb, false) { false }.id)
        }
    }

    @Test fun flagOnUsesTheSummarizer() {
        // RC2 is the only summarizer: an old Prime6 choice stands for it.
        assertEquals(LlmRegistry.RC2_ID, LlmRegistry.askSpec(LlmRegistry.PRIME6_ID, 8 * gb, true) { true }.id)
        assertEquals(LlmRegistry.RC2_ID, LlmRegistry.askSpec(LlmRegistry.PRIME6_2GB_ID, 8 * gb, true) { true }.id)
        assertEquals(LlmRegistry.DEFAULT_ID, LlmRegistry.askSpec(LlmRegistry.PRIME8_ID, 8 * gb, true) { true }.id)
    }

    @Test fun gemmaIsAskOnlyNeverASummarizer() {
        val ids = LlmRegistry.ASK_MODELS.map { it.id }
        assertEquals(listOf(e2b, e4b), ids)
        assertTrue(LlmRegistry.ALL.none { it.id in ids })
        for (ram in listOf(0L, 4 * gb, 8 * gb)) {
            assertFalse(LlmRegistry.pickable(ram).any { it.id in ids })
            for (id in ids) assertTrue(LlmRegistry.readerChoice(id, ram) in LlmRegistry.V6_IDS)
        }
        for (id in ids) {
            assertTrue(LlmRegistry.runnable(id) { true }.id in LlmRegistry.V6_IDS)
            assertEquals(id, LlmRegistry.anyById(id).id)
            assertEquals(ModelCard.Mode.READER, LlmRegistry.anyById(id).card.mode)
            assertEquals(4096, LlmRegistry.anyById(id).maxCtx)
        }
    }

    @Test fun gemmaCardsAreTheShippedOnes() {
        // Byte-identical to the cards before edc54a4e (Ask prompts unchanged).
        fun sha(n: String) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(ModelCard::class.java.getResourceAsStream("/model_cards/$n.json")!!.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("d970202156ea1e622ec370aabb939c10b6fa5464bd43dfc2bfe0d38190ce5cef", sha("gemma4-meeting-agent-zh"))
        assertEquals("13963868eb816992cb46503da055308435d767e49f38c5a291b2cfc402775051", sha("gemma4-meeting-agent-zh-v2"))
    }
}
