package studio.primeminutes.core.library

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import java.io.File
import kotlin.math.abs

/**
 * Moments the user marked while recording (seconds into the audio). A small JSON array: beside the
 * capture WAV while it is recorded, then inside the meeting's library entry.
 */
object Bookmarks {
    private const val FILE = "bookmarks.json"
    private const val DEDUPE_S = 2.0

    /** [marks] with [atSec], unless one is already within a couple of seconds. */
    fun add(marks: List<Double>, atSec: Double): List<Double> =
        if (marks.any { abs(it - atSec) < DEDUPE_S }) marks else (marks + atSec).sorted()

    fun load(file: File): List<Double> = runCatching {
        val a = JSONArray(file.readText())
        (0 until a.length()).map { a.getDouble(it) }
    }.getOrDefault(emptyList())

    fun save(file: File, marks: List<Double>) {
        runCatching { file.writeTextAtomic(JSONArray().also { a -> marks.forEach { a.put(it) } }.toString()) }
    }

    fun of(entryDir: File?): List<Double> = if (entryDir == null) emptyList() else load(File(entryDir, FILE))

    /** Where the marks of a capture still being written to [wav] are kept. */
    fun sidecar(wav: File) = File(wav.parentFile, wav.nameWithoutExtension + ".bookmarks")

    /** The capture [wav] became the entry [dir]: its marks go with it. */
    fun moveInto(wav: File, dir: File) {
        val from = sidecar(wav)
        if (!from.exists()) return
        val marks = load(from)
        if (marks.isNotEmpty()) save(File(dir, FILE), marks)
        from.delete()
    }

    /** Indices into [starts] (line start times) of the lines being spoken at a mark. */
    fun markedLines(starts: List<Double>, marks: List<Double>): Set<Int> = marks.mapNotNull { at ->
        var best = -1
        for (i in starts.indices) if (starts[i] <= at && (best < 0 || starts[i] >= starts[best])) best = i
        best.takeIf { it >= 0 } ?: starts.indices.firstOrNull()
    }.toSet()
}

/** The marks of the capture in progress: the recording run owns the clock, the screen marks. */
object LiveBookmarks {
    private var wav: File? = null
    private var clock: (() -> Double)? = null
    val marks = MutableStateFlow<List<Double>>(emptyList())

    @Synchronized fun begin(capture: File, seconds: () -> Double) {
        wav = capture
        clock = seconds
        marks.value = Bookmarks.load(Bookmarks.sidecar(capture))
    }

    /** Only the run that owns [capture] ends it: "Split & next" starts another run meanwhile. */
    @Synchronized fun end(capture: File) {
        if (wav == capture) { wav = null; clock = null }
    }

    /** Mark this moment; returns it, or null when nothing is recording. */
    @Synchronized fun mark(): Double? {
        val file = wav ?: return null
        val at = clock?.invoke() ?: return null
        val next = Bookmarks.add(marks.value, at)
        if (next != marks.value) {
            marks.value = next
            Bookmarks.save(Bookmarks.sidecar(file), next)
        }
        return at
    }
}
