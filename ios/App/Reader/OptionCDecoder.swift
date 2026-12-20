import Foundation

/// The per-call SamplerProfile v2.1 controls the one-pass lane asks for (Android `DecodeControls`): `minProseChars` > 0 masks the
/// stop ids until the generated body (plan line, `[m:ss]` anchors and whitespace excluded) holds that many characters (released
/// on a loop, repetition, near the context or token budget: native/mfa/decode_ctl.h); `kanaBan`: the prompt holds fewer than 3 Kana.
struct DecodeControls: Equatable {
    var minProseChars = 0
    var kanaBan = false
    var tStart = 0
    var tEnd = 0
}

/// What the engine's v2.1 controller did in the last call (diagnostics, the on-device parity run).
struct CtlInfo: Equatable {
    var eosMaskedSteps: Int, lineGuardHits: Int, bodyChars: Int, released: Int
    var repStallChecks: Int, repStallMax: Double, anchorStallMax: Int
    var releasedName: String? {
        let names: [String?] = [nil, "ctx", "max_tokens", "loop", "rep_stall", "anchor_stall", "coverage"]
        return names.indices.contains(released) ? names[released] : nil
    }
}

/// One part's reply under SamplerProfile v2.1 (Prime6 v2 Option C RC2, item 164): twin of Android `OptionCDecoder`, a port of the
/// generation block of `onepass_v2_1.py` (`RD_V2=1`, `RD_RESTART_GUARD=v2`) on the lane's session, with the sampler of the published
/// `sampler_profile.json` (T 0; the engine applies the repeat-penalty exemption, the script / divider bans and the dynamic `<eos>`
/// mask: native/mfa/decode_ctl.h).
///
///  1. Pass 1: the whole reply with the `<eos>` mask on until the BODY holds `OptionC.minProse` characters. Then
///     `RestartGuard.cutV21`: a cut ends the part's reply ("stop"); the guard runs as each line completes (the generation stops
///     at the first restart; its post-hoc cut is the same text) unless `postHoc`.
///  2. While it stopped below the minimum, up to 2 continuation rounds from the (possibly cut) reply: the `<eos>` mask for the missing
///     characters, `## ` banned once `## 待辦` / `## 決定` exists or the reply cites a time past 82 % of the part, the meta guard,
///     the guard again. A cut or a meta hit ends the part. The rounds always run the guard post-hoc (meta guard first, as the
///     reference): bounded by their token budget max(96, 1.6 * missing + 96).
///  3. A reply that stopped, was extended and ended on the token budget gets one more 300-token continuation (no mask).
final class OptionCDecoder {
    struct Round { var round: Int, rem: Int, banSection: Bool, maxTs: Int, newChars: Int, stop: Bool, tokens: [Int] }
    struct Info {
        var minProse: Int, tEnd: Int
        var pass1Raw: String, pass1Tokens: [Int], pass1Fin: String, pass1Ctl: CtlInfo?, pass1Cut: String?
        var rounds: [Round], naturalFinish: Bool, finalBodyChars: Int, fin: String, cut: String?, metaCut: Bool
    }

    private let llm: OnePassLlm
    private let card: ModelCard
    private let op: OnePassCard
    private let postHoc: Bool
    /// item 245 engine fixes (rollback guard, EOS unlock, section bound); false = the pre-0.59.2 decode, for the online Gate A parity run.
    private let carbon: Bool
    private(set) var info: Info?

    init(llm: OnePassLlm, card: ModelCard, op: OnePassCard, postHoc: Bool = false, carbon: Bool = true) {
        self.llm = llm; self.card = card; self.op = op; self.postHoc = postHoc; self.carbon = carbon
    }

