package studio.primeminutes.core.reader

import studio.primeminutes.core.events.SummaryPhase

/**
 * Deterministic stateful sanitizer for streaming LLM summary tokens.
 *
 * Responsibilities:
 * 1. `<plan>...</plan>` and partial tag prefix gating (`AWAITING_START -> IN_PLAN -> IN_BODY`),
 *    emitting [SummaryPhase.STRUCTURING] without leaking planning tokens, plus a 600-char `## `
 *    safety valve for unclosed `<plan>` tags.
 * 2. Untagged-plan prefix filtering so valid headings (`#`), bullets (`- `, `* `), or prose
 *    transition cleanly to `IN_BODY`.
 * 3. 16-char tail holdback buffer for boundary-safe `\bS(\d+)\b` speaker resolution and incomplete
 *    `[mm:ss]` / `[[k]]` citation holdback.
 * 4. Clause-level `zh-CN` OpenCC conversion on settled clauses.
 * 5. Non-mutating inline markdown auto-closure (`**`, `*`, `` ` ``) on `activeTail` for display.
 * 6. Splitting on `\n\n` into immutable `settledBlocks` + `activeTail`, throttled at 75ms (OLED)
 *    or 1200ms / sentence boundary (E-ink).
 */
class SummaryStreamSanitizer(
    private val partIndex: Int = 1,
    private val totalPartsEst: Int = 1,
    private val speakerRefs: Map<Int, String> = emptyMap(),
    private val convertSimplified: ((String) -> String)? = null,
    private val isEink: Boolean = false,
    private val stopToken: String? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onPhase: (SummaryPhase) -> Unit = {},
    private val onPartialBlock: (partIndex: Int, settledBlocks: List<String>, activeTail: String, decodedChars: Int) -> Unit = { _, _, _, _ -> },
) {
    enum class State {
        AWAITING_START,
        IN_PLAN,
        IN_BODY,
    }

    data class Snapshot(
        val partIndex: Int,
        val settledBlocks: List<String>,
        val activeTail: String,
        val fullCleanText: String,
        val decodedChars: Int,
    )

    var state: State = State.AWAITING_START
        private set

    var decodedChars: Int = 0
        private set

    private val rawPreamble = StringBuilder()
    private val pendingHoldback = StringBuilder()
    private val openCcClauseBuffer = StringBuilder()
    private val bodyBuffer = StringBuilder()

    private var structuringEmitted = false
    private var writingEmitted = false
    private var stoppedAtEndToken = false
    private var lastEmitMs = 0L
    private var lastEmittedBodyLen = 0

    fun resumeContinuation() {
        stoppedAtEndToken = false
    }

    fun onToken(piece: String) {
        if (piece.isEmpty() || stoppedAtEndToken) return
        decodedChars += piece.length

        when (state) {
            State.AWAITING_START -> {
                rawPreamble.append(piece)
                processAwaitingStart()
            }
            State.IN_PLAN -> {
                rawPreamble.append(piece)
                processInPlan()
            }
            State.IN_BODY -> {
                appendBodyRaw(piece)
                maybeEmit(force = false)
            }
        }
    }

    /**
     * Drains all holdback and clause buffers and emits the final [Snapshot] for this part.
     */
    fun flush(): Snapshot {
        if (state == State.IN_PLAN) {
            // If stream ended inside an unclosed <plan>, check for ## safety valve
            val str = rawPreamble.toString()
            val h2Idx = str.indexOf("## ")
            if (h2Idx >= 0) {
                state = State.IN_BODY
                appendBodyRaw(str.substring(h2Idx))
            }
            rawPreamble.clear()
        } else if (state == State.AWAITING_START && rawPreamble.isNotEmpty()) {
            val str = rawPreamble.toString().trimStart()
            if (str.isNotEmpty() && !isPlanPrefix(str) && !str.startsWith("<plan")) {
                state = State.IN_BODY
                appendBodyRaw(str)
            }
            rawPreamble.clear()
        }

        if (pendingHoldback.isNotEmpty()) {
            val resolved = resolveSpeakers(pendingHoldback.toString())
            pendingHoldback.clear()
            pushToOpenCcOrBody(resolved, flushAll = true)
        } else if (openCcClauseBuffer.isNotEmpty()) {
            pushToOpenCcOrBody("", flushAll = true)
        }

        val snap = buildSnapshot()
        if (snap.settledBlocks.isNotEmpty() || snap.activeTail.isNotEmpty()) {
            onPartialBlock(partIndex, snap.settledBlocks, snap.activeTail, decodedChars)
        }
        return snap
    }

    private fun processAwaitingStart() {
        val trimmed = rawPreamble.toString().trimStart()
        if (trimmed.isEmpty()) return

        // Check for partial <plan> tag prefix or split untagged plan prefix ("Pl", "Out") at start
        if (isPartialPlanTagPrefix(trimmed) || isPartialUntaggedPlanPrefix(trimmed)) {
            emitStructuringOnce()
            return
        }

        if (trimmed.startsWith("<plan")) {
            state = State.IN_PLAN
            emitStructuringOnce()
            processInPlan()
            return
        }

        // Untagged plan-line guard (e.g. "Plan:" / "Outline:" before first valid body line)
        val firstNewline = trimmed.indexOf('\n')
        if (isUntaggedPlanLine(trimmed)) {
            emitStructuringOnce()
            if (firstNewline >= 0) {
                val rest = trimmed.substring(firstNewline + 1)
                rawPreamble.clear()
                rawPreamble.append(rest)
                processAwaitingStart()
            }
            return
        }

        // Valid body start: heading, bullet, or prose
        state = State.IN_BODY
        rawPreamble.clear()
        emitWritingOnce()
        appendBodyRaw(trimmed)
        maybeEmit(force = false)
    }

    private fun processInPlan() {
        val str = rawPreamble.toString()
        val closeTag = "</plan>"
        val closeIdx = str.indexOf(closeTag)
        if (closeIdx >= 0) {
            val after = str.substring(closeIdx + closeTag.length).trimStart()
            rawPreamble.clear()
            state = State.IN_BODY
            emitWritingOnce()
            if (after.isNotEmpty()) {
                appendBodyRaw(after)
                maybeEmit(force = false)
            }
            return
        }

        // 600-char safety valve: if <plan> is unclosed and a ## heading appears, close plan state
        if (str.length >= 600) {
            val h2Idx = str.indexOf("## ")
            if (h2Idx >= 0) {
                val after = str.substring(h2Idx)
                rawPreamble.clear()
                state = State.IN_BODY
                emitWritingOnce()
                appendBodyRaw(after)
                maybeEmit(force = false)
            }
        }
    }

    private fun appendBodyRaw(text: String) {
        if (text.isEmpty() || stoppedAtEndToken) return
        pendingHoldback.append(text)

        var buf = pendingHoldback.toString()
        val endTok = stopToken?.takeIf { it.isNotEmpty() }
        if (endTok != null) {
            val stopIdx = buf.indexOf(endTok)
            if (stopIdx >= 0) {
                stoppedAtEndToken = true
                val beforeStop = buf.substring(0, stopIdx)
                pendingHoldback.clear()
                if (beforeStop.isNotEmpty()) {
                    pushToOpenCcOrBody(resolveSpeakers(beforeStop), flushAll = true)
                }
                return
            }
        }

        val holdCount = computeHoldbackLength(buf, endTok)
        val safeEnd = (buf.length - holdCount).coerceAtLeast(0)
        if (safeEnd > 0) {
            val safeChunk = buf.substring(0, safeEnd)
            pendingHoldback.delete(0, safeEnd)
            val resolved = resolveSpeakers(safeChunk)
            pushToOpenCcOrBody(resolved, flushAll = false)
        }
    }

    private fun computeHoldbackLength(buf: String, endTok: String? = null): Int {
        if (buf.isEmpty()) return 0
        // 1. Hold trailing \bS\d*$ (e.g. "S", "S1", "S12")
        val speakerMatch = TRAILING_SPEAKER_REGEX.find(buf)
        val speakerHold = speakerMatch?.value?.length ?: 0

        // 2. Hold trailing incomplete [mm:ss] or [[k]] citation (up to 16 chars)
        val citationMatch = TRAILING_CITATION_REGEX.find(buf)
        val citationHold = citationMatch?.value?.length ?: 0

        // 3. Hold trailing partial prefix of stopToken
        var stopHold = 0
        if (endTok != null && endTok.length > 1) {
            val maxCheck = minOf(buf.length, endTok.length - 1)
            for (len in maxCheck downTo 1) {
                if (buf.endsWith(endTok.substring(0, len))) {
                    stopHold = len
                    break
                }
            }
        }

        return maxOf(speakerHold, citationHold, stopHold).coerceAtMost(MAX_HOLDBACK_CHARS)
    }

    private fun resolveSpeakers(text: String): String {
        if (speakerRefs.isEmpty()) return text
        return SPEAKER_REF_REGEX.replace(text) { match ->
            val id = match.groupValues[1].toIntOrNull()
            val name = if (id != null) speakerRefs[id] else null
            name ?: match.value
        }
    }

    private fun pushToOpenCcOrBody(text: String, flushAll: Boolean) {
        val converter = convertSimplified
        if (converter == null) {
            bodyBuffer.append(text)
            return
        }
        openCcClauseBuffer.append(text)
        if (flushAll) {
            if (openCcClauseBuffer.isNotEmpty()) {
                bodyBuffer.append(converter(openCcClauseBuffer.toString()))
                openCcClauseBuffer.clear()
            }
            return
        }

        // Flush on clause boundary (，, 。, ；, ：, \n, ASCII punctuation) or every 12 CJK / 24 non-CJK chars
        val buf = openCcClauseBuffer.toString()
        var lastBoundary = -1
        var cjkCount = 0
        var nonCjkCount = 0
        for (i in buf.indices) {
            val ch = buf[i]
            if (ch == '，' || ch == '。' || ch == '；' || ch == '：' || ch == '\n' ||
                ch == ',' || ch == '.' || ch == ';' || ch == ':' || ch == '!' || ch == '?'
            ) {
                lastBoundary = i + 1
                cjkCount = 0
                nonCjkCount = 0
            } else if (isCjk(ch)) {
                cjkCount++
                if (cjkCount >= 12) {
                    lastBoundary = i + 1
                    cjkCount = 0
                    nonCjkCount = 0
                }
            } else {
                nonCjkCount++
                if (nonCjkCount >= 24) {
                    lastBoundary = i + 1
                    cjkCount = 0
                    nonCjkCount = 0
                }
            }
        }
        if (lastBoundary > 0) {
            val ready = buf.substring(0, lastBoundary)
            bodyBuffer.append(converter(ready))
            openCcClauseBuffer.delete(0, lastBoundary)
        }
    }

    private fun maybeEmit(force: Boolean) {
        if (bodyBuffer.isEmpty()) return
        if (!force && bodyBuffer.length == lastEmittedBodyLen) return
        val now = clockMs()
        val throttleMs = if (isEink) EINK_THROTTLE_MS else OLED_THROTTLE_MS
        val elapsed = now - lastEmitMs
        val hasSentenceBoundary = isEink && endsWithSentenceBoundary(bodyBuffer)
        if (!force && elapsed < throttleMs && !hasSentenceBoundary) return

        lastEmitMs = now
        lastEmittedBodyLen = bodyBuffer.length
        val snap = buildSnapshot()
        onPartialBlock(partIndex, snap.settledBlocks, snap.activeTail, decodedChars)
    }

    private fun buildSnapshot(): Snapshot {
        val full = bodyBuffer.toString()
        val parts = full.split("\n\n")
        val settled = if (parts.size > 1) parts.dropLast(1).filter { it.isNotEmpty() } else emptyList()
        val rawTail = parts.lastOrNull() ?: ""
        val safeTail = closeUnbalancedInlineMarkdown(rawTail)
        return Snapshot(
            partIndex = partIndex,
            settledBlocks = settled,
            activeTail = safeTail,
            fullCleanText = full,
            decodedChars = decodedChars,
        )
    }

    private fun emitStructuringOnce() {
        if (!structuringEmitted) {
            structuringEmitted = true
            onPhase(SummaryPhase.STRUCTURING)
        }
    }

    private fun emitWritingOnce() {
        if (!writingEmitted) {
            writingEmitted = true
            onPhase(SummaryPhase.WRITING_SUMMARY)
        }
    }

    companion object {
        private const val MAX_HOLDBACK_CHARS = 16
        private const val OLED_THROTTLE_MS = 75L
        private const val EINK_THROTTLE_MS = 1200L

        private val TRAILING_SPEAKER_REGEX = Regex("""\bS\d*$""")
        private val TRAILING_CITATION_REGEX = Regex("""\[[\d:\[\]]{0,15}$""")
        private val SPEAKER_REF_REGEX = Regex("""\bS(\d+)\b""")

        private fun isPartialPlanTagPrefix(s: String): Boolean =
            s == "<" || s == "<p" || s == "<pl" || s == "<pla" || s == "<plan"

        private fun isPlanPrefix(s: String): Boolean =
            isPartialPlanTagPrefix(s) || s.startsWith("<plan")

        private val UNTAGGED_PLAN_PREFIXES = listOf(
            "plan:", "outline:",
            "# 計畫：", "# 計畫:", "#計畫：", "#計畫:", "計畫：", "計畫:",
            "# 計劃：", "# 計劃:", "#計劃：", "#計劃:", "計劃：", "計劃:",
            "# 计划：", "# 计划:", "#计划：", "#计划:", "计划：", "计划:"
        )

        private fun isUntaggedPlanLine(s: String): Boolean {
            val lower = s.trimStart().lowercase()
            return UNTAGGED_PLAN_PREFIXES.any { lower.startsWith(it) }
        }

        private fun isPartialUntaggedPlanPrefix(s: String): Boolean {
            val lower = s.trimStart().lowercase()
            if (lower.isEmpty()) return false
            return UNTAGGED_PLAN_PREFIXES.any { it.startsWith(lower) && lower != it }
        }

        private fun isCjk(ch: Char): Boolean {
            val code = ch.code
            return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF
        }

        private fun endsWithSentenceBoundary(sb: CharSequence): Boolean {
            if (sb.isEmpty()) return false
            val last = sb[sb.length - 1]
            return last == '.' || last == '。' || last == '!' || last == '?' || last == '！' || last == '？' || last == '\n'
        }

        /**
         * Virtually auto-closes unbalanced `**`, `*`, and `` ` `` on [tail] for display only.
         */
        fun closeUnbalancedInlineMarkdown(tail: String): String {
            if (tail.isEmpty()) return tail
            val sb = StringBuilder(tail)
            // Count backticks
            val backticks = tail.count { it == '`' }
            if (backticks % 2 == 1) sb.append('`')

            // Count ** pairs
            var i = 0
            var boldCount = 0
            var italicCount = 0
            while (i < tail.length) {
                if (i + 1 < tail.length && tail[i] == '*' && tail[i + 1] == '*') {
                    boldCount++
                    i += 2
                } else if (tail[i] == '*') {
                    // Ignore bullet "* " at line start
                    val atLineStart = i == 0 || tail[i - 1] == '\n'
                    val followedBySpace = i + 1 < tail.length && tail[i + 1] == ' '
                    if (!(atLineStart && followedBySpace)) {
                        italicCount++
                    }
                    i++
                } else {
                    i++
                }
            }
            if (boldCount % 2 == 1) sb.append("**")
            if (italicCount % 2 == 1) sb.append('*')
            return sb.toString()
        }
    }
}
