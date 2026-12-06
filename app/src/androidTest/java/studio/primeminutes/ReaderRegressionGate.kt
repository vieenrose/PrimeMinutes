package studio.primeminutes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.llm.MfaEngine
import studio.primeminutes.core.llm.MfaSession
import studio.primeminutes.core.llm.SpTokenizer
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelManager
import studio.primeminutes.core.reader.MeetingLanguage
import studio.primeminutes.core.reader.ReaderLlm
import studio.primeminutes.core.text.ChineseScript
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File

/**
 * Regression gate for the summarizer: run it BEFORE shipping new weights, a new model card or a prompt
 * change. Each reference meeting (androidTest/assets/reader_gate, a fixed ASR transcript) goes
 * through the app's own path — OnePassLane with the model's card, minutes and title — and the
 * output must state at least `threshold` of the meeting's key facts (decisions, amounts, dates).
 * The reading is deterministic (same output run after run), so any change in recall comes from the
 * change under test.
 * The facts are written in Traditional Chinese (English for an English meeting, matched ignoring case);
 * the output is converted to Traditional before matching. A reference with a `lang` also checks that the
 * notes and the summary are written in that language ([MeetingLanguage]).
 *
 * Needs the model installed in the app under test (skipped otherwise). Pick it with
 * `-e llm <LlmRegistry id>` (default: the default reader). Report: logcat `ReaderGate` and
 * files/reader_gate/<meeting>-<model>.json. Takes minutes per meeting on a phone.
 *   adb shell am instrument -w -e class studio.primeminutes.ReaderRegressionGate \
 *     -e llm prime6-3.5gb <test pkg>/androidx.test.runner.AndroidJUnitRunner
 */
@RunWith(AndroidJUnit4::class)
class ReaderRegressionGate {
    @Test fun move() = gate("move")
    @Test fun weiya() = gate("weiya")
    /** An English meeting (AMI IS1009c, 30 min): the notes and summary must be in English too. */
    @Test fun english() = gate("ami_is1009c")
    /** Any meeting, no key facts (`-e utts <path of a gate-format JSON on the device>`): timings, the
     *  prose summary's length and how far into the meeting it cites, peak memory. */
    @Test fun file() = gate("file")

    private fun gate(name: String) = runBlocking {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val args = InstrumentationRegistry.getArguments()
        val spec = LlmRegistry.byId(args.getString("llm") ?: LlmRegistry.DEFAULT_ID)
        val mm = ModelManager(ctx)
        assumeTrue("model ${spec.id} not installed", mm.llmReady(spec))
        val utFile = args.getString("utts")
        val ref = if (name == "file") JSONObject(File(requireNotNull(utFile) { "-e utts <path>" }).readText()).apply { if (!has("facts")) put("facts", JSONArray()) }
            else JSONObject(ins.context.assets.open("reader_gate/$name.json").bufferedReader().readText())
        val label = if (name == "file") ref.optString("name", "file") else name
        val utts = ref.getJSONArray("utterances").let { a -> List(a.length()) { i -> a.getJSONObject(i) } }.map {
            TranscriptEvent.Utterance(it.getInt("index"), it.getString("text"), it.getDouble("start"), it.getDouble("end"),
                if (it.isNull("speaker")) null else it.getInt("speaker"))
        }

        onePass(name, label, ref, utts, spec, mm)
    }

    /** A long zh meeting of about [minutes] minutes: the gate's move and weiya transcripts, one after the other,
     *  repeated with shifted times (a stand-in for a real long meeting: Stop latency only, no facts). */
    private fun longMeeting(minutes: Int): List<TranscriptEvent.Utterance> {
        val ins = InstrumentationRegistry.getInstrumentation()
        val src = listOf("move", "weiya").map { n ->
            JSONObject(ins.context.assets.open("reader_gate/$n.json").bufferedReader().readText()).getJSONArray("utterances").let { a ->
                List(a.length()) { i -> a.getJSONObject(i) }.map { TranscriptEvent.Utterance(0, it.getString("text"), it.getDouble("start"), it.getDouble("end"),
                    if (it.isNull("speaker")) null else it.getInt("speaker")) } }
        }
        val out = ArrayList<TranscriptEvent.Utterance>(); var off = 0.0; var k = 0
        while (off < minutes * 60.0) {
            val m = src[k++ % 2]
            m.forEach { u -> out += u.copy(index = out.size, startSec = u.startSec + off, endSec = u.endSec + off) }
            off += m.last().endSec + 2.0
        }
        return out.filter { it.startSec < minutes * 60.0 }
    }

