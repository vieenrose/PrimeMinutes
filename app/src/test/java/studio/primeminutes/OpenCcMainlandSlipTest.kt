package studio.primeminutes

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File

/**
 * Item 243 (iOS 0.59.0 summary): 網絡 and 髮卡 in zh-TW minutes. X-ASR writes 网络 / 发卡; the transcript's
 * character-level S→T gives 網絡 (by design: what was said keeps its words) and STPhrases' 髮卡 (hair clip), and the
 * model copies both. STGuard now maps 发卡 to 發卡 after a date, a modal or a scheduling verb (号发卡, 可以发卡, 统一发卡…; 买了一个发卡 keeps the hair clip); TWForce.txt
 * runs the Taiwan stage on a Traditional span holding 網絡 / 視頻 / 軟件…, generated text only. Same files and cases
 * on iOS (`OpenCCTests.swift`).
 */
@RunWith(RobolectricTestRunner::class) // android.util.Log only
class OpenCcMainlandSlipTest {
    private val converters by lazy {
        val root = listOf("src/main/assets", "app/src/main/assets").map(::File).first { it.isDirectory }
        OpenCcConverter.forTest { File(root, it).inputStream() }
    }
    private val generated get() = converters.first
    private val transcript get() = converters.second

    @Test fun `generated text gets Taiwan words on Traditional spans`() = mapOf(
        "電信公司網絡施工預計二月二十五號開始" to "電信公司網路施工預計二月二十五號開始",
        "三月七號當天下午網絡將中斷，需提前存檔" to "三月七號當天下午網路將中斷，需提前存檔",
        "網路與設施準備" to "網路與設施準備",
        "會議播放視頻並更新軟件" to "會議播放影片並更新軟體",
        "移動網絡覆蓋" to "行動網路覆蓋",
        "說明了網絡架構" to "說明了網路架構",   // the Taiwan stage only: no S→T phrase rewrite (說明瞭)
        "討論了解決方案" to "討論了解決方案",
        "门禁卡三月四号发卡" to "門禁卡三月四號發卡",
        "她买了一个发卡" to "她買了一個髮卡",
    ).forEach { (i, o) -> assertEquals(i, o, generated.convert(i)) }

    @Test fun `transcript keeps what was said but issues cards`() = mapOf(
        "大楼管理处说三月四号可以发卡" to "大樓管理處說三月四號可以發卡",
        "银行发卡" to "銀行發卡",
        "统一发卡，再到柜台领取" to "統一發卡，再到櫃檯領取",
        "她买了一个发卡" to "她買了一個髮卡",
        "下来是网络新办公室的网络什么时候会好" to "下來是網絡新辦公室的網絡什麼時候會好",
        "網絡施工" to "網絡施工",
    ).forEach { (i, o) -> assertEquals(i, o, transcript.convert(i)) }
}
