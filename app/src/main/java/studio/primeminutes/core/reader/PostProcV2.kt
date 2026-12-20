package studio.primeminutes.core.reader

import studio.primeminutes.core.reader.RestartGuard.WS

/**
 * The post-processing of SamplerProfile v2.1 (`postproc: "v2nocap"`, Prime6 v2 Option C RC2): `merge6.py` per part, then
 * `postproc_v2.py` `merge_meeting` without its character ceiling — a single part of up to 2400 body characters is kept
 * verbatim with its lists flattened into prose, several parts are joined with their 決定 / 待辦 lists merged. Line for line
 * ports (Python's `\s` / `\d`, `str.strip`, `re.M` with `\n` as the only line end); nothing else touches the text (the
 * timestamp repair and the punctuation tidy of [OnePass.cleanPart] are not part of it).
 */
object PostProcV2 {
    /** nl_util.HEAD (merge6.py): a list heading, `#`s required. */
    private val HEAD_M6 = Regex("(?md)^$WS*#+$WS*(決定|待辦)[^\\n]*$")
    /** postproc_v2.HEAD / v5_budget_merge.HEAD: the `#`s optional. */
    private val HEAD = Regex("(?md)^$WS*(?:#+$WS*)?(決定|待辦)[^\\n]*$")
    private val BULLET = Regex("(?d)^$WS*(?:[-*•](?![-*•])|\\p{Nd}+[.、)](?!\\p{Nd}))$WS*(.*\\S)$WS*$")
    private val ANCHOR = Regex("$WS*\\[[\\p{Nd}:, ]+\\]")
    private val BLANKS = Regex("\\n{3,}")
    private val EMPTY_HEADING = Regex("(?md)^#+$WS*(?:決定|待辦)$WS*\\n(?=$WS*(?:#|\\z))")
    private val WS_RUN = Regex(WS)
    const val BYPASS_MAX = 2400

    private fun cp(s: String) = s.codePointCount(0, s.length)

    /** `merge6.py` on one part's summary: more than [maxTopics] `## ` sections are merged, the adjacent pair with the shortest
     *  combined body first (the earliest on a tie), titles joined with [join], paragraphs one per line. */
    fun merge6(prose: String, maxTopics: Int = 6, join: String = "；"): String {
        val k = HEAD_M6.find(prose)
        val head = if (k != null) prose.substring(0, k.range.first) else prose
        val tail = if (k != null) prose.substring(k.range.first) else ""
        val pre = ArrayList<String>()
        val titles = ArrayList<String>(); val bodies = ArrayList<MutableList<String>>()
        for (l in head.split("\n")) {
            if (l.startsWith("## ")) { titles.add(RestartGuard.pyStrip(l.substring(3))); bodies.add(ArrayList()) }
            else if (bodies.isNotEmpty()) bodies.last().add(l)
            else pre.add(l)
        }
        if (titles.size <= maxTopics) return prose
        val len = { b: List<String> -> cp(WS_RUN.replace(b.joinToString(""), "")) }
        while (titles.size > maxTopics) {
            var best = 1
            for (j in 2 until titles.size) if (len(bodies[j - 1]) + len(bodies[j]) < len(bodies[best - 1]) + len(bodies[best])) best = j
            val a = best - 1
            val body = bodies[a].filter { RestartGuard.pyStrip(it).isNotEmpty() } + bodies[best].filter { RestartGuard.pyStrip(it).isNotEmpty() }
            titles[a] = titles[a] + join + titles[best]
            bodies[a] = (body + "").toMutableList()
            titles.removeAt(best); bodies.removeAt(best)
        }
        val h = pre.joinToString("\n") + (if (pre.isNotEmpty()) "\n" else "") +
            titles.indices.joinToString("\n") { "## " + titles[it] + "\n" + bodies[it].joinToString("\n") }
        return RestartGuard.pyRstrip(h) + "\n" + (if (tail.isNotEmpty()) "\n$tail" else "")
    }

    /** `body_chars`: the text before the first list heading, anchors and whitespace out. */
    fun bodyChars(text: String): Int {
        val m = HEAD.find(text)
        val body = if (m != null) text.substring(0, m.range.first) else text
        return cp(WS_RUN.replace(ANCHOR.replace(body, ""), ""))
    }

    /** `flatten_lists`: bullet / number prefixes removed, consecutive items joined as prose (`；` between, `。` at the end). */
    fun flattenLists(text: String): String {
        val lines = text.split("\n")
        val out = ArrayList<String>()
        var i = 0
        val n = lines.size
        while (i < n) {
            if (BULLET.find(lines[i]) == null) { out += lines[i]; i++; continue }
            val items = ArrayList<String>()
            var j = i
            while (j < n) {
                val mm = BULLET.find(lines[j])
                if (mm != null) { items += RestartGuard.pyStrip(mm.groupValues[1]); j++ }
                else if (RestartGuard.pyStrip(lines[j]).isEmpty() && j + 1 < n && BULLET.find(lines[j + 1]) != null) j++
                else break
            }
            val kept = items.filter { it != "無" && it != "无" }
            if (kept.isNotEmpty()) out += kept.joinToString("；") { x -> x.trimEnd { it in "。；;,， " } } + "。"
            i = j
        }
        val res = RestartGuard.pyRstrip(BLANKS.replace(out.joinToString("\n"), "\n\n")) + "\n"
        return RestartGuard.pyRstrip(EMPTY_HEADING.replace(res, "")) + "\n"
    }

    /** `split_lists`: the body and the `-` items of each list section (an empty `- 無` item is left out). */
    private fun splitLists(prose: String): Pair<String, Map<String, List<String>>> {
        val m = HEAD.findAll(prose).toList()
        if (m.isEmpty()) return RestartGuard.pyStrip(prose) to emptyMap()
        val body = RestartGuard.pyStrip(prose.substring(0, m[0].range.first))
        val lists = LinkedHashMap<String, MutableList<String>>()
        for ((j, h) in m.withIndex()) {
            val seg = prose.substring(h.range.last + 1, if (j + 1 < m.size) m[j + 1].range.first else prose.length)
            lists.getOrPut(h.groupValues[1]) { ArrayList() } += seg.lines().map { RestartGuard.pyStrip(it) }
                .filter { it.startsWith("-") && it != "- 無" && it != "-無" }
        }
        return body to lists
    }

    /** `merge_meeting(part_proses, cap=False)`: the parts' [merge6]d summaries as the meeting's minutes. */
    fun mergeMeeting(parts: List<String>): String {
        if (parts.size == 1 && bodyChars(parts[0]) <= BYPASS_MAX) return flattenLists(parts[0])
        val bodies = ArrayList<String>()
        val lists = linkedMapOf("決定" to ArrayList<String>(), "待辦" to ArrayList<String>())
        for (p in parts) {
            val (b, l) = splitLists(p)
            bodies += b
            for ((key, acc) in lists) acc += (l[key] ?: emptyList()).filter { it !in acc }
        }
        val prose = bodies.joinToString("\n\n") + lists.entries.joinToString("") { (key, v) -> "\n\n## $key\n\n" + (if (v.isNotEmpty()) v.joinToString("\n") else "- 無") }
        return flattenLists(prose)
    }

    /** One part's reply as the reference's `prose`: the plan line off, `strip()`, then [merge6]. Returns (plan, prose). */
    fun partProse(raw: String, maxTopics: Int, join: String): Pair<String?, String> {
        val (plan, body) = RestartGuard.splitPlan(RestartGuard.pyStrip(raw))
        return plan to merge6(body, maxTopics, join)
    }
}
