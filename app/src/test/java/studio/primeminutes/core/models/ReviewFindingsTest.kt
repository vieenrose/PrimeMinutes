package studio.primeminutes.core.models

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.ask.AskEngine
import studio.primeminutes.core.reader.BriefWriter
import studio.primeminutes.core.reader.OnePassLane
import studio.primeminutes.core.reader.ReaderLlm
import studio.primeminutes.core.events.TranscriptEvent
import java.io.File

/**
 * Targeted unit tests for PR #12 review findings:
 * - P1 #1: OnePassLane 512-token aligned feedSlice()
 * - P1 #2: BriefWriter reset() vs resetCache() for TRANSCRIPT title calls
 * - P2 #1: RETIRED_NAMES, ASK_MODELS lookup, and anyById
 * - P2 #2: AskEngine.card() pre-open fallback
 * - P2 #3: ModelManager.reuseSource() matching ASK_MODELS
 */
class ReviewFindingsTest {

    private class RecordingLlm(override val template: ChatTemplate) : ReaderLlm {
        val appendSizes = mutableListOf<Int>()
        val seqAfterAppend = mutableListOf<Int>()
        val calls = mutableListOf<String>()
        private var seq = 0

        override fun tokenize(text: String, special: Boolean): IntArray =
            IntArray(text.length) { text[it].code }

        override fun append(tokens: IntArray): Int {
            appendSizes += tokens.size
            seq += tokens.size
            seqAfterAppend += seq
            return seq
        }

        override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String =
            "Meeting Summary Title$stop"

        override fun generateWith(
            maxTokens: Int,
            stop: String,
            sampler: SamplerProfile,
            ban: Set<Int>,
            seed: Int,
            onToken: (String) -> Unit,
        ): String = "Meeting Summary Title$stop"

        override fun seqLength(): Int = seq
        override fun reset() {
            calls += "reset"
            seq = 0
        }
        override fun resetCache() {
            calls += "resetCache"
            seq = 0
        }
    }

    @Test
    fun onePassLaneFeedsExact512TokenSlices() = runBlocking {
        val spec = LlmRegistry.byId(LlmRegistry.PRIME6_ID)
        val llm = RecordingLlm(spec.template)
        val lane = OnePassLane(llm, spec.card, ctx = 8192, events = {}, executor = java.util.concurrent.Executors.newSingleThreadExecutor())
        lane.start()
        val body = "A".repeat(300)
        val utts = (0 until 5).map { i ->
            TranscriptEvent.Utterance(
                index = i,
                startSec = i * 10.0,
                endSec = (i + 1) * 10.0,
                text = body,
                speaker = i % 2,
            )
        }
        lane.finish(final = utts, withTitle = false)

        // Every intermediate slice (all except the final closePart remainder + tail) must be 512 tokens.
        assertTrue("Expected at least 3 append calls, got ${llm.appendSizes}", llm.appendSizes.size >= 3)
        val intermediate = llm.appendSizes.dropLast(2) // last 2 are closePart remainder + tail
        assertTrue("Expected intermediate 512-token slices, got $intermediate", intermediate.isNotEmpty())
        for (sz in intermediate) {
            assertEquals(512, sz)
        }
        for (i in intermediate.indices) {
            assertEquals((i + 1) * 512, llm.seqAfterAppend[i])
        }
    }

    @Test
    fun onePassLanePreservesKvCacheBeforeTranscriptTitle() = runBlocking {
        val spec = LlmRegistry.byId(LlmRegistry.PRIME6_ID)
        val card = spec.card.copy(title = spec.card.title.copy(source = ModelCard.TitleCard.Source.TRANSCRIPT))
        val llm = RecordingLlm(spec.template)
        val lane = OnePassLane(llm, card, ctx = 8192, events = {}, executor = java.util.concurrent.Executors.newSingleThreadExecutor())
        lane.start()
        val utts = listOf(
            TranscriptEvent.Utterance(index = 0, startSec = 0.0, endSec = 5.0, text = "Hello world", speaker = 0),
        )
        lane.finish(final = utts, withTitle = true)
        assertEquals(listOf("resetCache", "reset", "resetCache"), llm.calls)
    }

    @Test
    fun briefWriterPreservesKvCacheForTranscriptTitle() {
        val spec = LlmRegistry.byId(LlmRegistry.PRIME6_ID)
        val card = spec.card.copy(title = spec.card.title.copy(source = ModelCard.TitleCard.Source.TRANSCRIPT))
        val llm = RecordingLlm(spec.template)
        BriefWriter.titleCall(llm, card, ctx = spec.maxCtx, transcript = "Hello world", outline = "")
        assertEquals(listOf("reset", "resetCache"), llm.calls)
    }

    @Test
    fun briefWriterResetsCacheForOutlineTitle() {
        val spec = LlmRegistry.byId(LlmRegistry.E4B_MOBILE_V2_ID)
        val llm = RecordingLlm(spec.template)
        val title = BriefWriter.titleCall(llm, spec.card, ctx = spec.maxCtx, transcript = null, outline = "Outline")
        assertNotNull(title)
        assertEquals(listOf("resetCache", "resetCache"), llm.calls)
    }

    @Test
    fun retiredNamesAndAskModelsLookup() {
        assertEquals("Prime4", LlmRegistry.RETIRED_NAMES[LlmRegistry.E4B_MOBILE_V2_ID])
        assertEquals(4096, LlmRegistry.anyById(LlmRegistry.E2B_MOBILE_ID).auxCtx)
        val e4bAsk = LlmRegistry.anyById(LlmRegistry.E4B_MOBILE_V2_ID)
        val matched = (LlmRegistry.ALL + LlmRegistry.ASK_MODELS).firstOrNull { it.dirName == e4bAsk.dirName }
        assertEquals(LlmRegistry.E4B_MOBILE_V2_ID, matched?.id)
    }

    @Test
    fun askEngineCardPreOpenFallbackDoesNotThrow() {
        assertNotNull(AskEngine.card())
    }

    @Test
    fun reuseSourceMatchesAskModelsTokenizer() {
        val tmp = kotlin.io.path.createTempDirectory("reuse-test").toFile()
        try {
            val askSpec = LlmRegistry.anyById(LlmRegistry.PRIME6_ID)
            val targetSpec = LlmRegistry.anyById(LlmRegistry.PRIME6_2GB_ID)
            val askDir = File(tmp, askSpec.dirName).apply { mkdirs() }
            val expectedLen = targetSpec.files["tokenizer.spiece"]!!.first
            val spiece = File(askDir, "tokenizer.spiece").apply {
                java.io.RandomAccessFile(this, "rw").use { it.setLength(expectedLen) }
            }
            val found = ModelManager.reuseSource(
                spec = targetSpec,
                rel = "tokenizer.spiece",
                all = LlmRegistry.ALL + LlmRegistry.ASK_MODELS,
                dirOf = { File(tmp, it.dirName) },
                ready = { it.id == askSpec.id },
            )
            assertEquals(spiece.absolutePath, found?.absolutePath)
        } finally {
            tmp.deleteRecursively()
        }
    }
}
