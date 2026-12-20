package studio.primeminutes.core.models

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Item 243: the title was hard-cut at the card's 36 characters (`…皆在規劃中並規劃搬`). [ModelCard.TitleCard.fit] cuts
 * at a clean place instead. The vectors are shared with iOS (`ios/tests/golden/title_fit_vectors.json`), so both
 * platforms give the same title.
 */
@RunWith(RobolectricTestRunner::class) // org.json
class TitleFitTest {
    private val vectors by lazy {
        JSONObject(javaClass.classLoader!!.getResource("title_fit_vectors.json")!!.readText()).getJSONArray("cases")
    }

    @Test fun sharedVectors() {
        assertTrue(vectors.length() >= 15)
        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            assertEquals(v.getString("name"), v.getString("out"),
                ModelCard.TitleCard.fit(v.getString("in"), v.getInt("max"), v.getInt("min")))
        }
    }

    @Test fun rc2TitleCleanFitsTheItem242Reply() {
        val t = LlmRegistry.ALL.first { it.id == LlmRegistry.RC2_ID }.card.title
        assertEquals("搬遷決策確立搬家公司與新辦公室佈置",
            t.clean("搬遷決策確立搬家公司與新辦公室佈置；設施準備及流程安排皆在規劃中並規劃搬遷時程"))
        // At most maxChars, never ending on a separator.
        val out = t.clean("第一季營收檢討，第二季預算調整，第三季人力規劃，第四季新辦公室搬遷時程與預算")!!
        assertTrue(out, out.codePointCount(0, out.length) <= t.maxChars && out.last() !in "，、；與")
    }
}
