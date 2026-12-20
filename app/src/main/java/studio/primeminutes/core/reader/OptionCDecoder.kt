package studio.primeminutes.core.reader

import studio.primeminutes.core.llm.CtlInfo
import studio.primeminutes.core.llm.DecodeControls
import studio.primeminutes.core.models.ModelCard

/**
 * One part's reply under SamplerProfile v2.1 (Prime6 v2 Option C RC2, item 164): a port of the generation block of
 * `onepass_v2_1.py` (`RD_V2=1`, `RD_RESTART_GUARD=v2`) on the lane's session, with the sampler of the published
 * `sampler_profile.json` (T 0; the engine applies the repeat-penalty exemption, script / divider bans and the dynamic
 * `<eos>` mask: cpp/mfa/decode_ctl.h).
 *
 *  1. Pass 1: the whole reply with the `<eos>` mask on until the BODY (plan line, `[m:ss]` anchors, whitespace out) holds
 *     [OptionC.minProse] characters. Then [RestartGuard.cutV21]: a cut ends the part's reply ("stop"); the guard runs as
 *     each line completes (the generation stops at the first restart; its post-hoc cut is the same text) unless [postHoc].
 *  2. While it stopped below the minimum (anchors and plan excluded, whitespace kept: [OptionC.bodyChars]), up to 2
 *     continuation rounds from the (possibly cut) reply: the `<eos>` mask for the missing characters, `## ` banned once
 *     `## 待辦` / `## 決定` exists or the reply cites a time past 82 % of the part, the meta guard, the guard again. A cut or
 *     a meta hit ends the part. The rounds always run the guard post-hoc (meta guard first, as the reference): bounded by
 *     their token budget max(96, 1.6 * missing + 96).
 *  3. A reply that stopped, was extended and ended on the token budget gets one more 300-token continuation (no mask) so that
 *     it finishes by itself.
 *
 * Every continuation starts from the reply's TEXT re-tokenized, as the reference does for every round (its server tokenizes
 * the rendered prompt): the generated tokens can tokenize differently (two pieces the tokenizer merges), and that changes
 * the logits from there on. The engine recomputes only from the first token that differs.
 */
