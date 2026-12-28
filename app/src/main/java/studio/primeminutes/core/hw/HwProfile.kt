package studio.primeminutes.core.hw

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** The user's thread choice: Auto follows the benchmark, the others force a count. */
enum class ThreadMode(val fixed: Int?) { AUTO(null), T2(2), T3(3), T4(4), T5(5), T6(6), T7(7), T8(8), T9(9), T10(10), T11(11), T12(12), T13(13), T14(14), T15(15), T16(16) }

/**
 * Pure rules turning the CPU layout and the benchmark into a thread count for the native engines
 * (ASR + diarization, the reader). No Android types, so they are unit-tested on the JVM.
 */
object ThreadPolicy {
    /** Cores above the efficiency cluster (all of them when the SoC reports a single frequency). */
    fun upperCores(freqs: List<Long>, cores: Int): Int {
        if (freqs.isEmpty()) return cores
        val low = freqs.min()
        return freqs.count { it > low }.takeIf { it > 0 } ?: freqs.size
    }

    /** 2 performance + 6 efficiency cores (Exynos 1280 and the like): 2 threads decode faster than spilling onto the small ones. */
    fun twoPlusSix(freqs: List<Long>, cores: Int): Boolean = cores == 8 && freqs.size == 8 && upperCores(freqs, cores) == 2

    /** Without a benchmark: the upper cores, 2..4 (the benchmark is what earns 5 or 6), never more than the phone has. */
    fun heuristic(freqs: List<Long>, cores: Int): Int = clamp(minOf(upperCores(freqs, cores), 4), cores)

    /** Counts worth measuring: every count from 2 to all the cores; [pick] keeps the point where more threads stop paying. */
    fun candidates(cores: Int): List<Int> = (2..cores).toList().ifEmpty { listOf(1) }

    /** The fewest threads within [slack] of the best throughput: extra threads that buy nothing only compete with the rest of the app. */
    fun pick(scores: Map<Int, Double>, slack: Double = 0.05): Int? {
        val best = scores.values.maxOrNull() ?: return null
        return scores.filterValues { it >= best * (1 - slack) }.keys.min()
    }

    /** [capped]: a reading failed at a higher count on this phone — stay at 2 until the next benchmark. */
    fun resolve(mode: ThreadMode, benched: Int?, heuristic: Int, capped: Boolean, cores: Int): Int {
        mode.fixed?.let { return it.coerceAtLeast(2).coerceAtMost(cores.coerceAtLeast(1)) }   // manual: any count up to the cores
        val base = benched ?: heuristic
        return clamp(if (capped) minOf(base, 2) else base, cores)
    }

    /**
     * Thread cap for the X-ASR LiteRT graph (issue #133). Since LiteRT 2.4.0 (commit 724a247c),
     * CompiledModel propagates `num_threads` to `Interpreter::SetNumThreads`, spawning a competing
     * `ruy::ThreadPool` alongside XNNPACK's `pthreadpool` for X-ASR's 78 undelegated
     * `DEPTHWISE_CONV_2D` ops. Capping X-ASR to the non-little cores (`upperCores`) avoids severe
     * contention on 2+6 SoCs (e.g. Exynos 1280) while Sortformer keeps the full [threads] budget.
     */
    fun xasrThreads(threads: Int, freqs: List<Long>, cores: Int): Int {
        val safeThreads = threads.coerceAtLeast(1)
        val upper = if (freqs.size == cores && cores > 0) upperCores(freqs, cores) else safeThreads
        return minOf(safeThreads, upper).coerceAtLeast(1)
    }

    /** The floor of 2 stops a misread topology from handing XNNPACK one thread (roughly half the throughput). */
    private fun clamp(n: Int, cores: Int): Int = n.coerceAtLeast(2).coerceAtMost(cores.coerceAtLeast(1))
}

/** What the hardware check found, and what the engines will use. */
data class HwProfile(
    val cores: Int,
    val upperCores: Int,
    val totalRamMb: Long,
    val soc: String,
    val mode: ThreadMode,
    val benchThreads: Int?,
    val benchScores: Map<Int, Double>,
    val capped: Boolean,
    val threads: Int,
)

/**
 * Detects the phone (cores per frequency tier, RAM, SoC), keeps a tiny benchmark's verdict and
 * hands the engines their thread count. The benchmark runs once per SoC + app version, on first
 * launch, and on demand from Settings; until it has run, the topology heuristic applies.
 */
