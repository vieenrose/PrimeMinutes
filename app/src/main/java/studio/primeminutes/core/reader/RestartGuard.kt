package studio.primeminutes.core.reader

import org.json.JSONObject

/**
 * The one-pass restart guard (`restart_guard v1`, Sloth/Opus q12 audit 2026-12-17: `restart_guard.py` `guard(mode="v1")`,
 * wired as `onepass_v6_guard.py` `RD_RESTART_GUARD=v1` does). Opt-in per model card (`restart_guard: "v1"`); off
 * (`"none"` or absent) the one-pass lane runs exactly as before.
 *
 * Once a part's summary has as many `## ` topics as its `# 計畫：` plan line announces (`；` + 1, 6 without a plan),
 * what the model writes next is a restart: a `---` / `***` / `___` divider, a bold `**…**` block, a new plan line,
 * or a line whose 8-grams were mostly written already; a `## ` title written twice is a restart at any point. The
 * reply is cut right before the first such line, and the part ends (no min-length extension after a cut).
 *
 * Line-for-line port of the Python: the same regexes with Python's `\s` (str.isspace) and `\d` (Unicode Nd),
 * `str.strip()`, 8-grams over code points; [apply] is `_rg_apply` (plan line kept in front).
 *
 * [Mode.V2_1] is `restart_guard_v2_1.py` (SamplerProfile v2.1, Prime6 v2 Option C RC2, item 164), the guard of the
 * published `sampler_profile.json` (`restart_guard.mode: "v2.1"`): [guardV21]. It never cuts on a divider before the
 * conclusion (a stray divider line is dropped from the kept text; the dividers are banned at decode time), and cuts at
 * the first of: `post_conclusion` (a divider or a bold timestamped title after `## 待辦` / `## 決定`), `replan`,
 * `title_overlap` (4-gram Jaccard >= 0.65 or equal normalised titles), `replay_8gram` (>= 60 % of a line's 8-grams seen,
 * once the plan's topics are written) and `sent_replay` (intra-paragraph loops: 3 consecutive sentences replaying earlier
 * ones, a 5th sentence citing the same anchor with the same 4-character start, or a recap after the plan's topics). The
 * opt-in rules of the reference that are off in the published profile (`ts_wrap`, far / malformed anchors) are not ported.
 */
object RestartGuard {
    enum class Mode { NONE, V1, V2_1 }

    const val KEY = "restart_guard"

    /** A card / sampler_profile.json value: `"v1"`, or `"none"` / empty / null (off). Anything else is refused. */
    fun parseMode(value: String?): Mode = when (value?.trim()) {
        null, "", "none" -> Mode.NONE
        "v1" -> Mode.V1
        "v2.1", "v2_1" -> Mode.V2_1
        else -> error("restart_guard '$value' (supported: v1, v2.1, none)")
    }

    /** A `restart_guard` entry: the string of a card, or the published profile's object (`{"mode": "v2.1", ...}`). */
    private fun modeEntry(o: JSONObject): Mode =
        if (o.isNull(KEY)) Mode.NONE else (o.optJSONObject(KEY)?.let { parseMode(it.optString("mode", "none")) } ?: parseMode(o.getString(KEY)))

    /**
     * The mode a sampler_profile.json-shaped object asks for: its top-level `restart_guard`, else
     * `min_length.restart_guard`; null when it names none (JSON null reads as `none`).
     */
    fun modeOf(o: JSONObject?): Mode? {
        if (o == null) return null
        if (o.has(KEY)) return modeEntry(o)
        val ml = o.optJSONObject("min_length") ?: return null
        if (ml.has(KEY)) return modeEntry(ml)
        return null
    }

    /** [text] as kept, the index of the line cut at (in the body, plan excluded) and why; [reason] null = no cut. */
    data class Cut(val text: String, val line: Int?, val reason: String?)

    // Python's `\s` for str patterns (= str.isspace, checked over every code point on CPython 3.14).
    internal const val WS = "[\\t\\n\\u000B\\f\\r\\u001C-\\u001F \\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]"
    private val DIV = Regex("^$WS*(?:-{3,}|\\*{3,}|_{3,})$WS*$")
    private val BOLD = Regex("^$WS*\\*\\*[^*\\n]{1,40}\\*\\*")
    private val REPLAN = Regex("^$WS*[#*]*$WS*計畫[：:]")
    private val TS = Regex("\\[\\p{Nd}{1,3}(?::\\p{Nd}{2}){1,2}\\]")
    private val PLAN_START = Regex("^$WS*# ?計畫[：:]")
    private val PLAN = Regex("^$WS*(# ?計畫[：:][^\\n]*)\\n+")