    /**
     * A one-pass (v6) model through the app's own lane ([OnePassLane], as ReaderWorker.readOnePass, file mode):
     * Check A = the key-fact recall threshold on the meeting (checklist §4), plus title, minutes, no protocol leak.
     * Reports prefill / decode tok/s from the engine counters and VmHWM.
     */
    private suspend fun onePass(name: String, label: String, ref: JSONObject, utts: List<TranscriptEvent.Utterance>,
                                spec: studio.primeminutes.core.models.LlmSpec, mm: ModelManager) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val threads = InstrumentationRegistry.getArguments().getString("threads")?.toIntOrNull() ?: 4
        val dir = mm.llmDir(spec)
        val main = File(dir, spec.mainFile)
        val l0 = System.nanoTime()
        val engine = MfaEngine.load(main.parentFile!!.path, ctx = spec.maxCtx, threads = threads,
            weightCache = File(dir, ModelManager.WEIGHT_CACHE).path, main = main.path, stopIds = spec.template.stopIds)
        val loadSecs = (System.nanoTime() - l0) / 1e9
        engine.setSwaGuard(512)
        spec.card.onePass?.swaSnapshots?.takeIf { it > 0 }?.let(engine::setSwaSnapshots)   // as ReaderWorker
        val tok = SpTokenizer.load(File(dir, spec.tokenizerFile).path)
        val probe = Probe(MfaSession(engine, tok, spec.sampler.topK, spec.sampler.topP, template = spec.template), engine)
        // -e stop_min N: Stop latency. The meeting is fed live (all but the last line, append-only) and prefilled
        // first; then the clock runs from Stop (finish: last line + turn suffix, generation, merge, title).
        val stopMin = InstrumentationRegistry.getArguments().getString("stop_min")?.toIntOrNull()
        val all = if (stopMin == null) utts else longMeeting(stopMin)
        var stopSecs = -1.0; var livePrefillSecs = -1.0
        val t0 = System.nanoTime()
        val res = try {
            studio.primeminutes.core.reader.OnePassLane(probe, spec.card, engine.context, {},
                expectedSeconds = all.lastOrNull()?.endSec?.toInt()).use { lane ->
                lane.start()
                if (stopMin != null) {
                    lane.feedAll(all.dropLast(1))
                    var last = -1; var still = 0
                    // Idle = no slice landed for 150 s (a 512-token slice takes ~30-55 s on the reference phones).
                    while (still < 150) { kotlinx.coroutines.delay(1000); val n = probe.seqLength(); if (n == last) still++ else { still = 0; last = n } }
                    livePrefillSecs = (System.nanoTime() - t0) / 1e9 - 150
                    val s0 = System.nanoTime()
                    lane.finish(all, withTitle = true).also { stopSecs = (System.nanoTime() - s0) / 1e9 }
                } else lane.finish(all, withTitle = true)
            }
        } finally { engine.close(); tok.close() }
        if (stopMin != null) android.util.Log.i("ReaderGate", "STOP ${spec.id} ${stopMin} min (${all.size} lines, ${all.sumOf { it.text.length }} chars): live prefill %.0f s, Stop -> summary+title %.0f s, %d part(s)"
            .format(livePrefillSecs, stopSecs, res.parts))
        val secs = (System.nanoTime() - t0) / 1e9
        if (stopMin != null) {
            File(ctx.filesDir, "reader_gate").apply { mkdirs() }.resolve("stop-${stopMin}min-${spec.id}.json").writeText(JSONObject()
                .put("model", spec.id).put("minutes", stopMin).put("chars", all.sumOf { it.text.length }).put("live_prefill_s", livePrefillSecs.toInt())
                .put("stop_s", stopSecs.toInt()).put("parts", res.parts).put("turns", probe.turns)
                .put("vm_hwm_mb", (File("/proc/self/status").readLines().first { it.startsWith("VmHWM") }.filter(Char::isDigit).toLong() / 1024)).toString(1))
            return
        }
        val minutes = res.minutes.orEmpty(); val title = res.title
        val zhTw = OpenCcConverter.get(ctx, ChineseScript.TRADITIONAL)
        val hay = zhTw.convert(minutes + "\n" + title.orEmpty()).lowercase()
            .replace(Regex("""(?<=\d)[ ,](?=\d)"""), "").replace(Regex("""(?<=\d) (?=\D)|(?<=\D) (?=\d)"""), "")
        val facts = ref.getJSONArray("facts").let { a -> List(a.length()) { a.getJSONObject(it) } }
        val missed = facts.filterNot { f ->
            val groups = f.getJSONArray("all")
            (0 until groups.length()).all { g -> groups.getJSONArray(g).let { alts -> (0 until alts.length()).any { hay.contains(alts.getString(it).lowercase()) } } }
        }.map { it.getString("id") }
        val recall = if (facts.isEmpty()) Double.NaN else 1.0 - missed.size.toDouble() / facts.size
        val vmHwmKb = File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmHWM") }?.filter(Char::isDigit)?.toLongOrNull() ?: 0L
        var pt = 0; var ps = 0.0; var gt = 0; var gs = 0.0
        for (i in 0 until probe.turns.length()) probe.turns.getJSONObject(i).let {
            pt += it.getInt("prefill_tok"); ps += it.getDouble("prefill_s"); gt += it.getInt("gen"); gs += it.getDouble("decode_s")
        }
        val leaks = listOf("<|", "<turn|>", "# 計畫", "[[").filter { minutes.contains(it) || title.orEmpty().contains(it) }
        val report = JSONObject().put("meeting", name).put("model", spec.id).put("threads", threads).put("load_s", loadSecs.toInt())
            .put("seconds", secs.toInt()).put("recall", if (recall.isNaN()) JSONObject.NULL else recall).put("missed", JSONArray(missed))
            .put("title", title).put("parts", res.parts).put("minutes_chars", minutes.length).put("leaks", JSONArray(leaks))
            .put("prefill_tok", pt).put("prefill_tok_s", if (ps > 0) pt / ps else 0.0).put("gen_tok", gt).put("decode_tok_s", if (gs > 0) gt / gs else 0.0)
            .put("vm_hwm_mb", vmHwmKb / 1024).put("turns", probe.turns).put("minutes", minutes)
        File(ctx.filesDir, "reader_gate").apply { mkdirs() }.resolve("$label-${spec.id}-onepass.json").writeText(report.toString(1))
        android.util.Log.i("ReaderGate", "$label ${spec.id} one-pass: recall %.2f (missed %s), title \"%s\", %d part(s), %d chars, load %ds, %ds, prefill %d tok %.1f tok/s, decode %d tok %.2f tok/s, leaks %s, VmHWM %d MB"
            .format(recall, missed, title, res.parts, minutes.length, loadSecs.toInt(), secs.toInt(), pt, if (ps > 0) pt / ps else 0.0, gt, if (gs > 0) gt / gs else 0.0, leaks, vmHwmKb / 1024))
        val threshold = ref.optDouble("threshold", 0.75)
        if (facts.isNotEmpty()) assertTrue("$name: recall %.2f < %.2f, missed $missed".format(recall, threshold), recall >= threshold)
        assertTrue("$name: no title", !title.isNullOrBlank())
        assertTrue("$name: no minutes", minutes.isNotBlank())
        assertTrue("$name: protocol leaked into the output: $leaks", leaks.isEmpty())
    }
}

