package studio.primeminutes.core.models

import studio.primeminutes.BuildConfig
import java.io.File

/**
 * Names of the XNNPACK weight caches the LiteRT graphs leave in the models folder (built by `cpp/weight_cache.h`).
 *
 * A cache only serves the LiteRT version that wrote it: another one opens it without an error, then packs every weight
 * again in private memory at each load and never replaces the file (docs/design/litert-weight-cache.md). So the version
 * is in the name — an upgrade and a rollback both start from a missing cache — and [sweepStale] deletes the others.
 */
internal object WeightCaches {
    const val VERSION = BuildConfig.LITERT_VERSION

    /** The summarizer's, at the root of its folder. */
    const val LLM = "weights.litert-$VERSION.xnnpack_cache"

    /** The one next to the speech, diarization or voice graph [tflite] (`weight_cache::beside`). */
    fun beside(tflite: String) = "$tflite.litert-$VERSION.wcache"

    /** What a build writes to before it is complete. */
    const val TMP_SUFFIX = ".tmp"

    // Unversioned names: every release up to 0.61.0.
    private val LLM_CACHE = Regex("""weights(\.litert-[^/]+)?\.xnnpack_cache""")
    private val GRAPH_CACHE = Regex(""".+\.tflite(\.litert-[^/]+)?\.wcache""")

    /** [name] is a weight cache, finished or not, of a LiteRT version other than this app's. */
    fun isStale(name: String): Boolean {
        val n = name.removeSuffix(TMP_SUFFIX)
        return when {
            LLM_CACHE.matches(n) -> n != LLM
            GRAPH_CACHE.matches(n) -> !n.endsWith(".litert-$VERSION.wcache")
            else -> false
        }
    }

    /**
     * Deletes the caches of the other versions under [modelsDir] and returns the bytes given back. Nothing in this app
     * opens those names, and one still mapped by a dying process stays readable to it until it ends. This version's own
     * files are left alone, a temporary one included: it may be a build under way, and the next build replaces it.
     */
    fun sweepStale(modelsDir: File): Long {
        var freed = 0L
        modelsDir.walkTopDown().filter { it.isFile && isStale(it.name) }.toList().forEach { f ->
            val bytes = f.length()
            if (f.delete()) freed += bytes
        }
        return freed
    }

    /** Deletes the caches of the graph [tflite] in [dir], whatever the version. */
    fun deleteBeside(dir: File, tflite: String) {
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("$tflite.") && it.name.removeSuffix(TMP_SUFFIX).endsWith(".wcache") }
            .forEach { it.delete() }
    }
}
