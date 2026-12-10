package studio.primeminutes

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import studio.primeminutes.core.ask.AskEngine
import studio.primeminutes.core.embed.LibraryIndexer
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.text.ChineseScript
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File

/**
 * Ask / RAG on a phone (the device half of docs/quality-eval-2026-10.md §4, which was host-only): the
 * ten reference meetings are seeded into the library of the ISOLATED test app, indexed with the app's
 * own embedder, then every question of an `ask_suite` (zh-TW, en and unanswerable ones) is asked over
 * the whole library, one fresh conversation each, with the shipped reader.
 *
 * Skipped unless the corpus is pushed (`/data/local/tmp/asksuite/<meeting>.asr.json` +
 * `<meeting>.summary.json` {title, summary}), skipped outright on the real app id (it WIPES the
 * library of the package it runs in), and skipped via `Assume` — before any wipe — when
 * `AskEngine.available` reports the embedder/reader models absent.
 *
 *   am instrument -w -e class studio.primeminutes.AskSuiteDeviceTest \
 *     [-e suite heldout|v1|both] [-e limit N] [-e lang zh|en] [-e tag run1] ...
 *
 * Writes `ask_suite_<tag>.json` (per question: answer, correct by the suite's keyword rule, latency,
 * first-token time, prompt tokens, RSS / PSS / MemAvailable) to the app's external files dir and logs
 * a one-line summary under the tag `AskSuite`.
 */
@RunWith(AndroidJUnit4::class)
class AskSuiteDeviceTest {

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val args get() = InstrumentationRegistry.getArguments()
    private val data = File("/data/local/tmp/asksuite")

    private val refuse = Regex(
        "没有提到|未提到|没有提及|未提及|没有相关|找不到|没有找到|无法回答|无法从|没有资讯|没有信息|没有记录|并未|" +
            "not mention|no mention|not (?:in|found)|no information|isn't (?:mentioned|in)|doesn't (?:mention|say)|" +
            "do not (?:mention|contain)|does not (?:mention|contain|say)|cannot find|can't find|no record",
        RegexOption.IGNORE_CASE,
    )
    private val tag = Regex("""\[{1,2}[^\]]*]{1,2}""")

    private fun meminfoKb(key: String): Long =
        File("/proc/meminfo").readLines().firstOrNull { it.startsWith("$key:") }?.filter { it.isDigit() }?.toLongOrNull() ?: -1
    private fun statusKb(key: String): Long =
        File("/proc/self/status").readLines().firstOrNull { it.startsWith("$key:") }?.filter { it.isDigit() }?.toLongOrNull() ?: -1

