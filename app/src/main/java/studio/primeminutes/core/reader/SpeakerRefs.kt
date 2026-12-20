package studio.primeminutes.core.reader

/**
 * The reader model names speakers S1, S2, … — the labels it reads in the transcript lines
 * ([ReaderLane] writes speaker id n as "S{n+1}"; it was fine-tuned on them, so they stay in what it
 * writes and in what is saved). Everything SHOWN or exported names them as the transcript does:
 * "語者 2" / "说话人 2" / "Speaker 2", or the name the user gave. Applied at display time only, so a
 * later rename reaches the summary too.
 */
object SpeakerRefs {
    // An isolated S + number: not inside an ASCII word or code ("S20X", "AS2", "S2B" stay).
    private val REF = Regex("(?<![A-Za-z0-9_])S(\\d{1,2})(?![A-Za-z0-9_])")

    /** [known]: speaker ids present in the transcript, or null to accept any. An S-number with no
     *  such speaker (a model slip) is left as written rather than given an invented name. */
    fun resolve(
        text: String, label: (Int) -> String, known: Set<Int>? = null,
        /** Dresses the name, e.g. `**name**` for the Markdown cards. */
        wrap: (String) -> String = { it },
    ): String =
        REF.replace(text) { m ->
            val id = m.groupValues[1].toInt() - 1
            if (id < 0 || (known != null && id !in known)) return@replace m.value
            val name = label(id)
            // Chinese takes no space before a Chinese name: "而 S1 則" → "而語者 1 則".
            val glued = m.range.first >= 2 && text[m.range.first - 1] == ' ' &&
                isHan(text[m.range.first - 2]) && name.isNotEmpty() && isHan(name[0])
            // A name ending in a digit or a Latin letter ("語者 1", "Speaker 1", "Mary") runs into the
            // Chinese after it: "語者 1將…" → "語者 1 將…", as the spacing of the name itself reads.
            val end = m.range.last + 1
            val spaced = name.isNotEmpty() && name.last().isLetterOrDigit() && !isHan(name.last()) && end < text.length && isHan(text[end])
            (if (glued) "\u0000" else "") + wrap(name) + (if (spaced) " " else "")
        }.replace(" \u0000", "")

    /** A meeting's speakers as [resolve] takes them: label of an id, and the ids present (null: any). */
    class Labels(val label: (Int) -> String, val known: Set<Int>?)

    /**
     * [resolve] for text that cites several meetings (an Ask answer): each S-number belongs to the
     * meeting of the citation that follows it in the text (the last one for a tail after the last
     * citation). [labels] maps a citation match to its meeting's speakers, or null to leave it as is.
     */
    fun resolveCited(text: String, cite: Regex, labels: (MatchResult) -> Labels?): String {
        val cites = cite.findAll(text).toList()
        if (cites.isEmpty() || !REF.containsMatchIn(text)) return text
        val out = StringBuilder()
        var last = 0
        for ((i, m) in cites.withIndex()) {
            out.append(segment(text.substring(last, m.range.first), labels(m)))
            out.append(m.value)
            last = m.range.last + 1
            if (i == cites.lastIndex) out.append(segment(text.substring(last), labels(m)))
        }
        return out.toString()
    }

    private fun segment(t: String, l: Labels?) = if (l == null) t else resolve(t, l.label, l.known)

    private fun isHan(c: Char) = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    // ---- Neutral anonymization for summaries / titles (item 245, Carbon 2) ----
    // Runs at display / export time so stored summaries keep S1/S2 and People-directory speaker renames still apply.
    private val ROLE_PREFIX = Regex(
        """(?<![A-Za-z0-9_./-])S(\d{1,2})\s*(強調|表示|提到|認為|指出|補充|說明|建議|詢問|回應|分享|提出)作為([\u3400-\u9FFF\uF900-\uFAFF]{2,8})([，。；\n])"""
    )
    private val COORD_PAIR = Regex(
        """(?<![A-Za-z0-9_./-])S(\d{1,2})\s*(?:與|和|及|、)\s*S(\d{1,2})(?![A-Za-z0-9._+-])"""
    )
    private val NEUTRAL_REF = Regex("""(?<![A-Za-z0-9_./-])S(\d{1,2})(?![A-Za-z0-9._+-])""")
    private val BAD_PREFIXES = listOf("Galaxy ", "AWS ", "iPhone ", "第", "Q")
    private val UNIT_NOUNS = listOf("階段", "版本", "型號", "賽季", "晶片", "季", "代", "級", "區", "棟")
    private val ACTION_CUES = listOf("明日", "明天", "下週", "下周", "這週", "这周", "將", "将", "會", "会", "負責", "负责", "預計", "预计", "承諾", "承诺", "需", "須", "须")

