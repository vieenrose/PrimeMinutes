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
 * `str.strip()`, 8-grams over code points; [apply] is `_rg_apply` (plan line kept in front). The v2 rules
 * (sentence replay, malformed / far anchors) are not ported: only v1 is a shipping candidate.
 */
object RestartGuard {
    enum class Mode { NONE, V1 }

    const val KEY = "restart_guard"

    /** A card / sampler_profile.json value: `"v1"`, or `"none"` / empty / null (off). Anything else is refused. */
    fun parseMode(value: String?): Mode = when (value?.trim()) {
        null, "", "none" -> Mode.NONE
        "v1" -> Mode.V1
        else -> error("restart_guard '$value' (supported: v1, none)")
    }

    /**
     * The mode a sampler_profile.json-shaped object asks for: its top-level `restart_guard`, else
     * `min_length.restart_guard`; null when it names none (JSON null reads as `none`).
     */
    fun modeOf(o: JSONObject?): Mode? {
        if (o == null) return null
        if (o.has(KEY)) return parseMode(if (o.isNull(KEY)) null else o.getString(KEY))
        val ml = o.optJSONObject("min_length") ?: return null
        if (ml.has(KEY)) return parseMode(if (ml.isNull(KEY)) null else ml.getString(KEY))
        return null
    }

    /** [text] as kept, the index of the line cut at (in the body, plan excluded) and why; [reason] null = no cut. */
    data class Cut(val text: String, val line: Int?, val reason: String?)

    // Python's `\s` for str patterns (= str.isspace, checked over every code point on CPython 3.14).
    private const val WS = "[\\t\\n\\u000B\\f\\r\\u001C-\\u001F \\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]"
    private val DIV = Regex("^$WS*(?:-{3,}|\\*{3,}|_{3,})$WS*$")
    private val BOLD = Regex("^$WS*\\*\\*[^*\\n]{1,40}\\*\\*")
    private val REPLAN = Regex("^$WS*[#*]*$WS*計畫[：:]")
    private val TS = Regex("\\[\\p{Nd}{1,3}(?::\\p{Nd}{2}){1,2}\\]")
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

    /** `_rg_apply`: [text] (a whole reply, plan line first) cut at its first restart; unchanged without one. */
    fun apply(text: String): Cut {
        val (pl, body) = splitPlan(pyStrip(text))
        val c = guard(body, pl ?: "")
        if (c.reason == null) return Cut(text, null, null)
        return Cut((if (pl != null) pl + "\n\n" else "") + c.text, c.line, c.reason)
    }

    /**
     * The guard while a reply streams (pass 1): each time a line completes, the reply's complete lines are checked
     * and the generation ends at the first restart (a later token cannot change a complete line, and the cut only
     * keeps earlier lines, so stopping there is what the post-hoc cut of the whole reply gives). [finish] is that
     * post-hoc cut (it also catches a restart on an unterminated last line, and is all a fake engine applies).
     */
    class Online : GenerationGuard {
        /** The cut [finish] applied, or null. */
        var cut: Cut? = null
            private set
        private var lastNl = -1

        override fun step(text: String): GenerationGuard.Step {
            val nl = text.lastIndexOf('\n')
            if (nl > lastNl) {
                lastNl = nl
                if (apply(text.substring(0, nl + 1)).reason != null) return GenerationGuard.Step(stop = true)
            }
            return GenerationGuard.Step()
        }

        override fun finish(text: String): String {
            val c = apply(text)
            if (c.reason == null) return text
            cut = c
            return c.text
        }
    }
}