    internal fun isPySpace(c: Int): Boolean = when (c) {
        0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x1C, 0x1D, 0x1E, 0x1F, 0x20, 0x85, 0xA0, 0x1680,
        0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        else -> c in 0x2000..0x200A
    }

    /** Python `str.strip()` / `str.rstrip()` (all of these are BMP characters). */
    fun pyStrip(s: String): String = pyRstrip(s).let { r -> var i = 0; while (i < r.length && isPySpace(r[i].code)) i++; r.substring(i) }
    fun pyRstrip(s: String): String { var e = s.length; while (e > 0 && isPySpace(s[e - 1].code)) e--; return s.substring(0, e) }

    /** `norm`: whitespace, `,`, `，`, `、` removed. */
    private fun norm(s: String): String {
        val b = StringBuilder(s.length)
        s.codePoints().forEach { c -> if (!isPySpace(c) && c != ','.code && c != '，'.code && c != '、'.code) b.appendCodePoint(c) }
        return b.toString()
    }

    /** `grams8`: the 8-code-point substrings of the line, anchors and [norm]ed characters out. */
    private fun grams8(s: String): Set<String> {
        val cp = norm(TS.replace(s, "")).codePoints().toArray()
        val out = HashSet<String>()
        for (j in 0 until maxOf(0, cp.size - 7)) out += String(cp, j, 8)
        return out
    }

    /** `split_plan`: (plan line or null, the rest stripped). */
    fun splitPlan(text: String): Pair<String?, String> {
        val m = PLAN.find(text) ?: return null to text
        return m.groupValues[1] to pyStrip(text.substring(m.range.last + 1))
    }

    /** `guard(prose, plan, mode="v1")`: [prose] is the summary body without its plan line. */
    fun guard(prose: String, plan: String?): Cut {
        val nPlan = if (!plan.isNullOrEmpty()) plan.count { it == '；' } + 1 else 6
        val lines = prose.split("\n")
        val titles = ArrayList<String>()
        val seen8 = HashSet<String>()
        var sections = 0
        var pos = 0
        fun cut(i: Int, why: String) = Cut(pyRstrip(prose.substring(0, pos)), i, why)
        for ((i, l) in lines.withIndex()) {
            val s = pyStrip(l)
            if (s.startsWith("## ")) {
                val t = norm(s.substring(3))
                if (t in titles) return cut(i, "dup_title")
                titles += t
                sections++
            }
            if (sections >= nPlan && s.isNotEmpty() && !s.startsWith("## ")) {
                if (DIV.containsMatchIn(s)) return cut(i, "divider")
                if (BOLD.containsMatchIn(s)) return cut(i, "bold_restart")
                if (REPLAN.containsMatchIn(s)) return cut(i, "replan")
                val g = grams8(s)
                if (g.size >= 10 && g.count { it in seen8 }.toDouble() / g.size >= 0.6) return cut(i, "replay_8gram")
            }
            seen8 += grams8(s)
            pos += l.length + 1
        }
        return Cut(prose, null, null)
    }


    // ---- restart_guard_v2_1.py ----------------------------------------------------------------------------------

    private val ANCHOR = Regex("\\[(\\p{Nd}{1,3}(?::\\p{Nd}{2}){1,2})\\]")
    private val BOLD_TS = Regex("^$WS*\\*\\*[^*\\n]+\\*\\*$WS*[(（]\\p{Nd}+:\\p{Nd}+")
    private val TODO_HEAD = Regex("^$WS*#+$WS*(?:待辦|決定)")
    private val SENT_SPLIT = Regex("[^。！？\\n]+[。！？]?")
    private val DANGLING_TITLE = Regex("(?:^|\\n)[ \\t]*##[^\\n]*$")
    private const val SENT_OFFSET = 550
    private const val SENT_RATIO = 0.68
    private const val SENT_SAME_ANCHOR = 5
    private const val SENT_STREAK = 3
    private const val RECAP_CONT = 0.35
    private const val RECAP_STREAK = 2

