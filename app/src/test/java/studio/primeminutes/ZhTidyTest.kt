package studio.primeminutes

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.text.OpenCcConverter
import studio.primeminutes.core.text.ZhTidy
import java.io.File

/**
 * Item 243: decoding slips in Prime6 v2 titles / minutes on the x86_64 emulator (Hangul 화 in a zh title, which also made
 * OpenCC skip the title and leave 奖; 優優; `移 置`). Vectors shared with iOS (`ios/tests/golden/zh_tidy_vectors.json`).
 */
@RunWith(RobolectricTestRunner::class) // org.json, android.util.Log
class ZhTidyTest {
    private val vectors by lazy {
        JSONObject(javaClass.classLoader!!.getResource("zh_tidy_vectors.json")!!.readText()).getJSONArray("cases")
    }

    @Test fun sharedVectors() {
        assertTrue(vectors.length() >= 15)
        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val got = if (v.getString("fn") == "title") ZhTidy.title(v.getString("in"), v.getString("minutes")) else ZhTidy.prose(v.getString("in"))
            assertEquals(v.getString("name"), v.getString("out"), got)
        }
    }

    @Test fun tidiedTitleIsConvertedToTraditional() {
        val root = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.isDirectory }
        val generated = OpenCcConverter.forTest { File(root, it).inputStream() }.first
        val raw = "尾牙活動規劃聚焦於流程優優與預算控制；場地佈置與抽奖系統優화是主要方向"
        assertEquals(raw, generated.convert(raw))   // the Hangul guard: left as is
        assertEquals("尾牙活動規劃聚焦於流程優與預算控制；場地佈置與抽獎系統優是主要方向",
            generated.convert(ZhTidy.title(raw, "## 抽獎流程優化與攝影師需求")))
    }
}