    /// The reply of the part whose prompt is in the session, `partText` its rendered transcript, `known` its line times, `onToken`
    /// the streamed pieces, `beforeRound` called before each continuation round. Returns the raw reply (plan line first, no end-of-turn).
    func decode(partText: String, known: [String], onToken: (String) -> Void, beforeRound: () -> Void = {}) -> String {
        let end = card.template.end
        let sampler = card.sampler
        let seed0 = sampler.seed
        let minP = OptionC.minProse(cjk: OptionC.cjkChars(partText))
        let tEnd = known.map { RestartGuard.toSec($0) }.max() ?? 0
        let tStart = known.map { RestartGuard.toSec($0) }.min() ?? 0
        // The card's meta-line regex, compiled `re.M` as the reference's (the shipped one-pass path matches `^` / `$` on the whole text)
        let meta = op.metaGuard.flatMap { try? NSRegularExpression(pattern: $0.pattern, options: [.anchorsMatchLines]) }
        let promptLen = llm.seqLength
        func before(_ t: String) -> String { t.components(separatedBy: end)[0] }

        // ---- pass 1
        let g1: RestartGuard.Online? = postHoc ? nil : RestartGuard.Online(mode: .v21, keepRaw: true)
        let rb1: RestartGuard.RollbackOnline? = (postHoc || !carbon) ? nil : RestartGuard.RollbackOnline(inner: g1, tStart: tStart, tEnd: tEnd)
        let r1: GenerationGuard? = rb1 ?? g1
        let ctlPass1 = (postHoc || !carbon) ? DecodeControls(minProseChars: minP) : DecodeControls(minProseChars: minP, tStart: tStart, tEnd: tEnd)
        let gen1 = before(llm.generateControlled(maxTokens: op.maxTokens, sampler: sampler, controls: ctlPass1, ban: [],
                                                 seed: seed0, guard: r1, onToken: onToken))
        let tokens1 = llm.lastTokens
        let ctl1 = llm.lastCtl
        var raw = gen1
        var fin = llm.lastStop || g1?.stopped == true || rb1?.stopped == true   // an online stop is a cut: "stop" as the reference's
        let pass1Fin = fin ? "stop" : "length"
        var cut: String? = nil
        let c1 = RestartGuard.cutV21(raw)
        if let r = c1.reason { fin = true; cut = "pass1:\(r)" }
        raw = (c1.reason != nil || RestartGuard.pyStrip(c1.text) != RestartGuard.pyStrip(raw)) ? c1.text : raw
        var rolled = false
        if !postHoc && carbon {
            let rb1 = RestartGuard.cutTsRollback(raw, tStart: tStart, tEnd: tEnd)
            if let r = rb1.reason { raw = rb1.text; fin = true; rolled = true; cut = "pass1:\(r)" }
        }
        var rounds: [Round] = []
        var metaCut = false, natural = false
        if raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            info = Info(minProse: minP, tEnd: tEnd, pass1Raw: gen1, pass1Tokens: tokens1, pass1Fin: pass1Fin, pass1Ctl: ctl1, pass1Cut: cut, rounds: rounds,
                        naturalFinish: false, finalBodyChars: 0, fin: "stop", cut: cut, metaCut: false)
            return raw
        }

        func sync() { llm.replaceReply(keep: promptLen, text: raw) }   // always: the reference re-tokenizes the text (Gate A, ivod_17061)
        func cutOrRaw(_ text: String) -> (String, String?) {
            let c = RestartGuard.cutV21(text)
            let (t, why): (String, String?) = c.reason != nil
                ? (RestartGuard.pyRstrip(c.text), c.reason)
                : ((RestartGuard.pyStrip(c.text) != RestartGuard.pyStrip(text) ? c.text : text), nil)
            if postHoc || !carbon { return (t, why) }
            let rb = RestartGuard.cutTsRollback(t, tStart: tStart, tEnd: tEnd)
            if let rr = rb.reason { return (RestartGuard.pyRstrip(rb.text), why ?? rr) }
            return (t, why)
        }

