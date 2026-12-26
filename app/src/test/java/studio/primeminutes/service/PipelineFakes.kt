package studio.primeminutes.service

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import studio.primeminutes.core.alerts.KeywordAlertMatcher
import studio.primeminutes.core.alerts.KeywordAlertSink
import studio.primeminutes.core.asr.LiveAsrEngine
import studio.primeminutes.core.audio.WavWriter
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.models.ModelManager
import studio.primeminutes.core.text.OpenCcConverter
import java.io.File
import java.util.Collections

/**
 * Robolectric here runs without the merged app resources: strings read back as "#<id>" (the same
 * convention as SessionReducerTest), everything else is the application context.
 */
@Suppress("DEPRECATION")
internal fun stringlessContext(base: Context): Context = object : android.content.ContextWrapper(base) {
    private val res = object : android.content.res.Resources(base.assets, base.resources.displayMetrics, base.resources.configuration) {
        override fun getString(id: Int) = "#$id"
        override fun getString(id: Int, vararg formatArgs: Any?) = "#$id"
        override fun getText(id: Int): CharSequence = "#$id"
    }
    override fun getResources(): android.content.res.Resources = res
    override fun getApplicationContext(): Context = this
}

/** A service whose foreground Android refuses for some types, as for the microphone from the background, or for
 *  data sync once the day's budget is used up. */
@org.robolectric.annotation.Implements(android.app.Service::class)
class PickyForeground : org.robolectric.shadows.ShadowService() {
    val refused: MutableSet<Int> = java.util.Collections.synchronizedSet(HashSet())
    /** The types it became foreground with, in order. */
    val types: MutableList<Int> = Collections.synchronizedList(ArrayList())
    @org.robolectric.annotation.Implementation
    public override fun startForeground(id: Int, notification: android.app.Notification?, foregroundServiceType: Int) {
        if (foregroundServiceType in refused) throw IllegalStateException("foreground type $foregroundServiceType refused")
        super.startForeground(id, notification, foregroundServiceType)
        types += foregroundServiceType
    }
}

/** A [ReaderWorker] that queues tasks but never reads them: its loop is launched on a dead scope. */
internal fun inertReader(ctx: Context) = ReaderWorker(inertReaderHost(ctx))

internal fun inertReaderHost(ctx: Context) = object : ReaderWorker.Host {
    override val context = ctx
    override val scope = CoroutineScope(Job().apply { cancel() })
    override suspend fun emitEvent(e: TranscriptEvent) {}
    override suspend fun emitDownloadStatus(text: String) {}
    override fun updateNotification(text: String) {}
    override fun notifyItemFailed(title: String) {}
    override fun notifySessionReady(title: String) {}
    override fun dlBegin(key: String, totalBytes: Long) {}
    override fun dlEnd(key: String) {}
    override fun reportDownload(gen: Int, key: String, msgRes: Int, frac: Float) {}
    override fun downloadsDone(gen: Int) {}
    override fun releaseDownloadLine() {}
    override fun transcriptFingerprint(cfg: TranscriptionConfig) = FakePipelineHost.FP
    override fun outputConverter(cfg: TranscriptionConfig): OpenCcConverter? = null
    override fun threads() = 1
    override fun onReaderIdle() {}
}

/** One utterance per [perSec] seconds of fed audio; the last one stays provisional until the end. */
internal class ScriptedEngine(
    private val speakers: Int = 2,
    private val perSec: Double = 0.5,
    /** Pause per fed block, so a file run lasts long enough to be stopped mid-ASR. */
    private val blockDelayMs: Long = 0,
) : LiveAsrEngine {
    override var speakerCount: Int? = null
    @Volatile var closed = false
    /** Runs on the engine's thread as it closes: block here for a native call deaf to cancellation. */
    @Volatile var onClose: () -> Unit = {}
    /** Runs once the audio is over, before the final pass. */
    @Volatile var onFinal: suspend () -> Unit = {}
    @Volatile var fedSamples = 0L

    private fun utts(sec: Double) = (0 until (sec / perSec).toInt()).map { i ->
        TranscriptEvent.Utterance(i, "line $i", i * perSec, (i + 1) * perSec, i % speakers)
    }

    override fun transcribeLive(chunks: Flow<FloatArray>): Flow<TranscriptEvent> = flow {
        var last = 0
        chunks.collect { c ->
            if (blockDelayMs > 0) kotlinx.coroutines.delay(blockDelayMs)
            fedSamples += c.size
            val u = utts(fedSamples / 16_000.0)
            if (u.size > last) { last = u.size; emit(TranscriptEvent.UtteranceSnapshot(u, stable = u.size - 1)) }
        }
        onFinal()
        val final = utts(fedSamples / 16_000.0)
        speakerCount = speakers
        emit(TranscriptEvent.UtteranceSnapshot(final, stable = final.size))
    }

    override fun close() { closed = true; onClose() }
}