object HwInfo {
    private const val PREFS = "primeminutes_hw"
    private val cores = Runtime.getRuntime().availableProcessors()
    fun cores(): Int = cores
    private val freqs: List<Long> by lazy {
        runCatching {
            (0 until cores).mapNotNull { c ->
                File("/sys/devices/system/cpu/cpu$c/cpufreq/cpuinfo_max_freq")
                    .takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
            }
        }.getOrDefault(emptyList())
    }
    private val soc: String = if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL.isNotBlank() && Build.SOC_MODEL != "unknown")
        Build.SOC_MODEL else "${Build.HARDWARE}/${Build.BOARD}"
    private val benchRunning = AtomicInteger(0)

    /** Re-measure when the phone's SoC, core count or the app's native code changes. */
    private fun key(context: Context): String {
        val v = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        return "$soc|$cores|$v"
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun mode(context: Context): ThreadMode =
        runCatching { ThreadMode.valueOf(prefs(context).getString("mode", null) ?: "AUTO") }.getOrDefault(ThreadMode.AUTO)

    fun setMode(context: Context, mode: ThreadMode) = prefs(context).edit().putString("mode", mode.name).apply()

    fun profile(context: Context): HwProfile {
        val p = prefs(context)
        val fresh = p.getString("benchKey", null) == key(context)
        val scores = if (fresh) parseScores(p.getString("scores", null)) else emptyMap()
        // On a 2+6 SoC Auto means 2, whatever the synthetic benchmark says; a manual choice still wins.
        val little = ThreadPolicy.twoPlusSix(freqs, cores)
        val benched = if (fresh) p.getInt("benchThreads", 0).takeIf { it > 0 }?.let { if (little) 2 else it } else null
        val capped = fresh && p.getBoolean("capped", false)
        val m = mode(context)
        val mi = android.app.ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mi)
        return HwProfile(
            cores = cores, upperCores = ThreadPolicy.upperCores(freqs, cores), totalRamMb = mi.totalMem shr 20,
            soc = soc, mode = m, benchThreads = benched, benchScores = scores, capped = capped,
            threads = ThreadPolicy.resolve(m, benched, if (little) 2 else ThreadPolicy.heuristic(freqs, cores), capped, cores),
        )
    }

    /** The thread count for the native engines. */
    fun threads(context: Context): Int = profile(context).threads

    /** Thread count for X-ASR: capped to non-little cores while Sortformer keeps [threads]. */
    fun xasrThreads(context: Context, threads: Int = threads(context)): Int =
        ThreadPolicy.xasrThreads(threads, freqs, cores)

    /** Key of the stored benchmark results: SoC, cores and app version. */
    fun benchKey(context: Context): String = key(context)

    fun benchDone(context: Context): Boolean = prefs(context).getString("benchKey", null) == key(context)

    /** Live ASR + reader at once also needs cores for both: below six they would fight over them. */
    fun liveCapable(): Boolean = cores >= 6

    /** A reading failed with more than 2 threads: stay at 2 on this phone (the queue retries the recording). */
    fun reportReadFailure(context: Context) {
        if (mode(context) != ThreadMode.AUTO || threads(context) <= 2) return
        prefs(context).edit().putString("benchKey", key(context)).putBoolean("capped", true).apply()
    }

    /** Runs the benchmark unless it already ran for this phone and app version ([force] re-runs it). Returns the profile. */
    suspend fun ensureBench(context: Context, force: Boolean = false): HwProfile {
        if ((force || !benchDone(context)) && benchRunning.compareAndSet(0, 1)) {
            try {
                val scores = withContext(Dispatchers.Default) { ThreadBench.run(ThreadPolicy.candidates(cores)) }
                val best = ThreadPolicy.pick(scores)
                prefs(context).edit().putString("benchKey", key(context)).putString("scores", JSONObject(scores.mapKeys { it.key.toString() }).toString())
                    .putInt("benchThreads", best ?: 0).putBoolean("capped", false).apply()
            } finally { benchRunning.set(0) }
        }
        return profile(context)
    }

    private fun parseScores(s: String?): Map<Int, Double> = runCatching {
        val o = JSONObject(s ?: return emptyMap())
        o.keys().asSequence().associate { it.toInt() to o.getDouble(it) }
    }.getOrDefault(emptyMap())
}
