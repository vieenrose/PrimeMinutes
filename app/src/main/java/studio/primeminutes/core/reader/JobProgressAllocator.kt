package studio.primeminutes.core.reader

import studio.primeminutes.core.events.SummaryEngineFlavor
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max

/**
 * Monotonic progress allocator (0.00f..0.99f during active work, 1.00f only on DB commit)
 * across all four summarization entry paths and both Prime6 / Prime8 engine flavors.
 */
class JobProgressAllocator(
    val entryPath: EntryPath,
    val engineFlavor: SummaryEngineFlavor = SummaryEngineFlavor.PRIME6,
    totalTokens: Int = 0,
    partBudget: Int = 1,
    val targetReplyChars: Int = if (engineFlavor == SummaryEngineFlavor.PRIME8) 450 else 750,
) {
    enum class EntryPath {
        IMPORT_NORMAL,
        IMPORT_LOW_RAM,
        POST_STOP_LIVE,
        RESUMMARIZE,
    }

    val estimatedParts: Int = if (totalTokens <= 0 || partBudget <= 0) {
        1
    } else {
        max(1, ceil(totalTokens.toDouble() / partBudget.toDouble()).toInt())
    }

    var currentProgress: Float = 0f
        private set

    private data class Weights(
        val asrStart: Float,
        val asrEnd: Float,
        val warmStart: Float,
        val warmEnd: Float,
        val prefillStart: Float,
        val prefillEnd: Float,
        val decodeStart: Float,
        val decodeEnd: Float,
        val titleStart: Float,
        val titleEnd: Float,
    )

    private val weights: Weights = when (entryPath) {
        EntryPath.IMPORT_NORMAL -> when (engineFlavor) {
            SummaryEngineFlavor.PRIME6 -> Weights(
                asrStart = 0.00f, asrEnd = 0.65f,
                warmStart = 0.65f, warmEnd = 0.65f,
                prefillStart = 0.65f, prefillEnd = 0.75f,
                decodeStart = 0.75f, decodeEnd = 0.94f,
                titleStart = 0.94f, titleEnd = 0.99f,
            )
            SummaryEngineFlavor.PRIME8 -> Weights(
                asrStart = 0.00f, asrEnd = 0.65f,
                warmStart = 0.65f, warmEnd = 0.65f,
                prefillStart = 0.65f, prefillEnd = 0.75f,
                titleStart = 0.75f, titleEnd = 0.80f,
                decodeStart = 0.80f, decodeEnd = 0.99f,
            )
        }
        EntryPath.IMPORT_LOW_RAM -> when (engineFlavor) {
            SummaryEngineFlavor.PRIME6 -> Weights(
                asrStart = 0.00f, asrEnd = 0.55f,
                warmStart = 0.55f, warmEnd = 0.60f,
                prefillStart = 0.60f, prefillEnd = 0.75f,
                decodeStart = 0.75f, decodeEnd = 0.94f,
                titleStart = 0.94f, titleEnd = 0.99f,
            )
            SummaryEngineFlavor.PRIME8 -> Weights(
                asrStart = 0.00f, asrEnd = 0.55f,
                warmStart = 0.55f, warmEnd = 0.60f,
                prefillStart = 0.60f, prefillEnd = 0.75f,
                titleStart = 0.75f, titleEnd = 0.80f,
                decodeStart = 0.80f, decodeEnd = 0.99f,
            )
        }
        EntryPath.POST_STOP_LIVE -> when (engineFlavor) {
            SummaryEngineFlavor.PRIME6 -> Weights(
                asrStart = 0.00f, asrEnd = 0.15f,
                warmStart = 0.15f, warmEnd = 0.15f,
                prefillStart = 0.15f, prefillEnd = 0.40f,
                decodeStart = 0.40f, decodeEnd = 0.92f,
                titleStart = 0.92f, titleEnd = 0.99f,
            )
            SummaryEngineFlavor.PRIME8 -> Weights(
                asrStart = 0.00f, asrEnd = 0.15f,
                warmStart = 0.15f, warmEnd = 0.15f,
                prefillStart = 0.15f, prefillEnd = 0.40f,
                titleStart = 0.40f, titleEnd = 0.50f,
                decodeStart = 0.50f, decodeEnd = 0.99f,
            )
        }
        EntryPath.RESUMMARIZE -> when (engineFlavor) {
            SummaryEngineFlavor.PRIME6 -> Weights(
                asrStart = 0.00f, asrEnd = 0.00f,
                warmStart = 0.00f, warmEnd = 0.08f,
                prefillStart = 0.08f, prefillEnd = 0.30f,
                decodeStart = 0.30f, decodeEnd = 0.92f,
                titleStart = 0.92f, titleEnd = 0.99f,
            )
            SummaryEngineFlavor.PRIME8 -> Weights(
                asrStart = 0.00f, asrEnd = 0.00f,
                warmStart = 0.00f, warmEnd = 0.08f,
                prefillStart = 0.08f, prefillEnd = 0.30f,
                titleStart = 0.30f, titleEnd = 0.40f,
                decodeStart = 0.40f, decodeEnd = 0.99f,
            )
        }
    }

    fun onAsrProgress(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        return advance(lerp(weights.asrStart, weights.asrEnd, f))
    }

    fun onModelWarm(fraction: Float = 1f): Float {
        val f = fraction.coerceIn(0f, 1f)
        return advance(lerp(weights.warmStart, weights.warmEnd, f))
    }

    fun onPrefillProgress(prefilledChars: Int, totalChars: Int): Float {
        val f = if (totalChars <= 0) 1f else (prefilledChars.toFloat() / totalChars.toFloat()).coerceIn(0f, 1f)
        return advance(lerp(weights.prefillStart, weights.prefillEnd, f))
    }

    /**
     * Asymptotic decode progress for part [partIndex] (1-based) with [decodedChars] generated so far.
     * Multi-part KV resets never regress [currentProgress].
     */
    fun onDecodeProgress(partIndex: Int, decodedChars: Int, totalPartsOverride: Int = estimatedParts): Float {
        val kTotal = max(1, totalPartsOverride)
        val k = partIndex.coerceIn(1, kTotal)
        val lTarget = max(1, targetReplyChars).toDouble()
        val fDecode = (1.0 - exp(-decodedChars.coerceAtLeast(0).toDouble() / (0.65 * lTarget))).toFloat()
        val partFraction = ((k - 1).toFloat() + fDecode.coerceIn(0f, 1f)) / kTotal.toFloat()
        return advance(lerp(weights.decodeStart, weights.decodeEnd, partFraction))
    }

    fun onPartCompleted(partIndex: Int, totalPartsOverride: Int = estimatedParts): Float {
        val kTotal = max(1, totalPartsOverride)
        val k = partIndex.coerceIn(1, kTotal)
        val partFraction = k.toFloat() / kTotal.toFloat()
        return advance(lerp(weights.decodeStart, weights.decodeEnd, partFraction))
    }

    fun onTitleProgress(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        return advance(lerp(weights.titleStart, weights.titleEnd, f))
    }

    fun onFinalizing(): Float = advance(0.99f)

    fun onDone(): Float {
        currentProgress = 1.0f
        return currentProgress
    }

    private fun advance(candidate: Float): Float {
        val clamped = candidate.coerceIn(0f, 0.99f)
        currentProgress = max(currentProgress, clamped)
        return currentProgress
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float =
        start + (end - start) * fraction.coerceIn(0f, 1f)
}