        // ---- continuation rounds
        let nLines = partText.split(separator: "\n", omittingEmptySubsequences: false).filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty }.count
        let maxSections = min(op.maxTopics, max(2, nLines / 15))
        if fin && !rolled && OptionC.bodyChars(raw) < minP {
            for it in 0..<2 {
                if OptionC.bodyChars(raw) >= minP { break }
                let st = RestartGuard.state(RestartGuard.splitPlan(raw).body)
                let rem = minP - OptionC.bodyChars(raw)
                let banSec = st.todoSeen || (!postHoc && carbon && st.sections >= maxSections) || (tEnd > 0 && Double(st.maxTs) >= 0.82 * Double(tEnd))
                let n = max(96, Int(1.6 * Double(rem)) + 96)
                beforeRound()
                sync()
                // No online guard here: the reference applies the meta guard BEFORE the restart guard, and an online stop
                // would cut a round whose later meta line keeps the replayed text (Gate A online, moneyshow_20260616__p0).
                let ctlRound = (postHoc || !carbon) ? DecodeControls(minProseChars: rem) : DecodeControls(minProseChars: rem, tStart: tStart, tEnd: tEnd)
                let new = before(llm.generateControlled(maxTokens: n, sampler: sampler, controls: ctlRound,
                                                        ban: banSec ? op.banSectionAfterPlan : [], seed: seed0 + 1000 * it + 1, guard: nil, onToken: onToken))
                rounds.append(Round(round: it, rem: rem, banSection: banSec, maxTs: st.maxTs, newChars: new.utf16.count, stop: llm.lastStop, tokens: llm.lastTokens))
                let (kept, hit) = OnePassLane.metaGuard(new, meta)
                if hit { raw = OptionC.dropTrailingDividers(raw + kept); fin = true; metaCut = true; break }
                let (next, why) = cutOrRaw(raw + new)
                if let why { raw = next; fin = true; cut = "ext:\(why)"; break }
                raw = next
                fin = llm.lastStop
            }
        }
        // ---- a reply that stopped, was extended and ran out of tokens finishes by itself
        if !fin && pass1Fin == "stop" && !(cut?.hasPrefix("ext:") ?? false) && !metaCut && !rounds.isEmpty {
            let st = RestartGuard.state(RestartGuard.splitPlan(raw).body)
            let banSec = st.todoSeen || (!postHoc && carbon && st.sections >= maxSections) || (tEnd > 0 && Double(st.maxTs) >= 0.82 * Double(tEnd))
            beforeRound()
            sync()
            natural = true
            let g: RestartGuard.Online? = postHoc ? nil : RestartGuard.Online(mode: .v21, prefix: raw, keepRaw: true)
            let r: GenerationGuard? = (postHoc || !carbon) ? g : RestartGuard.RollbackOnline(inner: g, tStart: tStart, tEnd: tEnd, prefix: raw)
            let new = before(llm.generateControlled(maxTokens: 300, sampler: sampler, controls: DecodeControls(minProseChars: 0),
                                                    ban: banSec ? op.banSectionAfterPlan : [], seed: seed0 + 7, guard: r, onToken: onToken))
            let (next, why) = cutOrRaw(raw + new)
            raw = why != nil ? next : raw + new
            fin = why != nil || llm.lastStop
            if let why { cut = "ext:\(why)" }
        }
        info = Info(minProse: minP, tEnd: tEnd, pass1Raw: gen1, pass1Tokens: tokens1, pass1Fin: pass1Fin, pass1Ctl: ctl1,
                    pass1Cut: c1.reason.map { "pass1:\($0)" }, rounds: rounds, naturalFinish: natural, finalBodyChars: OptionC.bodyChars(raw),
                    fin: fin ? "stop" : "length", cut: cut, metaCut: metaCut)
        return raw
    }
}

/// The pure parts of `OptionCDecoder` (`onepass_v2_1.py`).
enum OptionC {
    private static let anchor = rx(#"\s*\[[\p{Nd}:, ]+\]"#)

    static func cjkChars(_ text: String) -> Int {
        text.unicodeScalars.reduce(0) { n, c in (0x3400...0x9fff).contains(c.value) || (0xf900...0xfaff).contains(c.value) ? n + 1 : n }
    }

    /// The minimum body length (characters, the engine's count: anchors, plan line and whitespace out): `max(850, min(1480,
    /// int(0.74 x TARGET_MIN)))` with `TARGET_MIN = max(1150, min(2000, int(0.080 x cjk + 640)))`.
    static func minProse(cjk: Int) -> Int {
        let targetMin = max(1150, min(2000, Int(0.080 * Double(cjk) + 640)))
        return max(850, min(1480, Int(0.74 * Double(targetMin))))
    }

    /// `nch2`: the reply's characters without the plan line and the `[m:ss]` anchors (whitespace kept).
    static func bodyChars(_ text: String) -> Int {
        replace(anchor, RestartGuard.splitPlan(text).body, "").unicodeScalars.count
    }

    private static let trailingDividers = rx(#"(?:\n\s*(?:-{3,}|\*{3,}|_{3,})\s*)+$"#)

    /// `re.sub(r"(?:\n\s*(?:-{3,}|\*{3,}|_{3,})\s*)+$", "", raw.rstrip())` of the meta cut.
    static func dropTrailingDividers(_ text: String) -> String { replace(trailingDividers, RestartGuard.pyRstrip(text), "") }
}
