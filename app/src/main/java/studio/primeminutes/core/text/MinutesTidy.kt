package studio.primeminutes.core.text

/**
 * Deterministic repairs of the one-pass minutes after the post-processing (item 245, Prime Minutes 0.59.2), applied per part
 * after merge6 so the RC2 Gate A replay (raw / plan / prose) is unaffected. Integer-only code-point scans (no regex, no
 * floating point, no locale), so Android and iOS (`MinutesTidy` in `ModelCard.swift`) give the same bytes; shared vectors in
 * `minutes_tidy_vectors.json`.
 *
 *  - [dedup]: a sentence that repeats one of an earlier section (AMI IS1009c: `## 功能性細節` rewrote `## 介面設計重點`
 *    [3:56]–[5:34] with synonyms) is dropped. Same sentence = Jaccard of their Han bigram sets (integer cross-multiplication)
 *    >= 28 % when they cite the same `[m:ss]`, >= 40 % when their anchors are at most 12 s apart, >= 60 % otherwise; both
 *    need >= 4 bigrams. Inside one section only the 60 % rule applies. `## 決定` / `## 待辦` sections are never touched
 *    (they restate the prose by design). A section left with no sentence loses its heading; one left with a single sentence
 *    is folded into the section before it (its heading dropped), so a duplicated topic does not stay as a stub.
 *  - [quotes]: “…” around Chinese text becomes 「…」 (Taiwan usage); a quote without a Han character is left alone.
 */
object MinutesTidy {
    private const val J_SAME_TS = 28
    private const val J_NEAR_TS = 40
    private const val J_ANY = 60
    private const val NEAR_S = 12
    private const val MIN_BIGRAMS = 4

    fun isHan(c: Int) = c in 0x3400..0x9FFF || c in 0xF900..0xFAFF || c in 0x20000..0x2FFFF
    private fun isEnd(c: Int) = c == '。'.code || c == '！'.code || c == '？'.code

    /** One sentence: its exact text, sorted distinct Han bigrams, and the seconds of its `[m:ss]` / `[h:mm:ss]` anchors. */
    private class Sent(val text: String, val bigrams: LongArray, val ts: IntArray)

    private fun cps(s: String): IntArray = s.codePoints().toArray()
    private fun str(c: IntArray, from: Int, to: Int) = String(c, from, to - from)

    /** Anchors `[d:dd]` / `[d:dd:dd]` (1-3 leading digits) as seconds, in order. */
    fun anchors(s: String): IntArray {
        val c = cps(s)
        val out = ArrayList<Int>()
        var i = 0
        while (i < c.size) {
            if (c[i] == '['.code) {
                var j = i + 1
                var groups = 0; var digits = 0; var ok = true
                while (j < c.size && c[j] != ']'.code) {
                    val x = c[j]
                    if (x in '0'.code..'9'.code) digits++
                    else if (x == ':'.code) {
                        if (digits == 0 || (groups == 0 && digits > 3) || (groups > 0 && digits != 2)) { ok = false; break }
                        groups++; digits = 0
                    } else { ok = false; break }
                    j++
                }
                if (ok && j < c.size && groups in 1..2 && digits == 2) { out += parseTs(str(c, i + 1, j)); i = j + 1; continue }
            }
            i++
        }
        return out.toIntArray()
    }

    private fun parseTs(a: String): Int { var t = 0; for (p in a.split(':')) t = t * 60 + p.toInt(); return t }

    private fun bigrams(s: String): LongArray {
        val c = cps(s)
        val set = java.util.TreeSet<Long>()
        for (k in 0 until c.size - 1) if (isHan(c[k]) && isHan(c[k + 1])) set += (c[k].toLong() shl 32) or c[k + 1].toLong()
        return set.toLongArray()
    }

    private fun inter(a: LongArray, b: LongArray): Int {
        var i = 0; var j = 0; var n = 0
        while (i < a.size && j < b.size) { if (a[i] == b[j]) { n++; i++; j++ } else if (a[i] < b[j]) i++ else j++ }
        return n
    }

    private fun minGap(a: IntArray, b: IntArray): Int {
        var g = Int.MAX_VALUE
        for (x in a) for (y in b) { val d = if (x > y) x - y else y - x; if (d < g) g = d }
        return g
    }