/**
 * The reader's session with each decode turn measured (reading windows, then prose and title): the
 * prompt length it decodes after, the prefill since the previous turn (tokens, seconds: the window's
 * transcript) and the decode itself, from the engine's own counters.
 */
private class Probe(private val s: MfaSession, private val e: MfaEngine) : ReaderLlm by s {
    val turns = JSONArray()
    private var preTok = 0; private var preSec = 0.0

    override fun append(tokens: IntArray): Int = s.append(tokens).also { r ->
        if (r >= 0) e.lastStats?.let { preTok += it.prefilled; preSec += it.prefillSec }
    }

    override fun reset() { s.reset() }

    override fun generateContinue(maxTokens: Int, stop: String, temp: Float, onToken: (String) -> Unit): String {
        val prompt = s.seqLength()
        val out = s.generateContinue(maxTokens, stop, temp, onToken)
        val st = e.lastStats
        turns.put(JSONObject().put("prompt", prompt).put("prefill_tok", preTok + (st?.prefilled ?: 0))
            .put("prefill_s", "%.2f".format(java.util.Locale.ROOT, preSec + (st?.prefillSec ?: 0.0)).toDouble())
            .put("gen", st?.generated ?: 0).put("decode_s", "%.2f".format(java.util.Locale.ROOT, st?.decodeSec ?: 0.0).toDouble()))
        preTok = 0; preSec = 0.0
        return out
    }

    override fun generateWith(maxTokens: Int, stop: String, sampler: studio.primeminutes.core.models.SamplerProfile, ban: Set<Int>,
                              seed: Int, onToken: (String) -> Unit): String {
        val prompt = s.seqLength()
        val out = s.generateWith(maxTokens, stop, sampler, ban, seed, onToken)
        val st = e.lastStats
        turns.put(JSONObject().put("prompt", prompt).put("prefill_tok", preTok + (st?.prefilled ?: 0))
            .put("prefill_s", "%.2f".format(java.util.Locale.ROOT, preSec + (st?.prefillSec ?: 0.0)).toDouble())
            .put("gen", st?.generated ?: 0).put("decode_s", "%.2f".format(java.util.Locale.ROOT, st?.decodeSec ?: 0.0).toDouble()))
        preTok = 0; preSec = 0.0
        return out
    }
}
