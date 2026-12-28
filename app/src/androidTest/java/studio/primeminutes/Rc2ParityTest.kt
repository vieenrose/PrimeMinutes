package studio.primeminutes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.llm.DecodeControls
import studio.primeminutes.core.llm.MfaEngine
import studio.primeminutes.core.llm.MfaSession
import studio.primeminutes.core.llm.SpTokenizer
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.reader.OptionC
import studio.primeminutes.core.reader.OptionCDecoder
import studio.primeminutes.core.reader.PostProcV2
import studio.primeminutes.core.reader.ReaderProtocol
import java.io.File

/**
 * Parity of the app engine with the RC2 reference (Prime6 v2 Option C, SamplerProfile v2.1, item 164). Device-only; the
 * inputs come from `jobs_dev.json` (the reference's HF-rendered prompt ids and transcripts, tools/rc2-parity/mkjobs.py),
 * the comparison runs on the host (compare.py).
 *   adb shell am instrument -w -e class studio.primeminutes.Rc2ParityTest#parts -e dir <model dir> -e jobs <jobs_dev.json>
 *     -e out <out dir> [-e only sid,sid] [-e threads 4] [-e online 1] <runner>
 */
@RunWith(AndroidJUnit4::class)
class Rc2ParityTest {
    private val args = InstrumentationRegistry.getArguments()
    private val tag = "Rc2Parity"

    private fun hwmMb() = File("/proc/self/status").readLines().first { it.startsWith("VmHWM") }.filter(Char::isDigit).toLong() / 1024.0
    private fun rssMb() = File("/proc/self/status").readLines().first { it.startsWith("VmRSS") }.filter(Char::isDigit).toLong() / 1024.0

    private class Rig(val engine: MfaEngine, val tok: SpTokenizer, val session: MfaSession, val card: ModelCard) : AutoCloseable {
        override fun close() { engine.close(); tok.close() }
    }

    private fun rig(): Rig {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(checkNotNull(args.getString("dir")) { "-e dir" })
        val main = File(dir, args.getString("main") ?: "optC_phaseB_opd80_main.tflite")
        assumeTrue("model not staged: $main", main.exists())
        val card = ModelCard.load("prime6-v2-rc2")
        val threads = args.getString("threads")?.toIntOrNull() ?: 4
        val tok = SpTokenizer.load(File(dir, "tokenizer.spiece").path)
        val cache = File(ctx.cacheDir, "rc2_wcache.${BuildConfig.LITERT_VERSION}.bin").path
        val t0 = System.nanoTime()
        val e = MfaEngine.load(dir.path, ctx = args.getString("ctx")?.toIntOrNull() ?: 32768, threads = threads, weightCache = cache,
            main = main.path, stopIds = card.template.stopIds)
        android.util.Log.i(tag, "engine loaded in ${(System.nanoTime() - t0) / 1_000_000} ms, threads $threads, RSS ${"%.0f".format(rssMb())} MB")
        e.setSwaGuard(512)                                            // as ReaderWorker: the SWA ring of Prime6
        card.onePass?.swaSnapshots?.takeIf { it > 0 }?.let(e::setSwaSnapshots)
        return Rig(e, tok, MfaSession(e, tok, card.sampler.topK, card.sampler.topP, template = card.template), card)
    }

