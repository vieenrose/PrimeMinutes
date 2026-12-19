package studio.primeminutes.core.reader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The v2nocap post-processing against `postproc_v2.py` / `merge6.py` (tools/restart-guard/gen_vectors_postproc.py). */
class PostProcV2Test {
    private val j: JSONObject by lazy {
        JSONObject(checkNotNull(javaClass.getResourceAsStream("/restart_guard/postproc_v2_vectors.json")).use { it.readBytes().toString(Charsets.UTF_8) })
    }

    @Test fun meetingsMatchTheReference() {
        val a = j.getJSONArray("cases")
        var bypass = 0; var merged = 0
        for (i in 0 until a.length()) {
            val c = a.getJSONObject(i)
            val parts = (0 until c.getJSONArray("parts").length()).map { c.getJSONArray("parts").getString(it) }
            val m6 = parts.map { PostProcV2.merge6(it) }
            for (k in parts.indices) { assertEquals("case $i part $k merge6", c.getJSONArray("merge6").getString(k), m6[k]); if (m6[k] != parts[k]) merged++ }
            assertEquals("case $i final", c.getString("final"), PostProcV2.mergeMeeting(m6))
            if (c.getBoolean("bypass")) bypass++
        }
        assertTrue("bypass cases: $bypass", bypass > 50)
        assertTrue("merge6 cases: $merged", merged > 30)
    }

    @Test fun flattenAndBodyChars() {
        val f = j.getJSONArray("flat")
        for (i in 0 until f.length()) assertEquals("flat $i", f.getJSONObject(i).getString("flat"), PostProcV2.flattenLists(f.getJSONObject(i).getString("text")))
        val b = j.getJSONArray("body")
        for (i in 0 until b.length()) assertEquals("body $i", b.getJSONObject(i).getInt("n"), PostProcV2.bodyChars(b.getJSONObject(i).getString("text")))
    }
}