    private fun isFalsePositive(text: String, start: Int, end: Int): Boolean {
        for (p in BAD_PREFIXES) {
            if (start >= p.length && text.substring(start - p.length, start).equals(p, ignoreCase = (p != "第"))) return true
        }
        var j = end
        while (j < text.length && (text[j] == ' ' || text[j] == '\u3000')) j++
        if (j < text.length) {
            val rest = text.substring(j)
            if (UNIT_NOUNS.any { rest.startsWith(it) }) return true
        }
        return false
    }

    /**
     * Resolve `S1`, `S2`, ... for summaries and titles:
     *  - A speaker with a user-given name ([named] returns non-null) keeps that name.
     *  - Unnamed speakers render with neutral wording (item 245, Carbon 2) instead of `語者 1`:
     *    - `S2強調作為介面設計師，` → `介面設計師強調，`
     *    - `S1與S2` / `S1、S2` / `S1和S2` / `S1及S2` → `與會人員`
     *    - `S1 明日會回覆…` / `S1 將於…` → `一位與會者明日會回覆…` / `一位與會者將於…`
     *    - `S1提到…` → `與會者提到…`
     *  - Guards against product/version false positives (`Galaxy S24`, `AWS S3`, `S1階段`, `S20X`, `S10+`, `v1/S2`).
     */
    fun resolveNeutral(
        text: String,
        named: (Int) -> String?,
        known: Set<Int>? = null,
        wrap: (String) -> String = { it },
    ): String {
        if (!text.contains('S')) return text
        val chinese = studio.primeminutes.core.text.ZhTidy.isChinese(text)
        fun knownId(id: Int) = id >= 0 && (known == null || id in known)
        var s = text
        // 1. "S2強調作為介面設計師，" → "介面設計師強調，" (only when speaker is unnamed)
        if (chinese) {
            s = ROLE_PREFIX.replace(s) { m ->
                val id = m.groupValues[1].toInt() - 1
                if (!knownId(id) || named(id) != null || isFalsePositive(s, m.range.first, m.range.first + 1 + m.groupValues[1].length)) m.value
                else "${m.groupValues[3]}${m.groupValues[2]}${m.groupValues[4]}"
            }
            // 2. "S1與S2" / "S1、S2" / "S1和S2" / "S1及S2" → "與會人員" (only when both unnamed)
            s = COORD_PAIR.replace(s) { m ->
                val id1 = m.groupValues[1].toInt() - 1
                val id2 = m.groupValues[2].toInt() - 1
                if (!knownId(id1) || !knownId(id2) || named(id1) != null || named(id2) != null || isFalsePositive(s, m.range.first, m.range.last + 1)) m.value
                else {
                    val glued = m.range.first >= 2 && s[m.range.first - 1] == ' ' && isHan(s[m.range.first - 2])
                    (if (glued) "\u0000" else "") + "與會人員"
                }
            }.replace(" \u0000", "")
        }
        // 3. Remaining single S\d+ tags
        val sb = StringBuilder(s.length)
        var last = 0
        for (m in NEUTRAL_REF.findAll(s)) {
            val start = m.range.first
            val end = m.range.last + 1
            val id = m.groupValues[1].toInt() - 1
            if (!knownId(id) || isFalsePositive(s, start, end)) {
                sb.append(s, last, end)
                last = end
                continue
            }
            val userName = named(id)
            if (userName != null) {
                val glued = start >= 2 && s[start - 1] == ' ' && isHan(s[start - 2]) && userName.isNotEmpty() && isHan(userName[0])
                sb.append(s, last, if (glued) start - 1 else start)
                sb.append(wrap(userName))
                val spaced = userName.isNotEmpty() && userName.last().isLetterOrDigit() && !isHan(userName.last()) && end < s.length && isHan(s[end])
                if (spaced) sb.append(' ')
                last = end
                continue
            }
            if (!chinese) {
                sb.append(s, last, start)
                sb.append("a participant")
                last = end
                continue
            }
            // Chinese neutral label: action/future cue -> 一位與會者, else 與會者
            var after = end
            while (after < s.length && (s[after] == ' ' || s[after] == '\u3000')) after++
            val rest = s.substring(after)
            val label = if (ACTION_CUES.any { rest.startsWith(it) }) "一位與會者" else "與會者"
            val gluedBefore = start >= 2 && s[start - 1] == ' ' && isHan(s[start - 2])
            val gluedAfter = after > end && after < s.length && isHan(s[after])
            sb.append(s, last, if (gluedBefore) start - 1 else start)
            sb.append(label)
            last = if (gluedAfter) after else end
        }
        sb.append(s, last, s.length)
        return sb.toString()
    }
}
