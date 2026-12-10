package studio.primeminutes.core.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The detector's two character sets against the bundled OpenCC tables (STCharacters, TSCharacters,
 * TWVariants): recomputed here from the files with the documented formulas, compared for exact equality.
 * A character valid in Traditional (家 出 合 同 吃 群…) must never count as Simplified, nor one valid in
 * Simplified (乾 於 徵…) as Traditional (the first version derived the sets from TSCharacters alone, so
 * pure Taiwanese Traditional text was classified zh-CN).
 */
class OpenCcDiscriminativeSetsTest {
    private val root = listOf("src/main/assets/opencc", "app/src/main/assets/opencc").map(::File).first { it.isDirectory }

    /** Single-character rows only: key -> all candidate values. */
    private fun load(name: String): Map<Int, List<Int>> = buildMap {
        File(root, "$name.txt").forEachLine { line ->
            if (line.startsWith("#")) return@forEachLine
            val p = line.split('\t')
            if (p.size < 2 || p[0].codePointCount(0, p[0].length) != 1) return@forEachLine
            val vals = p[1].split(' ').filter { it.isNotEmpty() }
            if (vals.any { it.codePointCount(0, it.length) != 1 }) return@forEachLine
            put(p[0].codePointAt(0), vals.map { it.codePointAt(0) })
        }
    }

    private val st by lazy { load("STCharacters") }
    private val ts by lazy { load("TSCharacters") }
    private val tw by lazy { load("TWVariants") }

    private val expectedSimplified by lazy {
        val stVals = st.values.flatten().toSet()
        val tw = tw.keys + tw.values.flatten()
        st.filter { (c, v) -> c !in v }.keys - stVals - ts.keys - tw.toSet()
    }
    private val expectedTraditional by lazy {
        val tsVals = ts.values.flatten().toSet()
        ts.filter { (c, v) -> c !in v }.keys - tsVals - st.keys
    }

    @Test fun `sets equal the ones computed from the three OpenCC tables`() {
        assertEquals(expectedSimplified, TranscriptLanguageDetector.SIMPLIFIED_ONLY.toSet())
        assertEquals(expectedTraditional, TranscriptLanguageDetector.TRADITIONAL_ONLY.toSet())
        assertEquals(3795, TranscriptLanguageDetector.SIMPLIFIED_ONLY.size)
        assertEquals(3194, TranscriptLanguageDetector.TRADITIONAL_ONLY.size)
    }

    @Test fun `no valid Traditional character is Simplified-only and no valid Simplified one is Traditional-only`() {
        val simplified = TranscriptLanguageDetector.SIMPLIFIED_ONLY.toSet()
        val traditional = TranscriptLanguageDetector.TRADITIONAL_ONLY.toSet()
        assertTrue(simplified.intersect(traditional).isEmpty())
        // Valid Traditional: a character the T→S table maps to itself, an S→T output, or a Taiwan standard form.
        val validTraditional = st.values.flatten().toSet() + tw.keys + tw.values.flatten() +
            ts.filter { (c, v) -> c in v }.keys + st.filter { (c, v) -> c in v }.keys
        assertEquals(emptySet<Int>(), simplified.intersect(validTraditional))
        // Valid Simplified: a T→S output, or a character the S→T table maps to itself.
        val validSimplified = ts.values.flatten().toSet() + st.filter { (c, v) -> c in v }.keys +
            ts.filter { (c, v) -> c in v }.keys
        assertEquals(emptySet<Int>(), traditional.intersect(validSimplified))
        for (c in "家出合同向回真表面台只吃群才系注游舍板松制周") assertTrue("$c", c.code !in simplified)
        for (c in "乾剋夥徵於昇釐") assertTrue("$c", c.code !in traditional)
    }

    @Test fun `Taiwanese Traditional text full of many-to-one characters is zh-TW`() {
        listOf(
            "本季營收表現非常亮眼，出貨量同比去年大幅提升三成，各位同仁辛苦了，希望大家保持合作精神。",
            "真的是太好了，大家都很同意這次推出的新制度，下周一正式上線，請各位同事多留意相關表格與封面。",
            "大家早安，今天早上我們出門去台中參加公司年度合作提案，下午四點回家休息。",
            "大家 回家吃飯 出貨 合作 方向 真正 表現 一群同事",
        ).forEach { assertEquals(it, TranscriptLanguage.ZH_TW, TranscriptLanguageDetector.detect(it)) }
    }

    @Test fun `Simplified text still is zh-CN`() {
        assertEquals(TranscriptLanguage.ZH_CN, TranscriptLanguageDetector.detect("本季营收表现非常亮眼，出货量同比去年大幅提升三成，希望大家保持合作精神，后端接口已经完成。"))
    }
}
