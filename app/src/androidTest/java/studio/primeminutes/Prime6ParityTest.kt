package studio.primeminutes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.llm.MfaEngine
import studio.primeminutes.core.llm.SpTokenizer
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelManager
import java.io.File
import kotlinx.coroutines.launch

/**
 * Token parity of the app's split-graph loader with the maintainer's reference driver (`mfa_host` of HF
 * Luigi/Prime6-mfa-engine @0218b137): two fixed prompts, greedy (temp 0), 64 new tokens. One prompt is short, the
 * other is ~1,500 tokens so the SWA-512 ring wraps. Writes files/prime6_parity/<model>.{ids,out}: the prompt ids
 * (one line per prompt, the reference driver's input format) and the app's greedy ids; the comparison with
 * `mfa_host DIR MAIN <model>.ids 64` runs outside (first divergence index).
 *   adb shell am instrument -w -e class studio.primeminutes.Prime6ParityTest -e llm prime6-3.5gb <runner>
 */
@RunWith(AndroidJUnit4::class)
class Prime6ParityTest {
    @Test fun greedy() {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val spec = LlmRegistry.byId(InstrumentationRegistry.getArguments().getString("llm") ?: LlmRegistry.PRIME6_ID)
        val threads = InstrumentationRegistry.getArguments().getString("threads")?.toIntOrNull() ?: 4
        val mm = ModelManager(ctx)
        assumeTrue("model ${spec.id} not installed", mm.llmReady(spec))
        val dir = mm.llmDir(spec)
        val tok = SpTokenizer.load(File(dir, spec.tokenizerFile).path)
        val t = spec.template
        fun chat(user: String) = intArrayOf(t.bosId) + tok.encode(t.user) + tok.encode(user) + tok.encode(t.end + t.sep + t.model)
        val weiya = JSONObject(ins.context.assets.open("reader_gate/weiya.json").bufferedReader().readText()).getJSONArray("utterances")
        val transcript = (0 until weiya.length()).joinToString("\n") { i -> weiya.getJSONObject(i).let { u ->
            "[${(u.getDouble("start") / 60).toInt()}:%02d] S${if (u.isNull("speaker")) 0 else u.getInt("speaker") + 1}: ${u.getString("text")}".format(u.getDouble("start").toInt() % 60) } }
        val prompts = listOf(
            chat("請用一句話介紹台灣的首都。"),
            chat(spec.card.onePass!!.prompt.replace("{transcript}", transcript)),
        )
        val main = File(dir, spec.mainFile)
        val e = MfaEngine.load(main.parentFile!!.path, ctx = spec.maxCtx, threads = threads,
            weightCache = File(dir, ModelManager.WEIGHT_CACHE).path, main = main.path, stopIds = t.stopIds)
        val outs = try {
            prompts.map { p -> e.reset(); e.generate(p, 64, 0f, 1, 1f, 1).also {
                android.util.Log.i("Prime6Parity", "${spec.id} prompt ${p.size} tok: prefill %.1f tok/s, decode %.2f tok/s"
                    .format(e.lastStats!!.prefilled / e.lastStats!!.prefillSec, e.lastStats!!.generated / e.lastStats!!.decodeSec)) } }
        } finally { e.close(); tok.close() }
        val out = File(ctx.filesDir, "prime6_parity").apply { mkdirs() }
        out.resolve("${spec.id}.ids").writeText(prompts.joinToString("\n") { it.joinToString(" ") } + "\n")
        out.resolve("${spec.id}.out").writeText(outs.joinToString("\n") { it.joinToString(" ") } + "\n")
        outs.forEachIndexed { i, o -> android.util.Log.i("Prime6Parity", "${spec.id} prompt $i (${prompts[i].size} tok): ${o.joinToString(" ")}") }
    }

    /**
     * Co-resident memory: the live ASR + diarization engine streams a clip (looped) while the reader prefills a
     * ~1,500-token prompt and decodes 64 tokens. Logs VmHWM (peak RSS) of the process, and the reader-only VmHWM
     * is the gate run's. Run it in a fresh process (one class per instrumentation).
     */
    @Test fun coResident(): Unit = kotlinx.coroutines.runBlocking {
        val ins = InstrumentationRegistry.getInstrumentation()
        val ctx = ins.targetContext
        val spec = LlmRegistry.byId(InstrumentationRegistry.getArguments().getString("llm") ?: LlmRegistry.PRIME6_ID)
        val mm = ModelManager(ctx)
        assumeTrue("model ${spec.id} not installed", mm.llmReady(spec))
        val ms = studio.primeminutes.core.models.AsrRegistry.DEFAULT_MS
        assumeTrue("speech engine not installed", mm.asrReady(ms))
        fun hwm() = File("/proc/self/status").readLines().first { it.startsWith("VmHWM") }.filter(Char::isDigit).toLong() / 1024
        fun rss() = File("/proc/self/status").readLines().first { it.startsWith("VmRSS") }.filter(Char::isDigit).toLong() / 1024
        val pcm = readWav16kMono(ins.context.assets.open("two-speaker.wav"))
        val f = mm.asrEngineFiles(ms)!!
        // As the app: the LiteRT host engine (the only backend of this ggml-free build).
        val asr = studio.primeminutes.core.asr.NemoStreamEngine(f.host, threads = 2, backend = "litert_host", xasrTflite = f.litert.xasr,
            diarTflite = f.litert.diar, diarPreF32 = f.litert.preEncode, tokenOffsetMs = f.tokenOffsetMs)
        val dir = mm.llmDir(spec)
        val main = File(dir, spec.mainFile)
        val tok = SpTokenizer.load(File(dir, spec.tokenizerFile).path)
        val e = MfaEngine.load(main.parentFile!!.path, ctx = spec.maxCtx, threads = 4,
            weightCache = File(dir, ModelManager.WEIGHT_CACHE).path, main = main.path, stopIds = spec.template.stopIds)
        var maxRss = 0L
        try {
            val job = kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Default) {
                val chunks = kotlinx.coroutines.flow.flow {
                    repeat(6) { var i = 0; while (i < pcm.size) { val k = minOf(i + 2048, pcm.size); emit(pcm.copyOfRange(i, k)); i = k } }
                }
                asr.transcribeLive(chunks).collect { maxRss = maxOf(maxRss, rss()) }
            }
            val ids = intArrayOf(spec.template.bosId) + tok.encode("會議逐字稿。".repeat(300))
            e.reset(); e.generate(ids, 64, 0f, 1, 1f, 1) { maxRss = maxOf(maxRss, rss()); true }
            job.join()
        } finally { e.close(); tok.close(); asr.close() }
        android.util.Log.i("Prime6Parity", "${spec.id} co-resident (ASR+diarization + reader): VmHWM ${hwm()} MB, max sampled RSS $maxRss MB, totalMem ${studio.primeminutes.core.config.ConfigStore.totalMem(ctx) shr 20} MB")
    }
}
