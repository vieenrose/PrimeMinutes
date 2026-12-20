package studio.primeminutes.core.reader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * restart_guard v2.1 (SamplerProfile v2.1, Prime6 v2 Option C RC2): the Kotlin port against the reference
 * `restart_guard_v2_1.py` (vectors written by tools/restart-guard/gen_vectors_v21.py through `_cut2`, as
 * onepass_v2_1.py wires it), `state()`, and the streaming guard's equivalence with the post-hoc cut.
 */
class RestartGuardV21Test {
    private data class Vec(val name: String, val text: String, val kept: String, val line: Int?, val reason: String?)

    private val json: JSONObject by lazy {
        JSONObject(checkNotNull(javaClass.getResourceAsStream("/restart_guard/v21_vectors.json")).use { it.readBytes().toString(Charsets.UTF_8) })
    }
    private val vectors: List<Vec> by lazy {
        val a = json.getJSONArray("cases")
        (0 until a.length()).map { a.getJSONObject(it) }.map { c ->
            Vec(c.getString("name"), c.getString("text"), c.getString("kept"),
                if (c.isNull("line")) null else c.getInt("line"), if (c.isNull("reason")) null else c.getString("reason"))
        }
    }

    @Test fun matchesTheReferenceOnEveryVector() {
        assertTrue(vectors.size > 600)
        val why = vectors.mapNotNull { it.reason }.toSet()
        assertEquals(setOf("post_conclusion", "replan", "title_overlap", "sent_replay", "replay_8gram"), why)
        for (v in vectors) {
            val c = RestartGuard.cutV21(v.text)
            assertEquals("${v.name}: reason", v.reason, c.reason)
            assertEquals("${v.name}: line", v.line, c.line)
            assertEquals("${v.name}: kept", v.kept, c.text)
        }
    }

    @Test fun stateMatchesTheReference() {
        val a = json.getJSONArray("states")
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val st = RestartGuard.state(RestartGuard.splitPlan(RestartGuard.pyStrip(o.getString("text"))).second)
            assertEquals("state $i max_ts", o.getInt("max_ts"), st.maxTs)
            assertEquals("state $i todo", o.getBoolean("todo"), st.todoSeen)
            assertEquals("state $i sections", o.getInt("sections"), st.sections)
        }
    }

    /** The handwritten cases the rules exist for. */
    @Test fun handWritten() {
        fun v(n: String) = vectors.single { it.name == n }
        for ((n, why) in mapOf(
            "post_conclusion_divider" to "post_conclusion", "post_conclusion_bold_ts" to "post_conclusion", "replan" to "replan",
            "title_overlap_4gram" to "title_overlap", "title_overlap_short_equal" to "title_overlap", "title_dup_todo" to "title_overlap",
            "sent_same_anchor_5th" to "sent_replay", "sent_replay_three_offset_gated" to "sent_replay",
            "sent_replay_dangling_title" to "sent_replay", "recap_two_sentences" to "sent_replay",
        )) assertEquals(n, why, RestartGuard.cutV21(v(n).text).reason)
        for (n in listOf("divider_dropped_before_conclusion", "title_short_different", "sent_varied_no_cut", "sent_replay_three_not_gated",
            "sent_two_replayed_then_new", "empty")) assertNull(n, RestartGuard.cutV21(v(n).text).reason)
        // A divider before the conclusion is not a cut: it is dropped from the kept text.
        val d = RestartGuard.cutV21(v("divider_dropped_before_conclusion").text)
        assertTrue(!d.text.contains("---") && d.text.contains("人事"))
        // The 5th sentence citing one anchor with the same four-character start is cut: four stay.
        assertEquals(4, "委員不確定".toRegex().findAll(RestartGuard.cutV21(v("sent_same_anchor_5th").text).text).count())
        // A dangling `## title` left without a body is dropped from a sentence cut.
        assertTrue(!RestartGuard.cutV21(v("sent_replay_dangling_title").text).text.trimEnd().endsWith("## 乙"))
    }

    /** The streaming guard stops at a complete line the post-hoc cut removes; its final text is the post-hoc one. */
    @Test fun onlineEqualsPostHoc() {
        var stopped = 0
        for (v in vectors) {
            val g = RestartGuard.Online(RestartGuard.Mode.V2_1)
            var stop = false
            var i = 0
            val t = v.text
            // as tokens arrive: a few characters at a time
            while (i < t.length && !stop) {
                i = minOf(t.length, i + 7)
                if (g.step(t.substring(0, i)).stop) stop = true
            }
            val fin = g.finish(if (stop) t.substring(0, i) else t)
            val post = RestartGuard.apply(t, RestartGuard.Mode.V2_1)
            if (post.reason == null) { assertTrue("${v.name}: streamed cut without a post-hoc cut", !stop); continue }
            // Streaming only checks complete lines: it may end later than the post-hoc cut, never earlier, and the cut text is equal
            assertEquals("${v.name}: text", post.text, RestartGuard.apply(fin, RestartGuard.Mode.V2_1).text.let { if (g.cut != null) fin else it })
            if (stop) stopped++
        }
        assertTrue(stopped > 50)
    }

    @Test fun modeParsing() {
        assertEquals(RestartGuard.Mode.V2_1, RestartGuard.parseMode("v2.1"))
        assertEquals(RestartGuard.Mode.V2_1, RestartGuard.modeOf(JSONObject("""{"restart_guard": {"mode": "v2.1", "cuts": ["replan"]}}""")))
        assertEquals(RestartGuard.Mode.V1, RestartGuard.modeOf(JSONObject("""{"restart_guard": "v1"}""")))
        assertEquals(RestartGuard.Mode.V2_1, RestartGuard.modeOf(JSONObject("""{"min_length": {"restart_guard": "v2.1"}}""")))
    }
}