    /** `g4`: the 4-code-point substrings of the [norm]ed text. */
    private fun grams4(s: String): Set<String> {
        val cp = norm(s).codePoints().toArray()
        val out = HashSet<String>()
        for (j in 0 until maxOf(0, cp.size - 3)) out += String(cp, j, 4)
        return out
    }

    private fun cpLen(s: String) = s.codePointCount(0, s.length)

    /**
     * `sent_loop_cut`: the char offset in line [l] of the first looping sentence, or null; adds the 8-grams of every
     * sentence of the line to [seen8Sents] (and the anchors' 4-grams to [anchorG4]).
     */
    private fun sentLoopCut(l: String, seen8Sents: MutableSet<String>, nPlanOk: Boolean, anchorG4: MutableMap<String, MutableList<Set<String>>>, extraSection: Boolean): Int? {
        val groups = HashMap<Pair<String, String>, Int>()
        var spos = 0
        var run = 0
        var rrunFirst = -1
        var runFirst = -1
        var rrun = 0
        for (m in SENT_SPLIT.findAll(l)) {
            val sent = m.value
            var k = l.indexOf(sent, spos); if (k < 0) k = spos
            spos = k + sent.length
            if (pyStrip(sent).isEmpty()) continue
            val sg = grams8(sent)
            val bad = (nPlanOk || k >= SENT_OFFSET) && sg.size >= 10 && sg.count { it in seen8Sents }.toDouble() / sg.size >= SENT_RATIO
            if (bad) { if (run == 0) runFirst = k; run++ } else run = 0
            if (run >= SENT_STREAK) return runFirst
            val anchors = ANCHOR.findAll(sent).map { it.groupValues[1] }.toSet()
            val pre = norm(TS.replace(sent, "")).let { n -> n.substring(0, n.offsetByCodePoints(0, minOf(4, cpLen(n)))) }
            val sg4 = grams4(TS.replace(sent, ""))
            var recap = false
            if (anchors.isNotEmpty() && sg4.isNotEmpty() && anchors.all { it in anchorG4 }) {
                recap = anchors.all { a -> anchorG4.getValue(a).maxOf { o -> sg4.count { it in o }.toDouble() / sg4.size } >= RECAP_CONT }
            }
            if (recap && extraSection) { if (rrun == 0) rrunFirst = k; rrun++ } else rrun = 0
            for (a in anchors) anchorG4.getOrPut(a) { ArrayList() } += sg4
            if (rrun >= RECAP_STREAK) return rrunFirst
            if (anchors.isNotEmpty() && cpLen(pre) >= 4) {
                for (a in anchors) {
                    val key = a to pre
                    val c = (groups[key] ?: 0) + 1
                    groups[key] = c
                    if (c >= SENT_SAME_ANCHOR) return k
                }
            }
            seen8Sents += sg
        }
        return null
    }

    /** `restart_guard_v2_1.guard(prose, plan)` (no valid timestamps, `ts_wrap` and the opt-in sentence checks off). */
    fun guardV21(prose: String, plan: String?): Cut {
        val nPlan = if (!plan.isNullOrEmpty()) plan.count { it == '；' } + 1 else 6
        val lines = prose.split("\n")
        val titles = ArrayList<Pair<Set<String>, String>>()
        val seen8 = HashSet<String>()
        val seen8Sents = HashSet<String>()
        val anchorG4 = HashMap<String, MutableList<Set<String>>>()
        val keptDiv = HashSet<Int>()
        var sections = 0
        var pos = 0
        var todo = false
        fun cut(i: Int, why: String) = Cut(pyRstrip(prose.substring(0, pos)), i, why)
        for ((i, l) in lines.withIndex()) {
            val s = pyStrip(l)
            if (s.isNotEmpty() && REPLAN.containsMatchIn(s)) return cut(i, "replan")
            if (s.startsWith("## ")) {
                val t = grams4(s.substring(3)); val tn = norm(s.substring(3))
                for ((old, oldn) in titles) {
                    if (t.isNotEmpty() && old.isNotEmpty() && t.count { it in old }.toDouble() / (t.size + old.size - t.count { it in old }) >= 0.65) return cut(i, "title_overlap")
                    if (cpLen(tn) >= 2 && tn == oldn) return cut(i, "title_overlap")
                }
                titles += t to tn; sections++
            }
            if (TODO_HEAD.containsMatchIn(s)) todo = true
            if (todo && s.isNotEmpty() && (DIV.containsMatchIn(s) || BOLD_TS.containsMatchIn(s))) return cut(i, "post_conclusion")
            if (DIV.containsMatchIn(s) && !todo) { keptDiv += i; pos += l.length + 1; continue }   // a stray divider: neither a cut nor counted
            if (s.isNotEmpty() && !s.startsWith("## ") && !DIV.containsMatchIn(s)) {
                val k = sentLoopCut(l, seen8Sents, sections >= nPlan, anchorG4, sections > nPlan)
                if (k != null) return Cut(pyRstrip(DANGLING_TITLE.replace(pyRstrip(prose.substring(0, pos + k)), "")), i, "sent_replay")
            }
            if (sections >= nPlan && s.isNotEmpty() && !s.startsWith("## ")) {
                val g = grams8(s)
                if (g.size >= 10 && g.count { it in seen8 }.toDouble() / g.size >= 0.6) return cut(i, "replay_8gram")
            }
            seen8 += grams8(s); pos += l.length + 1
        }
        val kept = if (keptDiv.isEmpty()) prose else lines.filterIndexed { j, _ -> j !in keptDiv }.joinToString("\n")
        return Cut(kept, null, null)
    }