    /** Whether [cur] repeats [prev] ([sameSection]: only the strict rule). */
    private fun dup(prev: Sent, cur: Sent, sameSection: Boolean): Boolean {
        if (prev.bigrams.size < MIN_BIGRAMS || cur.bigrams.size < MIN_BIGRAMS) return false
        val i = inter(prev.bigrams, cur.bigrams).toLong()
        val u = prev.bigrams.size + cur.bigrams.size - i
        if (u <= 0) return false
        if (i * 100 >= J_ANY * u) return true
        if (sameSection) return false
        val gap = minGap(prev.ts, cur.ts)
        if (gap == 0 && i * 100 >= J_SAME_TS * u) return true
        return gap <= NEAR_S && i * 100 >= J_NEAR_TS * u
    }

    /** [line] as sentences (exact substrings; the text after the last terminator is one too). */
    private fun split(line: String): List<String> {
        val c = cps(line)
        val out = ArrayList<String>()
        var start = 0
        for (k in c.indices) if (isEnd(c[k])) { out += str(c, start, k + 1); start = k + 1 }
        if (start < c.size) out += str(c, start, c.size)
        return out
    }

    private fun blank(s: String) = s.all { it == ' ' || it == '\t' || it == '\u3000' }
    private fun isList(heading: String) = heading.startsWith("決定") || heading.startsWith("待辦") || heading.startsWith("决定") || heading.startsWith("待办")

    private class Section(val heading: String?, val lines: MutableList<String>)

    /** The minutes as sections (the text before the first `## ` heading is a section without heading). */
    private fun sections(text: String): List<Section> {
        val out = ArrayList<Section>()
        var cur = Section(null, ArrayList())
        for (l in text.split('\n')) {
            if (l.startsWith("## ")) { out += cur; cur = Section(l, ArrayList()) } else cur.lines += l
        }
        out += cur
        return out
    }

    private fun sentenceCount(s: Section) = s.lines.sumOf { l -> split(l).count { !blank(it) } }

    /** See the class comment. Returns [text] itself when nothing is dropped. */
    fun dedup(text: String): String {
        val secs = sections(text)
        val seen = ArrayList<Pair<Int, Sent>>()   // section index, sentence
        var changed = false
        val shrunk = HashSet<Int>()
        for ((si, s) in secs.withIndex()) {
            if (s.heading != null && isList(s.heading.removePrefix("## ").trim())) continue
            for (li in s.lines.indices) {
                val parts = split(s.lines[li])
                val kept = StringBuilder()
                var drop = false
                for (p in parts) {
                    if (blank(p)) { kept.append(p); continue }
                    val sent = Sent(p, bigrams(p), anchors(p))
                    if (seen.any { (sj, q) -> dup(q, sent, sj == si) }) { drop = true; continue }
                    seen += si to sent
                    kept.append(p)
                }
                if (drop) {
                    changed = true; shrunk += si
                    s.lines[li] = kept.toString().trimStart(' ', '\u3000')
                }
            }
        }
        if (!changed) return text
        // Headings left without a sentence go; a shrunk section left with one sentence joins the previous section.
        val out = ArrayList<Section>()
        for ((si, s) in secs.withIndex()) {
            val n = sentenceCount(s)
            if (s.heading != null && si in shrunk && n == 0) continue
            val prev = out.lastOrNull()
            if (s.heading != null && si in shrunk && n == 1 && prev?.heading != null && !isList(prev.heading.removePrefix("## ").trim())) {
                val body = s.lines.filter { !blank(it) }.joinToString("")
                val last = prev.lines.indexOfLast { !blank(it) }
                if (last >= 0) prev.lines[last] = prev.lines[last] + body else prev.lines += body
                continue
            }
            out += s
        }
        val sb = StringBuilder()
        var first = true
        for (s in out) {
            if (s.heading != null) { if (!first) sb.append('\n'); sb.append(s.heading); first = false }
            for (l in s.lines) { if (!first) sb.append('\n'); sb.append(l); first = false }
        }
        // No run of blank lines left by a dropped line.
        val lines = sb.toString().split('\n')
        val res = ArrayList<String>()
        for (l in lines) if (!(blank(l) && res.isNotEmpty() && blank(res.last()))) res += l
        return res.joinToString("\n").trimEnd('\n', ' ')
    }

