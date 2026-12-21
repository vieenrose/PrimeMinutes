package studio.primeminutes.core.text

/**
 * Deterministic repairs of decoding slips in Chinese generated text (item 243, seen on the x86_64 emulator's RC2 output:
 * `…流程優優與預算控制；場地佈置與抽奖系統優화…`, `## 網路與伺服器移 置安排`). Applied after the post-processing (merge6 /
 * postproc_v2), so the RC2 Gate A replay (raw / plan / prose) is unaffected, and before the script conversion: a stray
 * Hangul letter used to make [OpenCcConverter] skip the whole text (its Japanese / Korean guard), leaving 奖 in a 繁體 title.
 *
 * Only text that is Chinese by a wide margin is touched ([isChinese]: no more than one Hangul / Kana letter per ten Han
 * characters), so a Japanese or Korean summary passes through. Same algorithm on iOS (`ZhTidy` in `ModelCard.swift`), shared
 * vectors in `zh_tidy_vectors.json`.
 */
object ZhTidy {
    /** Title: stray Hangul / Kana letters out, spaces between two Han characters out, and a Han character written twice in a
     *  row once (優優 → 優) when that pair is nowhere in [minutes], the text the title was written from (董事會會議, 學生生活
     *  stay when the minutes have them), nor in [REDUP] (常常, 謝謝, 漸漸…). */
    fun title(t: String, minutes: String): String = if (!isChinese(t)) t else trimTail(collapseDoubles(joinHan(stripForeign(t)), minutes))

    /** Item 247: the title ends on a clean word. A title the model stopped early can end on the first character of a word
     *  (`…抽賞流程優` for 優化 / 優於), a conjunction or a particle: those and trailing clause marks are dropped (the pairs of
     *  [TAIL_BLOCK] are whole words and stay). Never empties the title below two characters. */
    fun trimTail(t: String): String {
        val c = t.codePoints().toArray()
        var n = c.size
        while (n > 2) {
            val x = c[n - 1]
            val pair = String(intArrayOf(c[n - 2], x), 0, 2)
            val drop = x in TAIL_MARKS || (x in TAIL_DANGLE && isHan(c[n - 2]) && pair !in TAIL_BLOCK) || isGap(x)
            if (drop) n-- else break
        }
        return if (n == c.size) t else String(c, 0, n)
    }
    private val TAIL_MARKS = "，、；：,;:".codePoints().toArray().toSet()
    private val TAIL_DANGLE = "優針按依透與及並暨的之".codePoints().toArray().toSet()
    private val TAIL_BLOCK = setOf("最優", "擇優", "卓優", "指針", "方針", "秒針", "時針", "分針", "打針", "磁針", "參與", "給與", "涉及", "普及",
        "提及", "顧及", "波及", "目的", "標的", "有的", "別的", "總之", "反之", "之之", "的的")

    /** Minutes: stray Hangul / Kana letters out, spaces between two Han characters out (no de-duplication: prose has
     *  more legitimate reduplications than a title). Line breaks are kept. */
    fun prose(t: String): String = if (!isChinese(t)) t else joinHan(stripForeign(t))

    fun isHan(c: Int) = c in 0x3400..0x9FFF || c in 0xF900..0xFAFF || c in 0x20000..0x2FFFF
    private fun isForeign(c: Int) = c in 0xAC00..0xD7A3 || c in 0x1100..0x11FF || c in 0x3130..0x318F ||
        c in 0x3041..0x3096 || c in 0x30A1..0x30FA
    private fun isGap(c: Int) = c == 0x20 || c == 0x3000

    fun isChinese(t: String): Boolean {
        var han = 0; var foreign = 0
        t.codePoints().forEach { if (isHan(it)) han++ else if (isForeign(it)) foreign++ }
        return han > 0 && foreign * 10 <= han
    }

    private fun stripForeign(t: String): String {
        val c = t.codePoints().toArray()
        if (c.none(::isForeign)) return t
        val out = c.filterNot(::isForeign).toIntArray()
        return String(out, 0, out.size)
    }

    /** Runs of spaces (U+0020 / U+3000) with a Han character on both sides removed. */
    private fun joinHan(t: String): String {
        val c = t.codePoints().toArray()
        val out = ArrayList<Int>(c.size)
        var i = 0
        while (i < c.size) {
            if (isGap(c[i])) {
                var j = i
                while (j < c.size && isGap(c[j])) j++
                if (!(out.isNotEmpty() && isHan(out.last()) && j < c.size && isHan(c[j]))) for (k in i until j) out.add(c[k])
                i = j
            } else { out.add(c[i]); i++ }
        }
        return if (out.size == c.size) t else String(out.toIntArray(), 0, out.size)
    }

    private fun collapseDoubles(t: String, minutes: String): String {
        val c = t.codePoints().toArray()
        val out = ArrayList<Int>(c.size)
        for (x in c) {
            if (out.isNotEmpty() && out.last() == x && isHan(x)) {
                val pair = String(intArrayOf(x, x), 0, 2)
                if (pair !in REDUP && !minutes.contains(pair)) continue
            }
            out.add(x)
        }
        return if (out.size == c.size) t else String(out.toIntArray(), 0, out.size)
    }

    /** Han characters a title may legitimately write twice in a row (繁體 and 简体 forms). */
    val REDUP: Set<String> = (
        "常常 天天 人人 謝謝 谢谢 漸漸 渐渐 慢慢 看看 試試 试试 剛剛 刚刚 往往 紛紛 纷纷 偏偏 僅僅 仅仅 個個 个个 一一 處處 处处 " +
        "時時 时时 年年 月月 日日 家家 事事 步步 層層 层层 輕輕 轻轻 好好 多多 早早 稍稍 默默 明明 大大 小小 滿滿 满满 統統 统统 " +
        "恰恰 屢屢 屡屡 頻頻 频频 種種 种种 樣樣 样样 件件 條條 条条 項項 项项 次次 點點 点点 分分 秒秒 久久 遲遲 迟迟 代代 源源 " +
        "井井 津津 堂堂 彬彬 匆匆 爸爸 媽媽 妈妈 哥哥 姐姐 弟弟 妹妹 寶寶 宝宝 星星 哈哈 嘻嘻 平平 生生 世世 節節 节节 聲聲 声声 " +
        "高高 長長 长长 深深 遠遠 远远 緩緩 缓缓 悄悄 靜靜 静静 淡淡 足足 整整 白白 區區 区区 每每 頭頭 头头 面面 洋洋 熊熊 " +
        "亭亭 楚楚 落落 濟濟 济济 赫赫 鼎鼎 蒸蒸 欣欣 勃勃 綿綿 绵绵 隆隆 重重 層層 茫茫 冉冉 翩翩 姍姍 姗姗 喃喃 嘖嘖 啧啧"
        ).split(' ').filter { it.isNotEmpty() }.toSet()
}