    /** Prefill + the teacher-forced replay only (with the per-step raw/processed logit trace): `-e only sid -e minp N`. */
    @Test fun forced() {
        val out = File(checkNotNull(args.getString("out")) { "-e out" }).apply { mkdirs() }
        val jobs = JSONObject(File(checkNotNull(args.getString("jobs"))).readText()).getJSONArray("jobs")
        val only = args.getString("only")?.split(",")?.toSet()
        rig().use { r ->
            val op = checkNotNull(r.card.onePass)
            for (i in 0 until jobs.length()) {
                val j = jobs.getJSONObject(i)
                val sid = j.getString("sid")
                if (only != null && sid !in only) continue
                val ids = j.getJSONArray("ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
                r.session.reset()
                check(r.session.append(ids) == ids.size)
                val f = forcedReplay(r, op, ids.size, j.getJSONArray("ref_ids"), args.getString("minp")?.toInt() ?: OptionC.minProse(OptionC.cjkChars(j.getString("transcript"))))
                File(out, "$sid.forced.json").writeText(JSONObject().put("sid", sid).put("forced", f).toString())
                android.util.Log.i(tag, "$sid forced done: ${f.getJSONArray("misses").length()} misses")
            }
        }
    }

    /** The reference's decode of each part (post-hoc guard order, or [online] as the lane), HF prompt ids. */
    @Test fun parts() {
        val out = File(checkNotNull(args.getString("out")) { "-e out" }).apply { mkdirs() }
        val jobs = JSONObject(File(checkNotNull(args.getString("jobs"))).readText()).getJSONArray("jobs")
        val only = args.getString("only")?.split(",")?.toSet()
        val online = args.getString("online") == "1"
        val replay = args.getString("replay")   // Gate A: <dir>/<sid>/req_NNN.bin recorded by the reference (replay.h)
        rig().use { r ->
            val op = checkNotNull(r.card.onePass)
            for (i in 0 until jobs.length()) {
                val j = jobs.getJSONObject(i)
                val sid = j.getString("sid")
                if (only != null && sid !in only) continue
                val dest = File(out, "$sid${if (replay != null) ".replay" else ""}${if (online) ".online" else ""}.json")
                if (dest.exists()) continue
                val ids = j.getJSONArray("ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
                val tx = j.getString("transcript")
                val known = tx.lines().mapNotNull(ReaderProtocol::parseLine).map { ReaderProtocol.formatTs(it.startS) }.toSet()
                r.session.reset()
                // Replay: the recorded logits from the prompt on (the prefill then only moves the engine's bookkeeping, no model run).
                if (replay != null) { File("$replay/$sid/replay_report.txt").delete(); r.engine.setReplay("$replay/$sid") }
                val t0 = System.nanoTime()
                val n = r.session.append(ids)
                val prefillS = (System.nanoTime() - t0) / 1e9
                android.util.Log.i(tag, "$sid prompt ${ids.size} tok appended=$n prefill ${"%.1f".format(prefillS)} s (${"%.1f".format(ids.size / prefillS)} tok/s)")
                check(n == ids.size) { "append refused: $n" }
                val d = OptionCDecoder(r.session, r.card, op, postHoc = !online, carbon = args.getString("carbon") != "0")
                val t1 = System.nanoTime()
                val raw = d.decode(tx, known, {})
                val replayReport = if (replay != null) { r.engine.setReplay(""); File("$replay/$sid/replay_report.txt").takeIf { it.exists() }?.readText() ?: "" } else null
                val decS = (System.nanoTime() - t1) / 1e9
                val info = checkNotNull(d.info)
                val (plan, prose) = PostProcV2.partProse(raw.substringBefore(r.card.template.end), op.maxTopics, op.mergeJoin)
                val res = JSONObject()
                    .put("sid", sid).put("online", online).put("prompt_tokens", ids.size).put("prefill_s", prefillS).put("decode_wall_s", decS)
                    .put("raw", raw).put("plan", plan ?: JSONObject.NULL).put("prose", prose)
                    .put("min_prose", info.minProse).put("t_end", info.tEnd)
                    .put("pass1_tokens", JSONArray(info.pass1Tokens.toList())).put("pass1_raw", info.pass1Raw).put("pass1_fin", info.pass1Fin)
                    .put("pass1_cut", info.pass1Cut ?: JSONObject.NULL).put("fin", info.fin).put("cut", info.cut ?: JSONObject.NULL)
                    .put("meta_cut", info.metaCut).put("natural_finish", info.naturalFinish).put("final_body_chars", info.finalBodyChars)
                    .put("rounds", JSONArray(info.rounds.map { x -> JSONObject().put("round", x.round).put("rem", x.rem).put("ban_section", x.banSection)
                        .put("max_ts", x.maxTs).put("new_chars", x.newChars).put("stop", x.stop).put("tokens", JSONArray(x.tokens.toList())) }))
                    .put("ctl", info.pass1Ctl?.let { c -> JSONObject().put("eos_masked_steps", c.eosMaskedSteps).put("line_guard_hits", c.lineGuardHits)
                        .put("body_chars", c.bodyChars).put("released", c.releasedName ?: JSONObject.NULL).put("rep_stall_checks", c.repStallChecks)
                        .put("rep_stall_max", c.repStallMax).put("anchor_stall_max", c.anchorStallMax) } ?: JSONObject.NULL)
                    .put("vm_hwm_mb", hwmMb()).put("rss_mb", rssMb())
                if (replayReport != null) res.put("replay_report", replayReport)
                if (args.getString("forced") != "0" && j.has("ref_ids")) res.put("forced", forcedReplay(r, op, ids.size, j.getJSONArray("ref_ids"), info.minProse))
                if (!File(out, "tables.json").exists()) File(out, "tables.json").writeText(tables(r).toString(1))
                dest.writeText(res.toString())
                android.util.Log.i(tag, "$sid done: pass1 ${info.pass1Tokens.size} tok, ${info.rounds.size} rounds, cut=${info.cut}, fin=${info.fin}, " +
                    "wall ${"%.0f".format(decS)} s, VmHWM ${"%.0f".format(hwmMb())} MB")
            }
        }
    }

    /** The pass 1 again, teacher-forced with the reference's tokens (the draws are recorded, not used): where would the app's whole
     *  sampling stack (penalties, DRY, v2.1 masks) not have drawn the reference's next token, and by how much (processed logits). */
    private fun forcedReplay(r: Rig, op: ModelCard.OnePassCard, promptLen: Int, ref: JSONArray, minProse: Int): JSONObject {
        val ids = IntArray(ref.length()) { ref.getInt(it) }
        r.session.replaceReply(promptLen, "")
        r.engine.setForced(ids)
        val t0 = System.nanoTime()
        r.session.generateControlled(minOf(op.maxTokens, ids.size + 1), r.card.template.end, r.card.sampler, DecodeControls(minProse), emptySet(), null, r.card.sampler.seed) {}
        val m = r.engine.forcedMisses()
        val misses = JSONArray()
        for (i in 0 until m.size / 4) misses.put(JSONObject().put("step", m[4 * i].toInt()).put("sampled", m[4 * i + 1].toInt()).put("forced", m[4 * i + 2].toInt()).put("gap", m[4 * i + 3].toDouble()))
        val tr = r.engine.forcedTrace()
        r.session.replaceReply(promptLen, "")
        return JSONObject().put("steps", minOf(op.maxTokens, ids.size)).put("ref_tokens", ids.size).put("misses", misses).put("wall_s", (System.nanoTime() - t0) / 1e9)
            .put("trace", JSONArray(tr.map { it.toDouble() }))
    }

    /**
     * Gate B: the raw logits of the app's engine for [steps] teacher-forced steps after each part's prompt (the reference's
     * tokens: `<replay>/<sid>/req_000.json` "out"), written to `<out>/<sid>/req_000.rph` (logit_rec.h) for a byte comparison
     * with the reference engine's (tools/rc2-parity/gateb_cli.cc) on the same ISA. `-e replay <dir> -e only sid -e steps 128`.
     */
    @Test fun gateb() {
        val out = File(checkNotNull(args.getString("out")) { "-e out" }).apply { mkdirs() }
        val replay = checkNotNull(args.getString("replay")) { "-e replay" }
        val jobs = JSONObject(File(checkNotNull(args.getString("jobs"))).readText()).getJSONArray("jobs")
        val only = args.getString("only")?.split(",")?.toSet()
        val steps = args.getString("steps")?.toInt() ?: 128
        rig().use { r ->
            for (i in 0 until jobs.length()) {
                val j = jobs.getJSONObject(i)
                val sid = j.getString("sid")
                if (only != null && sid !in only) continue
                val ids = j.getJSONArray("ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
                val ref = JSONObject(File("$replay/$sid/req_000.json").readText()).get("out").let { if (it is String) JSONArray(it) else it as JSONArray }
                val forced = IntArray(minOf(steps, ref.length())) { ref.getInt(it) }
                val dir = File(out, sid).apply { deleteRecursively(); mkdirs() }
                r.engine.reset()
                r.engine.setForced(forced)
                r.engine.setRecord(dir.path)
                val t0 = System.nanoTime()
                r.engine.generate(ids, forced.size, 0f, 1, 1f, 0)
                r.engine.setRecord("")
                android.util.Log.i(tag, "$sid gateb: ${ids.size} prompt tokens, ${forced.size} steps in ${"%.1f".format((System.nanoTime() - t0) / 1e9)} s")
            }
        }
    }

    /** The v2.1 tables of this tokenizer against the reference server's log (exempt 276, script ban 42304, kana 4886, divider ids 68, `##` added 22). */
    private fun tables(r: Rig): JSONObject {
        val st = r.engine.tableStats()
        val brk1 = r.tok.idsContaining("\n:\"*").toSet()
        val hash2 = r.tok.idsContainingText("##")
        return JSONObject().put("stats", JSONArray(st.toList())).put("vocab", r.tok.tokenTexts().second.size - 1)
            .put("brk_single", brk1.size).put("brk2_total", hash2.size).put("brk2_added", hash2.count { it !in brk1 })
    }

    /** The three probes of probe.py: the reference's HF-rendered ids, T 0, no penalties, v2.1 tables on, no minimum-length mask. */
    @Test fun probes() {
        val out = File(checkNotNull(args.getString("out")) { "-e out" }).apply { mkdirs() }
        val probes = JSONObject(File(checkNotNull(args.getString("jobs"))).readText()).getJSONArray("probes")
        rig().use { r ->
            val s = r.card.sampler.copy(repeatPenalty = 1f, repeatLastN = 0, dryMultiplier = 0f, temp = 0f, seed = 1)
            val res = JSONObject()
            val end = r.card.template.end
            for (i in 0 until probes.length()) {
                val p = probes.getJSONObject(i)
                val ids = p.getJSONArray("ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
                r.session.reset()
                check(r.session.append(ids) == ids.size)
                val t0 = System.nanoTime()
                val text = r.session.generateControlled(p.getInt("max_tokens"), end, s, DecodeControls(0), emptySet(), null, 1) {}.substringBefore(end)
                android.util.Log.i(tag, "probe ${p.getString("name")} (${ids.size} tok, ${(System.nanoTime() - t0) / 1_000_000} ms): $text")
                res.put(p.getString("name"), text).put(p.getString("name") + "_tokens", JSONArray(r.session.lastTokens.toList()))
            }
            File(out, "probes.json").writeText(res.toString(1))
        }
    }

    /** Peak memory and speed: a long prompt prefilled in the app's slices, 64 tokens decoded, at 4k and 32k. */
    @Test fun speed() {
        val out = File(checkNotNull(args.getString("out")) { "-e out" }).apply { mkdirs() }
        val jobs = JSONObject(File(checkNotNull(args.getString("jobs"))).readText()).getJSONArray("jobs")
        rig().use { r ->
            val res = JSONArray()
            for (target in listOf(4000, 29000)) {
                val j = (0 until jobs.length()).map(jobs::getJSONObject).minByOrNull { Math.abs(it.getJSONArray("ids").length() - target) }!!
                val ids = j.getJSONArray("ids").let { a -> IntArray(a.length()) { a.getInt(it) } }
                r.session.reset()
                val t0 = System.nanoTime()
                check(r.session.append(ids) == ids.size)
                val pf = (System.nanoTime() - t0) / 1e9
                val g0 = System.nanoTime()
                val s = r.card.sampler
                r.session.generateControlled(64, r.card.template.end, s, DecodeControls(0), emptySet(), null, 1) {}
                val dec = (System.nanoTime() - g0) / 1e9
                val st = r.engine.lastStats!!
                res.put(JSONObject().put("sid", j.getString("sid")).put("prompt_tokens", ids.size).put("prefill_s", pf).put("prefill_tok_s", ids.size / pf)
                    .put("decode_tok_s", st.generated / st.decodeSec).put("decode_wall_s", dec).put("vm_hwm_mb", hwmMb()).put("rss_mb", rssMb()))
                android.util.Log.i(tag, "speed ${ids.size} tok: prefill ${"%.1f".format(ids.size / pf)} tok/s, decode ${"%.2f".format(st.generated / st.decodeSec)} tok/s, VmHWM ${"%.0f".format(hwmMb())} MB")
            }
            File(out, "speed.json").writeText(res.toString(1))
        }
    }
}