    /** “…” holding at least one Han character becomes 「…」 (pairs scanned left to right; an unpaired “ is left). */
    fun quotes(text: String): String {
        if (text.indexOf('“') < 0) return text
        val c = cps(text)
        var k = 0
        var changed = false
        while (k < c.size) {
            if (c[k] == 0x201C) {
                var e = k + 1
                while (e < c.size && c[e] != 0x201D && c[e] != 0x201C && c[e] != '\n'.code) e++
                if (e < c.size && c[e] == 0x201D) {
                    var han = false
                    for (m in k + 1 until e) if (isHan(c[m])) { han = true; break }
                    if (han) { c[k] = '「'.code; c[e] = '」'.code; changed = true }
                    k = e + 1; continue
                }
            }
            k++
        }
        return if (changed) String(c, 0, c.size) else text
    }

    /**
     * High-precision Taiwan lexicon fixup run AFTER OpenCC `s2twp` on Traditional Chinese output (item 245, Carbon 3).
     * Longest-match over [TW_LEXICON] with identity guards (e.g. 好消息, 壞消息, 最新消息, 消息人士, 集大成, 積體電路,
     * 質量守恆, 優化). Never rewrites 通過 globally so 表決通過 / 審核通過 / 測試通過 stay intact.
     * Pure code-point scan (no regex, no float, no locale); identical table on iOS (`MinutesTidy.twLexicon`).
     */
    fun twLexicon(text: String): String {
        if (text.isEmpty() || !ZhTidy.isChinese(text)) return text
        val n = text.length
        var sb: StringBuilder? = null
        var i = 0
        while (i < n) {
            var matched = false
            val maxLen = minOf(TW_MAX_KEY, n - i)
            for (len in maxLen downTo 1) {
                val key = text.substring(i, i + len)
                val rep = TW_LEXICON[key]
                if (rep != null) {
                    if (rep != key) {
                        if (sb == null) { sb = StringBuilder(n + 8); sb.append(text, 0, i) }
                        sb.append(rep)
                    } else {
                        sb?.append(key)
                    }
                    i += len
                    matched = true
                    break
                }
            }
            if (!matched) {
                sb?.append(text[i])
                i++
            }
        }
        return sb?.toString() ?: text
    }

    private val TW_LEXICON: Map<String, String> = linkedMapOf(
        // Identity guards (longest-match wins)
        "集大成" to "集大成",
        "積體電路" to "積體電路",
        "好消息" to "好消息",
        "壞消息" to "壞消息",
        "最新消息" to "最新消息",
        "消息人士" to "消息人士",
        "質量守恆" to "質量守恆",
        "優化" to "優化",
        // High-precision TW conversions (observed on 0.59.1 + Carbon 3)
        "遠程程式設計" to "遠端程式設計",
        "遠程控制" to "遠端控制",
        "遠程辦公" to "遠端辦公",
        "遠程連線" to "遠端連線",
        "遠程" to "遠端",
        "用戶友好" to "使用者友善",
        "用戶體驗" to "使用者體驗",
        "用戶介面" to "使用者介面",
        "用戶界面" to "使用者介面",
        "用戶" to "使用者",
        "發送消息" to "傳送訊息",
        "發送訊息" to "傳送訊息",
        "傳遞消息" to "傳遞訊息",
        "收到消息" to "收到訊息",
        "即時消息" to "即時訊息",
        "推播消息" to "推播訊息",
        "語音消息" to "語音訊息",
        "消息佇列" to "訊息佇列",
        "語音識別" to "語音辨識",
        "人臉識別" to "人臉辨識",
        "圖像識別" to "影像辨識",
        "響應速度" to "回應速度",
        "響應時間" to "回應時間",
        "響應" to "回應",
        "集成" to "整合",
        "示例" to "範例",
        "圖像控制" to "畫面控制",
        "丟失" to "遺失",
        "默認" to "預設",
        "交互" to "互動",
        "反饋" to "回饋",
        "質量" to "品質",
    )
    private val TW_MAX_KEY: Int = TW_LEXICON.keys.maxOf { it.length }
}