    // ---- ts_rollback (item 245, Prime Minutes 0.59.2; not part of the reference) -------------------------------------

    /**
     * The timestamp-rollback cut: the offset in [prose] (the body, plan line excluded) of the first sentence that restarts
     * the meeting from its beginning, or null. AMI IS1009c (0.59.1): the last section reached `[9:51]` (the part's last line)
     * and the same paragraph went on with `[0:00]`, `[0:24]`… summarizing the whole meeting a second time.
     *
     * A section is "covered" once one of its anchors reaches the part's end ([tEnd], within 12 % of the part's span or 30 s).
     * In a covered section, a sentence citing an anchor more than 120 s before the section's latest one AND inside the first
     * quarter of the part ([tStart]..[tEnd]) is a restart. Only inside one section: a new `## ` topic may legitimately go
     * back in time (the prompt asks for topics, not chronology). Integer arithmetic; sentences end at 。！？ or a line end.
     */
    fun tsRollback(prose: String, tStart: Int, tEnd: Int): Int? {
        val span = tEnd - tStart
        if (span <= 0) return null
        var secMax = -1
        var covered = false
        var pos = 0
        for (l in prose.split("\n")) {
            if (pyStrip(l).startsWith("## ")) { secMax = -1; covered = false; pos += l.length + 1; continue }
            var k = 0
            while (k < l.length) {
                var e = k
                while (e < l.length && l[e] != '。' && l[e] != '！' && l[e] != '？') e++
                val end = if (e < l.length) e + 1 else e
                val sent = l.substring(k, end)
                for (a in studio.primeminutes.core.text.MinutesTidy.anchors(sent)) {
                    if (covered && a + 120 < secMax && (a - tStart) * 4 <= span) return pos + k
                    if (a > secMax) secMax = a
                    if ((secMax - tStart) * 100 >= span * 88 || secMax + 30 >= tEnd) covered = true
                }
                k = end
            }
            pos += l.length + 1
        }
        return null
    }

    /** [tsRollback] on a whole reply (plan line first): the reply cut before the restart (plan line kept), or no cut. */
    fun cutTsRollback(text: String, tStart: Int, tEnd: Int): Cut {
        val (pl, body) = splitPlan(pyStrip(text))
        val k = tsRollback(body, tStart, tEnd) ?: return Cut(text, null, null)
        val kept = pyRstrip(DANGLING_TITLE.replace(pyRstrip(body.substring(0, k)), ""))
        return Cut((if (pl != null) pl + "\n\n" else "") + kept, null, "ts_rollback")
    }

    /**
     * [tsRollback] while a reply streams: checked each time a sentence or a line completes; the generation stops at the
     * restart (the post-hoc [cutTsRollback] gives the kept text). [inner]: the restart guard it runs after (its stop wins).
     */
    class RollbackOnline(private val inner: GenerationGuard?, private val tStart: Int, private val tEnd: Int, private val prefix: String = "") : GenerationGuard {
        var stopped = false
            private set
        private var checked = 0
        override fun step(text: String): GenerationGuard.Step {
            val st = inner?.step(text) ?: GenerationGuard.Step()
            if (st.stop) return st
            val full = prefix + text
            var last = -1
            for (i in full.length - 1 downTo checked) { val c = full[i]; if (c == '。' || c == '！' || c == '？' || c == '\n') { last = i; break } }
            if (last >= checked) {
                checked = last + 1
                if (cutTsRollback(full.substring(0, last + 1), tStart, tEnd).reason != null) { stopped = true; return GenerationGuard.Step(stop = true) }
            }
            return st
        }
        override fun finish(text: String): String = inner?.finish(text) ?: text
    }

