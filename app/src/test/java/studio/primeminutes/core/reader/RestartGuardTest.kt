package studio.primeminutes.core.reader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * restart_guard v1: the Kotlin port against the reference `restart_guard.py` (vectors written by
 * tools/restart-guard/gen_vectors.py through `_rg_apply`, as onepass_v6_guard.py wires it), and the streaming
 * guard's equivalence with the post-hoc cut.
 */
class RestartGuardTest {
    private data class Vec(val name: String, val text: String, val kept: String, val line: Int?, val reason: String?)

    private val vectors: List<Vec> by lazy {
        val j = JSONObject(checkNotNull(javaClass.getResourceAsStream("/restart_guard/v1_vectors.json")).use { it.readBytes().toString(Charsets.UTF_8) })
        val a = j.getJSONArray("cases")
        (0 until a.length()).map { a.getJSONObject(it) }.map { c ->
            Vec(c.getString("name"), c.getString("text"), c.getString("kept"),
                if (c.isNull("line")) null else c.getInt("line"), if (c.isNull("reason")) null else c.getString("reason"))
        }
    }

    @Test fun matchesTheReferenceOnEveryVector() {
        assertTrue(vectors.size > 400)
        assertTrue(vectors.count { it.reason != null } > 150)
        for (v in vectors) {
            val c = RestartGuard.apply(v.text)
            assertEquals("${v.name}: reason", v.reason, c.reason)
            assertEquals("${v.name}: line", v.line, c.line)
            assertEquals("${v.name}: kept", v.kept, c.text)
        }
    }

    private fun named(n: String) = vectors.single { it.name == n }

    /** The cases the guard exists for, and the ones it must leave alone. */
    @Test fun handWrittenCases() {
        val cutAfterPlan = mapOf(
            "divider_after_plan" to "divider", "stars_divider_after_plan" to "divider", "underscore_divider_after_plan" to "divider",
            "bold_restart" to "bold_restart", "replan" to "replan", "replan_bold" to "replan", "dup_title_after_plan" to "dup_title",
            "replay_8gram" to "replay_8gram", "replay_8gram_other_anchors" to "replay_8gram", "trailing_divider_unterminated" to "divider",
            "ideographic_spaces" to "divider", "fullwidth_digit_anchor_replay" to "replay_8gram", "supplementary_replay" to "replay_8gram",
        )
        for ((n, why) in cutAfterPlan) {
            val c = RestartGuard.apply(named(n).text)
            assertEquals(n, why, c.reason)
            assertTrue(n, c.text.startsWith("# 計畫："))
            assertFalse(n, c.text.endsWith("\n"))
        }
        val p2 = named("divider_after_plan")
        assertEquals(p2.text.substringBefore("\n\n---").trimEnd(), RestartGuard.apply(p2.text).text)
        // A title written twice is a restart even before the plan is complete.
        assertEquals("dup_title", RestartGuard.apply(named("dup_title_before_plan_done").text).reason)
        // Not cut: a divider / bold line between topics before the plan is complete, ordinary prose after it, a bold
        // line over 40 characters, a short replayed line (< 10 8-grams, counted in code points).
        for (n in listOf("divider_before_plan_done_no_cut", "bold_before_plan_done_no_cut", "benign_prose_after_plan",
            "benign_extension_multi_section", "bold_too_long_no_cut", "supplementary_nine_grams_no_cut", "no_plan_five_sections_divider_no_cut",
            "plan_only", "empty")) {
            val v = named(n)
            assertNull(n, RestartGuard.apply(v.text).reason)
            assertEquals(n, v.text, RestartGuard.apply(v.text).text)   // untouched, byte for byte
        }
        // Without a plan line six topics are expected.
        assertEquals("divider", RestartGuard.apply(named("no_plan_six_sections_then_divider").text).reason)
    }

    /** Streaming: the generation stops at the first complete restart line, and the text then kept is the post-hoc
     *  cut of the whole reply; without a restart it never stops and the reply is untouched. */
    @Test fun onlineGuardStopsWhereThePostHocCutIs() {
        val rnd = java.util.Random(7)
        for (v in vectors) for (chunked in listOf(false, true)) {
            val g = RestartGuard.Online()
            var i = 0
            var stoppedAt = -1
            while (i < v.text.length) {
                i = minOf(v.text.length, i + if (chunked) 1 + rnd.nextInt(6) else 1)
                if (g.step(v.text.substring(0, i)).stop) { stoppedAt = i; break }
            }
            val streamed = if (stoppedAt >= 0) v.text.substring(0, stoppedAt) else v.text
            val out = g.finish(streamed)
            assertEquals("${v.name}: kept", v.kept, out)
            assertEquals("${v.name}: reason", v.reason, g.cut?.reason)
            if (v.reason == null) assertEquals(v.name, -1, stoppedAt)
        }
        // It stops right after the restart line, not at the end of the reply.
        val v = named("divider_after_plan")
        val g = RestartGuard.Online()
        val at = (1..v.text.length).first { g.step(v.text.substring(0, it)).stop }
        assertEquals(v.text.indexOf("---\n") + 4, at)
    }

    @Test fun modeParsing() {
        assertNull(RestartGuard.modeOf(JSONObject("""{"temperature": 0.0}""")))
        assertNull(RestartGuard.modeOf(JSONObject("""{"min_length": {"min_chars": 1500}}""")))
        assertNull(RestartGuard.modeOf(null))
        assertEquals(RestartGuard.Mode.V1, RestartGuard.modeOf(JSONObject("""{"restart_guard": "v1"}""")))
        assertEquals(RestartGuard.Mode.V1, RestartGuard.modeOf(JSONObject("""{"min_length": {"min_chars": 1500, "restart_guard": "v1"}}""")))
        assertEquals(RestartGuard.Mode.NONE, RestartGuard.modeOf(JSONObject("""{"restart_guard": "none"}""")))
        assertEquals(RestartGuard.Mode.NONE, RestartGuard.modeOf(JSONObject("""{"restart_guard": null}""")))
        // The top level wins over min_length.
        assertEquals(RestartGuard.Mode.NONE, RestartGuard.modeOf(JSONObject("""{"restart_guard": "none", "min_length": {"restart_guard": "v1"}}""")))
        assertThrows(IllegalStateException::class.java) { RestartGuard.modeOf(JSONObject("""{"restart_guard": "v2"}""")) }
    }
}