class OptionCDecoder(
    private val llm: ReaderLlm,
    private val card: ModelCard,
    private val op: ModelCard.OnePassCard,
    /** Run the guard on the whole reply after it ends (the reference's order) instead of as lines complete: the parity run. */
    private val postHoc: Boolean = false,
    /** item 245 engine fixes (rollback guard, EOS unlock, section bound); false = the pre-0.59.2 decode, for the online Gate A parity run. */
    private val carbon: Boolean = true,
) {
    data class Round(val round: Int, val rem: Int, val banSection: Boolean, val maxTs: Int, val newChars: Int, val stop: Boolean, val tokens: IntArray)

    data class Info(
        val minProse: Int, val tEnd: Int,
        val pass1Raw: String, val pass1Tokens: IntArray, val pass1Fin: String, val pass1Ctl: CtlInfo?, val pass1Cut: String?,
        val rounds: List<Round>, val naturalFinish: Boolean, val finalBodyChars: Int, val fin: String, val cut: String?, val metaCut: Boolean,
    )

    var info: Info? = null
        private set

    /**
     * The reply of the part whose prompt is in the session, [partText] its rendered transcript, [known] its line times,
     * [onToken] the streamed pieces, [beforeRound] called before each continuation round. Returns the raw reply (plan line
     * first, no end-of-turn).
     */
    fun decode(partText: String, known: Collection<String>, onToken: (String) -> Unit, beforeRound: () -> Unit = {}): String {
        val end = llm.template.end
        val sampler = card.sampler
        val seed0 = sampler.seed
        val minP = OptionC.minProse(OptionC.cjkChars(partText))
        val tEnd = known.maxOfOrNull { RestartGuard.toSec(it) } ?: 0
        val tStart = known.minOfOrNull { RestartGuard.toSec(it) } ?: 0
        // The card's meta-line regex, compiled `re.M` as the reference's (the shipped one-pass path matches `^` / `$` on the whole text)
        val meta = op.metaCut?.let { Regex(it.pattern, setOf(RegexOption.MULTILINE)) }
        val promptLen = llm.seqLength()

        // ---- pass 1
        val g1 = RestartGuard.Online(RestartGuard.Mode.V2_1, keepRaw = true).takeUnless { postHoc }
        // item 245: the timestamp-rollback guard (a covered section restarting from the meeting's start) runs with it,
        // and the dynamic <eos> mask unlocks once the transcript span is covered (only outside post-hoc Gate A parity).
        val rb1 = if (postHoc || !carbon) null else RestartGuard.RollbackOnline(g1, tStart, tEnd)
        val r1: GenerationGuard? = rb1 ?: g1
        val ctlPass1 = if (postHoc || !carbon) DecodeControls(minP) else DecodeControls(minP, tStart = tStart, tEnd = tEnd)
        val gen1 = llm.generateControlled(op.maxTokens, end, sampler, ctlPass1, emptySet(), r1, seed0, onToken).substringBefore(end)
        val tokens1 = llm.lastTokens
        val ctl1 = llm.lastCtl
        val engineStop = llm.lastStop
        var raw = gen1
        var fin = engineStop || g1?.stopped == true || rb1?.stopped == true   // an online stop is a cut: "stop" as the reference's
        val pass1Fin = if (fin) "stop" else "length"
        var cut: String? = null
        val c1 = RestartGuard.cutV21(raw)
        if (c1.reason != null) { fin = true; cut = "pass1:${c1.reason}" }
        raw = if (c1.reason != null || RestartGuard.pyStrip(c1.text) != RestartGuard.pyStrip(raw)) c1.text else raw
        // A restart from the meeting's start ends the part: no continuation round (it would restart again).
        // Skipped when postHoc = true so Gate A post-hoc stays 0-diff with the reference server.
        var rolled = false
        if (!postHoc && carbon) RestartGuard.cutTsRollback(raw, tStart, tEnd).let { if (it.reason != null) { raw = it.text; fin = true; rolled = true; cut = "pass1:${it.reason}" } }
        val rounds = ArrayList<Round>()
        var metaCut = false
        var natural = false
        if (raw.isBlank()) { info = Info(minP, tEnd, gen1, tokens1, pass1Fin, ctl1, cut, rounds, false, 0, "stop", cut, false); return raw }

        fun sync() = llm.replaceReply(promptLen, raw)   // always: the reference re-tokenizes the text (Gate A, ivod_17061)
        fun cutOrRaw(text: String): Pair<String, String?> {
            val c = RestartGuard.cutV21(text)
            val (t, why) = if (c.reason != null) RestartGuard.pyRstrip(c.text) to c.reason
            else (if (RestartGuard.pyStrip(c.text) != RestartGuard.pyStrip(text)) c.text else text) to null
            if (postHoc || !carbon) return t to why
            val r = RestartGuard.cutTsRollback(t, tStart, tEnd)
            return if (r.reason != null) RestartGuard.pyRstrip(r.text) to (why ?: r.reason) else t to why
        }

        // ---- continuation rounds
        // item 245: bound plan sections by transcript density (Carbon 1a) during continuation rounds (outside post-hoc parity).
        val maxSections = (partText.lines().count { it.isNotBlank() } / 15).coerceIn(2, op.maxTopics)
        if (fin && !rolled && OptionC.bodyChars(raw) < minP) {
            for (it in 0 until 2) {
                if (OptionC.bodyChars(raw) >= minP) break
                val st = RestartGuard.state(RestartGuard.splitPlan(raw).second)
                val rem = minP - OptionC.bodyChars(raw)
                val banSec = st.todoSeen || (!postHoc && carbon && st.sections >= maxSections) || (tEnd > 0 && st.maxTs >= 0.82 * tEnd)
                val n = maxOf(96, (1.6 * rem).toInt() + 96)
                beforeRound()
                sync()
                // No online guard here: the reference applies the meta guard BEFORE the restart guard, and an online stop
                // would cut a round whose later meta line keeps the replayed text (Gate A online, moneyshow_20260616__p0).
                val ctlRound = if (postHoc || !carbon) DecodeControls(rem) else DecodeControls(rem, tStart = tStart, tEnd = tEnd)
                val new = llm.generateControlled(n, end, sampler, ctlRound,
                    if (banSec) op.banSectionAfterPlan else emptySet(), null, seed0 + 1000 * it + 1, onToken).substringBefore(end)
                rounds += Round(it, rem, banSec, st.maxTs, new.length, llm.lastStop, llm.lastTokens)
                val (kept, hit) = OnePass.metaGuard(new, meta)
                if (hit) { raw = OptionC.dropTrailingDividers(raw + kept); fin = true; metaCut = true; break }
                val (next, why) = cutOrRaw(raw + new)
                if (why != null) { raw = next; fin = true; cut = "ext:$why"; break }
                raw = next
                fin = llm.lastStop
            }
        }
        // ---- a reply that stopped, was extended and ran out of tokens finishes by itself
        if (!fin && pass1Fin == "stop" && cut?.startsWith("ext:") != true && !metaCut && rounds.isNotEmpty()) {
            val st = RestartGuard.state(RestartGuard.splitPlan(raw).second)
            val banSec = st.todoSeen || (!postHoc && carbon && st.sections >= maxSections) || (tEnd > 0 && st.maxTs >= 0.82 * tEnd)
            beforeRound()
            sync()
            natural = true
            val g = RestartGuard.Online(RestartGuard.Mode.V2_1, prefix = raw, keepRaw = true).takeUnless { postHoc }
            val r: GenerationGuard? = if (postHoc || !carbon) g else RestartGuard.RollbackOnline(g, tStart, tEnd, prefix = raw)
            val new = llm.generateControlled(300, end, sampler, DecodeControls(0),
                if (banSec) op.banSectionAfterPlan else emptySet(), r, seed0 + 7, onToken).substringBefore(end)
            val (next, why) = cutOrRaw(raw + new)
            raw = if (why != null) next else raw + new
            fin = why != null || llm.lastStop
            if (why != null) cut = "ext:$why"
        }
        info = Info(minP, tEnd, gen1, tokens1, pass1Fin, ctl1, c1.reason?.let { "pass1:$it" }, rounds, natural, OptionC.bodyChars(raw), if (fin) "stop" else "length", cut, metaCut)
        return raw
    }
}