/** Records what the pipelines ask of the service. */
internal class FakePipelineHost(
    override val context: Context,
    override val scope: CoroutineScope,
    val engine: LiveAsrEngine = ScriptedEngine(),
    private val durationSec: Double = 0.0,
    /** A fresh engine per run (the queue runs one per item); defaults to the one [engine]. */
    private val nextEngine: () -> LiveAsrEngine = { engine },
) : PipelineHost {
    override val reader = inertReader(context)
    val events: MutableList<TranscriptEvent> = Collections.synchronizedList(ArrayList())
    val foreground: MutableList<Boolean> = Collections.synchronizedList(ArrayList())
    var enginesCreated = 0
    val failedItems: MutableList<String> = Collections.synchronizedList(ArrayList())
    /** Called at the top of every pipeline run (its model check): throw here to fail that run. */
    @Volatile var onEnsureModels: () -> Unit = {}

    /** Called for every event after it is recorded (e.g. the UI reacting to RecordingSaved). */
    @Volatile var onEvent: (TranscriptEvent) -> Unit = {}

    override suspend fun emitEvent(e: TranscriptEvent) { events += e; onEvent(e) }
    /** The run each foreground or notification change came from. */
    val speakers: MutableList<PipelineRun?> = Collections.synchronizedList(ArrayList())
    override fun updateNotification(run: PipelineRun?, text: String) { speakers += run }
    val storageNotices: MutableList<String> = Collections.synchronizedList(ArrayList())
    override fun notifyCaptureStorage(text: String) { storageNotices += text }
    /** Android refuses the data-sync foreground (the day's budget is used up). */
    @Volatile var refuseProcessing = false
    override fun startForegroundTyped(run: PipelineRun?, recording: Boolean, text: String): Boolean {
        speakers += run
        foreground += recording
        return recording || !refuseProcessing
    }
    override fun transcriptFingerprint(cfg: TranscriptionConfig) = FP
    override fun outputConverter(cfg: TranscriptionConfig): OpenCcConverter? = null
    override fun transcriptConverter(): OpenCcConverter? = null
    override suspend fun ensureEngineModels(models: ModelManager) = onEnsureModels()
    override fun createEngine(models: ModelManager): LiveAsrEngine { enginesCreated++; return nextEngine() }
    /** Runs as the source's length is read, before anything is decoded. */
    @Volatile var onProbe: () -> Unit = {}
    override fun probeDurationSec(uri: Uri): Double { onProbe(); return durationSec }
    override fun notifyItemFailed(title: String) { failedItems += title }
    override val keywordAlerts = RecordingAlerts()

    /** Pause per decoded block, so an import can be stopped mid-decode. */
    @Volatile var decodeDelayMs = 0L
    /** Runs as the decoder starts: throw here for a file it cannot read. */
    @Volatile var onDecode: () -> Unit = {}
    /** Sources handed to the decoder (the "MediaCodec" here reads a test WAV of any name). */
    val decoded: MutableList<String> = Collections.synchronizedList(ArrayList())
    override fun decodeToWav16k(uri: Uri, dest: File, onChunk: (FloatArray, Int) -> Unit): Long {
        decoded += uri.toString()
        onDecode()
        var n = 0L
        WavWriter(dest).use { w ->
            kotlinx.coroutines.runBlocking {
                wavChunks(File(uri.path!!)).collect { b ->
                    if (decodeDelayMs > 0) Thread.sleep(decodeDelayMs)
                    w.write(b); n += b.size
                    onChunk(b, b.size)
                }
            }
        }
        return n
    }

    inline fun <reified T : TranscriptEvent> of(): List<T> = synchronized(events) { events.filterIsInstance<T>() }

    companion object { const val FP = "fp" }
}

/** The name/keyword alerts a recording raised (#53): none unless [words] are set. */
internal class RecordingAlerts(@Volatile var words: List<String> = emptyList()) : KeywordAlertSink {
    val begun: MutableList<Long> = Collections.synchronizedList(ArrayList())
    val hits: MutableList<Pair<Long, KeywordAlertMatcher.Hit>> = Collections.synchronizedList(ArrayList())
    val ended: MutableList<Long> = Collections.synchronizedList(ArrayList())
    override fun words() = words
    override fun begin(run: Long) { begun += run }
    override fun alert(run: Long, hit: KeywordAlertMatcher.Hit) { hits += run to hit }
    override fun end(run: Long) { ended += run }
}

/** A canonical 16 kHz mono work WAV with a little signal in it. */
internal fun testWav(file: File, seconds: Double): File {
    file.parentFile?.mkdirs()
    val n = (seconds * 16_000).toInt()
    WavWriter(file).use { w -> w.write(FloatArray(n) { (if (it % 40 < 20) 0.2f else -0.2f) }) }
    return file
}