    @Test fun askSuiteOverTheSeededLibrary() = runBlocking {
        val ctx = inst.targetContext
        assumeTrue("never wipe the real app's library", ctx.packageName.endsWith(".androidtest"))
        assumeTrue("push the corpus to $data first", data.isDirectory && (data.listFiles()?.any { it.name.endsWith(".asr.json") } == true))
        val tagName = args.getString("tag") ?: "run"
        val which = args.getString("suite") ?: "heldout"
        val langOnly = args.getString("lang")
        val limit = args.getString("limit")?.toIntOrNull() ?: Int.MAX_VALUE

        // ---- the suite
        val suites = (if (which == "both") listOf("v1", "heldout_v1") else listOf(if (which == "heldout") "heldout_v1" else which)).flatMap { s ->
            val j = JSONObject(inst.context.assets.open("ask_suite/ask_suite_$s.json").use { String(it.readBytes()) })
            val qs = j.getJSONArray("questions")
            List(qs.length()) { qs.getJSONObject(it) }
        }.filter { langOnly == null || it.getString("lang") == langOnly }.take(limit)
        assertTrue("suite is empty", suites.isNotEmpty())

        // Availability BEFORE the wipe: a missing-model run must skip cleanly, not destroy the
        // seeded library and then fail on the model check halfway through.
        assumeTrue("Ask models not ready (embedder + reader)", AskEngine.available(ctx))

        // ---- the library: one entry per meeting, indexed
        // Hoisted out of the try below: the summary/asserts after the finally still read these.
        val results = JSONArray()
        var seedSec = 0.0
        var minAvailKb = Long.MAX_VALUE; var peakRssKb = 0L; var peakPssKb = 0L
        try {
        SessionLibrary.root(ctx).deleteRecursively()
        val src = inst.context.assets.open("en.wav").use { it.readBytes() }
        val ids = LinkedHashMap<String, String>()
        val tSeed = System.nanoTime()
        for (f in data.listFiles()!!.filter { it.name.endsWith(".asr.json") }.sortedBy { it.name }) {
            val name = f.name.removeSuffix(".asr.json")
            val a = JSONObject(f.readText()).getJSONArray("utterances")
            val utts = List(a.length()) { a.getJSONObject(it) }.map {
                TranscriptEvent.Utterance(it.getInt("index"), it.getString("text"), it.getDouble("start"), it.getDouble("end"),
                    if (it.isNull("speaker")) null else it.getInt("speaker"))
            }
            val r = JSONObject(File(data, "$name.summary.json").readText())
            val title = r.optString("title").ifBlank { name }
            val wav = File(ctx.cacheDir, "$name.wav").apply { writeBytes(src) }
            val e = requireNotNull(SessionLibrary.promoteRecording(ctx, wav, durationSec = utts.lastOrNull()?.endSec?.toInt() ?: 0)) { "promote $name" }
            val built = requireNotNull(
                SessionLibrary.attachResults(ctx, e, utts, emptyMap(), r.optString("summary"), null, title, null, "x-asr", "nemo", "prime6"),
            ) { "embed $name" }
            assertTrue("$name not indexed", LibraryIndexer.index(ctx, SessionLibrary.byId(ctx, built.id)!!))
            ids[name] = built.id
        }
        seedSec = (System.nanoTime() - tSeed) / 1e9
        val entries = ids.values.map { SessionLibrary.byId(ctx, it)!! }
        val nameOf = ids.entries.associate { it.value to it.key }
        val hans = OpenCcConverter.get(ctx, ChineseScript.SIMPLIFIED)
        android.util.Log.i("AskSuite", "seeded ${entries.size} meetings in ${"%.1f".format(seedSec)} s; ${suites.size} questions; Ask model ${AskEngine.askSpec(ctx).id}")

        fun has(text: String, groups: JSONArray): Boolean {
            val t = text.lowercase().replace(Regex("""(?<=\d)[ ,](?=\d)"""), "")
            return (0 until groups.length()).all { gi ->
                val g = groups.getJSONArray(gi); (0 until g.length()).any { t.contains(g.getString(it).lowercase()) }
            }
        }

        for ((qi, q) in suites.withIndex()) {
            AskEngine.reset(); delay(300)
            var tFirst = 0L
            var timedOut = false
            var refusedBusy = false
            val t0 = System.nanoTime()
            coroutineScope {
                val watch = launch(Dispatchers.Default) {
                    AskEngine.turns.collect { ts -> if (tFirst == 0L && ts.lastOrNull()?.answer?.isNotBlank() == true) tFirst = System.nanoTime() }
                }
                AskEngine.ask(ctx, entries, q.getString("q"), q.getString("ui"))
                delay(200)
                while (true) {
                    val t = AskEngine.turns.value.lastOrNull(); val p = AskEngine.phase.value
                    // Phase.Busy means the ask was refused (a job is running): record it and stop
                    // waiting, but the explicit asserts below fail the run on it — never pass silently.
                    if (p is AskEngine.Phase.Busy) { refusedBusy = true; break }
                    // Failed first, unconditionally: a retrieve() failure sets Failed before any
                    // turn exists (t == null), so waiting for t.done would stall the full 600 s.
                    // AskEngine publishes done=true before setting Failed, so this is safe.
                    if (p is AskEngine.Phase.Failed) break
                    if (t != null && t.done && p is AskEngine.Phase.Idle) break
                    if ((System.nanoTime() - t0) / 1e9 > 600) { timedOut = true; break }
                    delay(100)
                }
                watch.cancel()
            }
            val total = (System.nanoTime() - t0) / 1e9
            val turn = AskEngine.turns.value.lastOrNull()
            val ans = turn?.answer ?: ""
            val body = tag.replace(if (q.getString("lang") == "zh") hans.convert(ans) else ans, "")
            val unanswerable = q.isNull("meeting")
            val correct = if (unanswerable) refuse.containsMatchIn(body) else has(body, q.getJSONArray("all"))
            val retrieved = if (unanswerable) JSONObject.NULL else (turn?.excerpts ?: emptyList()).any {
                nameOf[it.entry.id] == q.getString("meeting") && has(if (q.getString("lang") == "zh") hans.convert(it.text) else it.text, q.getJSONArray("all"))
            }
            val avail = meminfoKb("MemAvailable"); val rss = statusKb("VmHWM")
            val pss = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss.toLong()
            minAvailKb = minOf(minAvailKb, avail); peakRssKb = maxOf(peakRssKb, rss); peakPssKb = maxOf(peakPssKb, pss)
            results.put(
                JSONObject().put("id", q.getString("id")).put("lang", q.getString("lang")).put("q", q.getString("q"))
                    .put("unanswerable", unanswerable).put("correct_kw", correct).put("retrieved", retrieved)
                    .put("timed_out", timedOut).put("refused_busy", refusedBusy).put("unfinished", turn?.done != true)
                    .put("phase", AskEngine.phase.value.toString()).put("answer", ans)
                    .put("total_sec", total).put("first_token_sec", if (tFirst == 0L) -1.0 else (tFirst - t0) / 1e9)
                    .put("retrieval_ms", AskEngine.lastRetrievalMs).put("prompt_tokens", AskEngine.lastPromptTokens)
                    .put("mem_available_kb", avail).put("vm_hwm_kb", rss).put("pss_kb", pss),
            )
            android.util.Log.i("AskSuite", "[${qi + 1}/${suites.size}] ${q.getString("id")} ${if (correct) "OK" else "MISS"} ${"%.1f".format(total)} s prompt ${AskEngine.lastPromptTokens} avail ${avail / 1024} MiB")
            File(ctx.getExternalFilesDir(null), "ask_suite_$tagName.json").writeText(results.toString(1))
        }
        } finally {
            // Deterministic cleanup on every path (seed failure, question failure, success):
            // the reader model is freed and the engine released before the test returns/throws.
            // NonCancellable so an external cancellation can't skip the release wait.
            withContext(kotlinx.coroutines.NonCancellable) { AskEngine.release(); delay(500) }
        }

        fun pct(pred: (JSONObject) -> Boolean, sel: (JSONObject) -> Boolean): String {
            val xs = (0 until results.length()).map { results.getJSONObject(it) }.filter(sel)
            return if (xs.isEmpty()) "n/a" else "${xs.count(pred)}/${xs.size}"
        }
        val lat = (0 until results.length()).map { results.getJSONObject(it).getDouble("total_sec") }.sorted()
        val summary = "ASKSUITE_SUMMARY tag=$tagName n=${results.length()} " +
            "zh=${pct({ it.getBoolean("correct_kw") }, { it.getString("lang") == "zh" && !it.getBoolean("unanswerable") })} " +
            "en=${pct({ it.getBoolean("correct_kw") }, { it.getString("lang") == "en" && !it.getBoolean("unanswerable") })} " +
            "unanswerable=${pct({ it.getBoolean("correct_kw") }, { it.getBoolean("unanswerable") })} " +
            "latency_p50=${"%.1f".format(lat[lat.size / 2])} p90=${"%.1f".format(lat[(lat.size * 9 / 10).coerceAtMost(lat.size - 1)])} " +
            "min_avail_mib=${minAvailKb / 1024} peak_vmhwm_mib=${peakRssKb / 1024} peak_pss_mib=${peakPssKb / 1024} seed_sec=${"%.0f".format(seedSec)}"
        android.util.Log.i("AskSuite", summary)
        File(ctx.getExternalFilesDir(null), "ask_suite_$tagName.summary.txt").writeText(summary + "\n")
        assertTrue("some question hit the 600 s timeout, was refused (Phase.Busy), failed or stayed unfinished: see ask_suite_$tagName.json",
            (0 until results.length()).none { idx ->
                val o = results.getJSONObject(idx)
                o.optBoolean("timed_out") || o.optBoolean("refused_busy") || o.optBoolean("unfinished") ||
                    o.getString("phase").contains("Failed") || o.getString("phase").contains("Busy")
            })
        Unit
    }
}
