package studio.primeminutes.core.reader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** [OnePass.stripSelfNotes] on the vectors shared with iOS. */
class SelfNoteTest {
    @Test fun `shared vectors`() {
        val a = JSONObject(checkNotNull(javaClass.getResourceAsStream("/self_note_vectors.json")).use { it.readBytes().toString(Charsets.UTF_8) }).getJSONArray("cases")
        for (i in 0 until a.length()) a.getJSONObject(i).let {
            assertEquals(it.getString("name"), it.getString("out"), OnePass.stripSelfNotes(it.getString("in")))
        }
    }

    @Test fun `the reference post-processing itself keeps the notes`() {
        // The parity run calls partProse directly: it must stay the reference's, notes included.
        val raw = "# 計畫：甲\n\n## 甲\n內容。\n\n（註：不推測。）"
        assertEquals("## 甲\n內容。\n\n（註：不推測。）", PostProcV2.partProse(raw, 6, "；").second)
    }
}
