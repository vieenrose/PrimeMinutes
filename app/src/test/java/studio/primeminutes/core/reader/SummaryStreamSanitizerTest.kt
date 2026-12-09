package studio.primeminutes.core.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.events.SummaryPhase

class SummaryStreamSanitizerTest {

    @Test
    fun `plan tag and partial prefix emit structuring and strip plan tokens`() {
        val phases = mutableListOf<SummaryPhase>()
        var now = 1000L
        val sanitizer = SummaryStreamSanitizer(
            clockMs = { now },
            onPhase = { phases += it },
        )
        sanitizer.onToken("<p")
        sanitizer.onToken("lan>\n- topic 1\n</plan>\n\n")
        now += 100L
        sanitizer.onToken("## Summary\nHello world.")
        val snap = sanitizer.flush()

        assertTrue(phases.contains(SummaryPhase.STRUCTURING))
        assertTrue(phases.contains(SummaryPhase.WRITING_SUMMARY))
        assertFalse(snap.fullCleanText.contains("<plan>"))
        assertFalse(snap.fullCleanText.contains("topic 1"))
        assertTrue(snap.fullCleanText.contains("## Summary"))
    }

    @Test
    fun `600 char safety valve closes unclosed plan at h2 heading`() {
        val sanitizer = SummaryStreamSanitizer()
        sanitizer.onToken("<plan>" + "a".repeat(605) + "\n## Key Decisions\nDone.")
        val snap = sanitizer.flush()
        assertTrue(snap.fullCleanText.startsWith("## Key Decisions"))
    }

    @Test
    fun `speaker refs and incomplete citations are held back and resolved`() {
        var now = 1000L
        val emitted = mutableListOf<String>()
        val sanitizer = SummaryStreamSanitizer(
            speakerRefs = mapOf(1 to "Alice"),
            clockMs = { now },
            onPartialBlock = { _, _, tail, _ -> emitted += tail },
        )
        sanitizer.onToken("Spoken by S")
        now += 100L
        sanitizer.onToken("1 at [12:")
        // S1 should not flash raw, and [12: should be held back
        assertTrue(emitted.none { it.contains("S1") })
        assertTrue(emitted.none { it.contains("[12:") })

        now += 100L
        sanitizer.onToken("34].")
        val snap = sanitizer.flush()
        assertEquals("Spoken by Alice at [12:34].", snap.fullCleanText)
    }

    @Test
    fun `unbalanced inline markdown is closed on activeTail without mutating buffer`() {
        val closed = SummaryStreamSanitizer.closeUnbalancedInlineMarkdown("This is **bold and `code")
        assertEquals("This is **bold and `code`**", closed)
    }

    @Test
    fun `zh-CN clause level conversion runs on settled clauses`() {
        val sanitizer = SummaryStreamSanitizer(
            convertSimplified = { it.replace("會議", "会议") },
        )
        sanitizer.onToken("這是會議。")
        val snap = sanitizer.flush()
        assertEquals("這是会议。", snap.fullCleanText)
    }

    @Test
    fun `settled blocks split on double newline`() {
        val sanitizer = SummaryStreamSanitizer()
        sanitizer.onToken("Para 1.\n\nPara 2.")
        val snap = sanitizer.flush()
        assertEquals(listOf("Para 1."), snap.settledBlocks)
        assertEquals("Para 2.", snap.activeTail)
    }

    @Test
    fun `stopToken is stripped and partial prefix held back`() {
        var now = 1000L
        val emitted = mutableListOf<String>()
        val sanitizer = SummaryStreamSanitizer(
            stopToken = "<end_of_turn>",
            clockMs = { now },
            onPartialBlock = { _, _, tail, _ -> emitted += tail },
        )
        sanitizer.onToken("Hello world<end_of_")
        now += 100L
        assertTrue(emitted.none { it.contains("<end_of_") })
        sanitizer.onToken("turn>trailing")
        val snap = sanitizer.flush()
        assertEquals("Hello world", snap.fullCleanText)
    }

    @Test
    fun `mixed EN openCcClauseBuffer flushes on ASCII punctuation and 24 chars`() {
        var now = 1000L
        val emitted = mutableListOf<String>()
        val sanitizer = SummaryStreamSanitizer(
            convertSimplified = { it },
            clockMs = { now },
            onPartialBlock = { _, _, tail, _ -> emitted += tail },
        )
        sanitizer.onToken("Hello, world.")
        now += 100L
        sanitizer.onToken(" Next clause")
        assertTrue(emitted.any { it.contains("Hello, world.") })
        val snap = sanitizer.flush()
        assertEquals("Hello, world. Next clause", snap.fullCleanText)
    }

    @Test
    fun `split token untagged plan prefix does not leak into body`() {
        val sanitizer = SummaryStreamSanitizer()
        sanitizer.onToken("Pl")
        sanitizer.onToken("an: internal outline\n")
        sanitizer.onToken("## Final Summary\nBody text.")
        val snap = sanitizer.flush()
        assertFalse(snap.fullCleanText.contains("Plan:"))
        assertTrue(snap.fullCleanText.startsWith("## Final Summary"))
    }

    @Test
    fun `resumeContinuation streams continuation tokens after stopToken`() {
        val sanitizer = SummaryStreamSanitizer(stopToken = "<end>")
        sanitizer.onToken("Part 1.<end>")
        sanitizer.onToken("ignored")
        sanitizer.resumeContinuation()
        sanitizer.onToken(" Part 2.")
        val snap = sanitizer.flush()
        assertEquals("Part 1. Part 2.", snap.fullCleanText)
    }

    @Test
    fun `isEink dedups unchanged bodyBuffer across holdback tokens`() {
        var now = 1000L
        var emitCount = 0
        val sanitizer = SummaryStreamSanitizer(
            speakerRefs = mapOf(1 to "Alice"),
            isEink = true,
            clockMs = { now },
            onPartialBlock = { _, _, _, _ -> emitCount++ },
        )
        sanitizer.onToken("Hello.")
        now += 1300L
        // " " flushes, "S" is held back -> 2 emits
        sanitizer.onToken(" S")
        now += 1300L
        // "1" is still held back -> bodyBuffer.length unchanged -> still 2 emits
        sanitizer.onToken("1")
        assertEquals(2, emitCount)
    }

    @Test
    fun `strips Traditional Chinese hash plan line and preserves body`() {
        val sanitizer = SummaryStreamSanitizer()
        sanitizer.onToken("# 計畫：討論內容（0:19–0:33）\n\n## 搬遷進度\n內容")
        val snap = sanitizer.flush()
        assertEquals("## 搬遷進度\n內容", snap.fullCleanText)
    }

    @Test
    fun `strips token-by-token Chinese hash plan line`() {
        val sanitizer = SummaryStreamSanitizer()
        listOf("#", " ", "計畫", "：", "主題\n\n## 標題").forEach { sanitizer.onToken(it) }
        val snap = sanitizer.flush()
        assertEquals("## 標題", snap.fullCleanText)
    }

    @Test
    fun `strips Simplified Chinese plan line`() {
        val sanitizer = SummaryStreamSanitizer()
        sanitizer.onToken("计划：讨论内容\n\n## 总结\n正文")
        val snap = sanitizer.flush()
        assertEquals("## 总结\n正文", snap.fullCleanText)
    }

    @Test
    fun `normal h2 heading at stream start is not suppressed`() {
        val sanitizer = SummaryStreamSanitizer()
        listOf("#", "#", " 標題\n內容").forEach { sanitizer.onToken(it) }
        val snap = sanitizer.flush()
        assertEquals("## 標題\n內容", snap.fullCleanText)
    }
}