    /** `restart_guard_v2_1.state`: the latest `[m:ss]` cited, whether `## 待辦` / `## 決定` was opened, the `## ` sections. */
    data class State(val maxTs: Int, val todoSeen: Boolean, val sections: Int)

    fun state(prose: String): State {
        var mx = 0; var todo = false; var sec = 0
        for (l in prose.split("\n")) {
            val s = pyStrip(l)
            if (s.startsWith("## ")) sec++
            if (TODO_HEAD.containsMatchIn(s)) todo = true
            for (a in ANCHOR.findAll(l)) mx = maxOf(mx, toSec(a.groupValues[1]))
        }
        return State(mx, todo, sec)
    }

    /** `tosec`: `[h:]m:ss` in seconds. */
    fun toSec(a: String): Int = a.split(":").fold(0) { acc, x -> acc * 60 + x.toInt() }

    /** `_cut2` of onepass_v2_1.py: [text] (a whole reply, plan line first) through [guardV21]; the plan line is put back in
     *  front and, unlike [apply], the text is returned rewritten (stray dividers dropped) even when nothing is cut. */
    fun cutV21(text: String): Cut {
        val (pl, body) = splitPlan(pyStrip(text))
        val c = guardV21(body, pl ?: "")
        return Cut((if (pl != null) pl + "\n\n" else "") + c.text, c.line, c.reason)
    }

    /** `_rg_apply`: [text] (a whole reply, plan line first) cut at its first restart; unchanged without one. */
    fun apply(text: String, mode: Mode = Mode.V1): Cut {
        val (pl, body) = splitPlan(pyStrip(text))
        val c = if (mode == Mode.V2_1) guardV21(body, pl ?: "") else guard(body, pl ?: "")
        if (c.reason == null) return Cut(text, null, null)
        return Cut((if (pl != null) pl + "\n\n" else "") + c.text, c.line, c.reason)
    }

    /**
     * The guard while a reply streams (pass 1): each time a line completes, the reply's complete lines are checked
     * and the generation ends at the first restart (a later token cannot change a complete line, and the cut only
     * keeps earlier lines, so stopping there is what the post-hoc cut of the whole reply gives). [finish] is that
     * post-hoc cut (it also catches a restart on an unterminated last line, and is all a fake engine applies).
     */
    class Online(
        private val mode: Mode = Mode.V1,
        /** Text already written before the generated one (a min-length round continues a reply): the guard sees both. */
        private val prefix: String = "",
        /** [finish] keeps the text as generated (the caller cuts it itself); [cut] is still set. */
        private val keepRaw: Boolean = false,
    ) : GenerationGuard {
        /** The cut [finish] applied, or null. */
        var cut: Cut? = null
            private set
        /** The streaming check ended the generation at a complete line. */
        var stopped = false
            private set
        private var lastNl = -1

        override fun step(text: String): GenerationGuard.Step = step0(prefix + text).also { if (it.stop) stopped = true }

        private fun step0(text: String): GenerationGuard.Step {
            val nl = text.lastIndexOf('\n')
            if (nl > lastNl) {
                lastNl = nl
                val head = text.substring(0, nl + 1)
                // Only the plan line so far: its body is not written yet (the plan regex needs the lines after it), so the
                // plan line would read as a second plan. A complete reply never looks like this.
                if (mode == Mode.V2_1 && pyStrip(head).let { !it.contains('\n') && PLAN_START.containsMatchIn(it) }) return GenerationGuard.Step()
                if (apply(head, mode).reason != null) return GenerationGuard.Step(stop = true)
            }
            return GenerationGuard.Step()
        }

        override fun finish(text: String): String {
            val c = apply(prefix + text, mode)
            if (c.reason == null) return text
            cut = c
            return if (keepRaw) text else c.text.removePrefix(prefix)
        }
    }
}