/** The pure parts of [OptionCDecoder] (`onepass_v2_1.py`). */
object OptionC {
    private val CJK = Regex("[\u3400-\u9fff\uf900-\ufaff]")
    private val ANCHOR = Regex("\\s*\\[[\\p{Nd}:, ]+\\]")

    fun cjkChars(text: String): Int = CJK.findAll(text).count()

    /** The minimum body length (characters, the engine's count: anchors, plan line and whitespace out): `max(850, min(1480,
     *  int(0.74 x TARGET_MIN)))` with `TARGET_MIN = max(1150, min(2000, int(0.080 x cjk + 640)))`. */
    fun minProse(cjk: Int): Int {
        val targetMin = maxOf(1150, minOf(2000, (0.080 * cjk + 640).toInt()))
        return maxOf(850, minOf(1480, (0.74 * targetMin).toInt()))
    }

    /** `nch2`: the reply's characters without the plan line and the `[m:ss]` anchors (whitespace kept). */
    fun bodyChars(text: String): Int {
        val body = RestartGuard.splitPlan(text).second
        return ANCHOR.replace(body, "").let { it.codePointCount(0, it.length) }
    }

    private val TRAILING_DIVIDERS = Regex("(?:\\n\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*)+$")

    /** `re.sub(r"(?:\n\s*(?:-{3,}|\*{3,}|_{3,})\s*)+$", "", raw.rstrip())` of the meta cut. */
    fun dropTrailingDividers(text: String): String = TRAILING_DIVIDERS.replace(RestartGuard.pyRstrip(text), "")
}
