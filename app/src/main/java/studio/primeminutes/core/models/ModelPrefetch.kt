package studio.primeminutes.core.models

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import studio.primeminutes.core.config.ConfigStore

/**
 * The first-use model downloads, with the user's say: how much is left to fetch, on which kind of
 * network the user agreed to fetch it ([DownloadPlan.Consent], persisted), and a background prefetch
 * that runs once the user said "download now" (or "Wi-Fi only" and the phone is on Wi-Fi). The
 * pipelines still download what they need themselves (same files, same per-file lock in
 * [ModelManager]), so a prefetch cut short only means they resume it.
 */
object ModelPrefetch {
    private const val TAG = "primeminutes-prefetch"
    private const val PREFS = "primeminutes_downloads"
    private const val KEY_CONSENT = "consent"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    /** A running prefetch: the fraction done and the bytes it fetches in all. */
    /** One model of the download (speech = ASR + diarization, or the AI notes reader) and how far it is. */
    data class Part(val kind: String, val bytes: Long, val fraction: Float)
    data class Status(val fraction: Float, val totalBytes: Long, val paused: Boolean = false, val parts: List<Part> = emptyList()) {
        val doneBytes: Long get() = (totalBytes * fraction.coerceIn(0f, 1f).toDouble()).toLong()
    }
    private val _status = MutableStateFlow<Status?>(null)
    /** The prefetch while it runs (shown on the library and in Settings, with Cancel), else null. */
    val status: StateFlow<Status?> = _status
    private val _progress = MutableStateFlow<Float?>(null)
    /** Fraction of the prefetch done while it runs, else null. */
    val progress: StateFlow<Float?> = _progress
    private val _error = MutableStateFlow<DownloadFailure?>(null)
    /** Why the last prefetch stopped for good (disk full, gone), until dismissed or a new one starts. */
    val error: StateFlow<DownloadFailure?> = _error
    fun dismissError() { _error.value = null }
    /** Drops a failure whose models are all here now, fetched since by a run or by hand (file checks, off the main thread). */
    fun clearResolvedError(context: Context, pending: DownloadPlan.Pending = pending(context)) {
        if (_error.value == null) return
        if (!pending.any) _error.value = null
    }
    /** Per-model fractions of the running prefetch (kind → bytes, fraction), in download order. */
    private val parts = java.util.LinkedHashMap<String, Part>()
    /** Bumped by every new run and by Cancel: a late callback of an older one changes nothing. */
    private val runs = ProgressGate()
    private fun part(run: Int, kind: String, f: Float) = runs.ifCurrent(run) {
        synchronized(parts) { parts[kind]?.let { parts[kind] = it.copy(fraction = f.coerceIn(0f, 1f)) } }
    }
    private fun report(run: Int, f: Float?, total: Long, paused: Boolean = false) = runs.ifCurrent(run) {
        _progress.value = f
        _status.value = f?.let { Status(it, total, paused, synchronized(parts) { parts.values.toList() }) }
    }
    /** The speech engine or the reader is being fetched. */
    private val fetching = MutableStateFlow(false)
    /**
     * The queue drain waits here for the prefetch instead of fetching the same files itself. True: go on (models
     * in, or there is nothing to prefetch). False: it is paused (whatever the network says: the drain must not
     * keep the service up for it), the user cancelled it, or it failed for good; the drain ends, and is started
     * again when the download goes on or the models are in.
     */
    suspend fun awaitModels(context: Context, ready: () -> Boolean): Boolean {
        if (ready()) return true
        if (failedForGood(context)) return false
        // At app start the queue can be here before the prefetch has looked at the files: let it decide first.
        if (!fetching.value) maybeStart(context)?.join()
        var waited = false
        while (fetching.value) {
            if (ready()) return true
            waited = true
            if (_status.value?.paused == true) return false
            kotlinx.coroutines.withTimeoutOrNull(1_000) { fetching.first { !it } }
        }
        if (ready()) return true
        return !failedForGood(context) && !(waited && cancelledThisRun)
    }
    /** The speech engine or the reader cannot be had (gone, disk full): the error card says so, with Retry. */
    private fun failedForGood(context: Context) = _error.value != null && failedSpec == specOf(ConfigStore.load(context))
    /** The models that failure is about: another choice in Settings is not held back by it. */
    @Volatile private var failedSpec: Pair<Int, String>? = null
    private fun specOf(cfg: studio.primeminutes.core.config.TranscriptionConfig) = cfg.asrLatencyMs to LlmRegistry.byId(cfg.llmModelId).id
    /** Process now: a failure is tried again (space was freed, the file is back). Its card stays until then. */
    fun retryFailed() { failedSpec = null }
    /** Wakes a paused prefetch: network back, the app back in front, or the Resume button. */
    private val wake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    /** Resume button ([userAsked]; app and network events too): a paused prefetch tries again now. */
    fun resumeNow(userAsked: Boolean = false) {
        if (userAsked) studio.primeminutes.service.RunRegistry.queueStopped = false
        wake.trySend(Unit)
    }
    /** Cancel on the progress card: no automatic restart (network change) until the app restarts or the
     *  user agrees again; a recording or an import still fetches what it needs. */
    @Volatile private var cancelledThisRun = false
    /** "Later" on the first-launch prompt: not asked again until the app restarts (a recording or an
     *  import that needs the models still asks). */
    @Volatile var laterThisRun = false

    fun consent(context: Context): DownloadPlan.Consent =
        runCatching {
            DownloadPlan.Consent.valueOf(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CONSENT, null) ?: "UNSET")
        }.getOrDefault(DownloadPlan.Consent.UNSET)

    /** A run nobody was asked about (a recording, the queue) may fetch a missing model now. */
    fun mayDownload(context: Context): Boolean =
        online(context) && DownloadPlan.allows(consent(context), unmetered(context))

    fun setConsent(context: Context, c: DownloadPlan.Consent) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_CONSENT, c.name).apply()
    }

    /** On Wi-Fi (or Ethernet): an unmetered default network. False when offline. */
    fun unmetered(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(false)

    /** Some network with internet access (metered or not). */
    internal fun online(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    /** What the speech engine and the chosen AI notes model still need (file checks only, call off the main thread). */
    fun pending(context: Context): DownloadPlan.Pending {
        val cfg = ConfigStore.load(context)
        return pending(context, cfg.asrLatencyMs, LlmRegistry.byId(cfg.llmModelId))
    }

    private fun pending(context: Context, asrMs: Int, llm: LlmSpec): DownloadPlan.Pending {
        val mm = ModelManager(context)
        // Below Prime6 v2's RAM gate there is no summarizer to fetch (owner decision 2026-12-20): only the speech engine.
        val ready = !LlmRegistry.summarizerSupported(ConfigStore.totalMem(context)) || mm.llmReady(llm)
        // A replaced model still installed (E4B mobile-v1 while mobile-v2 is fetched) keeps the reader working.
        val replacedReady = !ready && mm.readerSpec(llm.id).id != llm.id
        return DownloadPlan.pending(mm.asrTargetReady(asrMs), mm.asrDownloadBytes(asrMs), ready, mm.llmDownloadBytes(llm), replacedReady,
            speechStandIn = mm.asrReady(asrMs))
    }

    /** Starts the background prefetch when the user's consent covers the current network. [userAsked]:
     *  the user just agreed (download prompt), which lifts an earlier Cancel. The job returned ends once it is
     *  decided whether to fetch, not with the fetch; null after a Cancel. */
    fun maybeStart(context: Context, userAsked: Boolean = false): Job? {
        val app = context.applicationContext
        if (userAsked) {
            cancelledThisRun = false
            studio.primeminutes.service.RunRegistry.queueStopped = false   // the queue follows its models again
        }
        if (cancelledThisRun) return null
        return scope.launch {
            // One reading of the choices: the sizes announced and the files fetched are the same models.
            val cfg = ConfigStore.load(app)
            val asrMs = cfg.asrLatencyMs
            val llm = LlmRegistry.byId(cfg.llmModelId)
            val p = pending(app, asrMs, llm)
            clearResolvedError(app, p)
            if (!DownloadPlan.mayPrefetch(consent(app), unmetered(app), p)) return@launch
            start(app, p, asrMs, llm)
        }
    }

    /** Null when nothing started (Cancel came while [pending] was being read, or a run is already on). */
    @Synchronized internal fun start(app: Context, p: DownloadPlan.Pending, asrMs: Int, llm: LlmSpec): Job? {
        if (cancelledThisRun || job?.isActive == true) return null
        val run = runs.next()
        fetching.value = true
        return scope.launch {
            _error.value = null
            Log.i(TAG, "prefetch ${SizeFormat.bytes(p.total)} (speech ${SizeFormat.bytes(p.speechBytes)}, AI notes ${SizeFormat.bytes(p.readerBytes)})")
            val agg = DownloadAggregate()
            val mm = ModelManager(app)
            if (p.speechBytes > 0) agg.begin("asr", p.speechBytes)
            if (p.readerBytes > 0) agg.begin("llm", p.readerBytes)
            synchronized(parts) {
                parts.clear()
                if (p.speechBytes > 0) parts["asr"] = Part("asr", p.speechBytes, 0f)
                if (p.readerBytes > 0) parts["llm"] = Part("llm", p.readerBytes, 0f)
            }
            report(run, 0f, p.total)   // after [parts]: the first card must not show the previous owner's
            var last = 0f
            var attempt = 0
            var asrDone = p.speechBytes <= 0
            // A drain that gave up while it was paused starts again once bytes come in, not at every new try.
            var resumed = false
            // The first report of a try is only what is already on disk.
            var onDisk: Float? = null
            fun moving(f: Float) {
                if (!resumed) return
                val from = onDisk
                if (from == null) onDisk = f else if (f != from) { resumed = false; kickQueue(app, false) }
            }
            try {
                // Meetings already wait: the drain starts now, while the app is on screen and may start it.
                kickQueue(app, false)
                // A lost network, the phone asleep, a server hiccup: the prefetch PAUSES (the card says so, with
                // Resume) and continues from the partial files when the network is back, the app returns, Resume
                // is tapped, or after a backoff. Only Cancel or a permanent error (gone, disk full) ends it.
                while (true) {
                    try {
                        if (!asrDone) {
                            speechFetch(mm, asrMs, p.speechBytes) { f -> moving(f); part(run, "asr", f); last = agg.update("asr", f).first; report(run, last, p.total) }
                            agg.end("asr"); asrDone = true; part(run, "asr", 1f)
                        }
                        if (p.readerBytes > 0) {
                            readerFetch(mm, llm, p.readerBytes) { f -> moving(f); part(run, "llm", f); last = agg.update("llm", f).first; report(run, last, p.total) }
                            agg.end("llm")
                        }
                        Log.i(TAG, "prefetch done")
                        runs.ifCurrent(run) { fetching.value = false }
                        kickQueue(app, true)
                        break
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (mm.isPermanent(e)) {
                            Log.w(TAG, "prefetch stopped: ${e.message}")
                            fail(run, e, spec = asrMs to llm.id)
                            runs.ifCurrent(run) { fetching.value = false }
                            // Transcribing needs no reader: the transcript is kept with the meeting, which stays
                            // queued for its notes. Not "the models are ready": the error card says what is missing.
                            if (asrDone && p.speechBytes > 0) kickQueue(app, false)
                            break
                        }
                        attempt++
                        Log.w(TAG, "prefetch paused ($attempt): ${e.message}")
                        report(run, last, p.total, paused = true)
                        while (wake.tryReceive().isSuccess) { /* drop a stale wake */ }
                        // Offline, or on a network the user did not agree to (Wi-Fi only, now on mobile data), it
                        // stays paused until one comes back (onAvailable wakes it).
                        do {
                            kotlinx.coroutines.withTimeoutOrNull(minOf(60_000L, 2_000L shl minOf(attempt - 1, 5))) { wake.receive() }
                        } while (!mayDownload(app))
                        report(run, last, p.total)
                        Log.i(TAG, "prefetch resumes")
                        resumed = true; onDisk = null
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                Log.i(TAG, "prefetch cancelled")
                throw e
            } finally {
                report(run, null, 0L)
                runs.ifCurrent(run) { fetching.value = false; synchronized(parts) { parts.clear() } }
            }
        }.also { job = it }
    }

    /** A run that Cancel or a newer run superseded has no say on the error shown. */
    private fun fail(run: Int, e: Exception, spec: Pair<Int, String>? = null) = runs.ifCurrent(run) {
        failedSpec = spec
        _error.value = DownloadFailure.of(e)
    }

    // Test seams: what a run downloads.
    private val defaultSpeech: suspend (ModelManager, Int, Long, (Float) -> Unit) -> Unit =
        { mm, ms, bytes, progress -> mm.ensureAsrModels(ms, bytes, progress) }
    private val defaultReader: suspend (ModelManager, LlmSpec, Long, (Float) -> Unit) -> Unit =
        { mm, llm, bytes, progress -> mm.ensureLlmModel(llm, bytes, progress) }
    internal var speechFetch = defaultSpeech
    internal var readerFetch = defaultReader
    /** Starts the queue for the meetings that wait for these models; true once the models are in. */
    private val defaultStartQueue: (Context, Boolean) -> Unit =
        { app, modelsIn -> studio.primeminutes.service.QueueStarter.start(app, modelsIn) }
    internal var startQueue = defaultStartQueue
    /** The queue's start is no reason for the download to stop. */
    private fun kickQueue(app: Context, modelsIn: Boolean) {
        runCatching { startQueue(app, modelsIn) }.onFailure { Log.w(TAG, "could not start the queue", it) }
    }

    internal suspend fun resetForTest() {
        cancel()
        job?.join()
        job = null
        cancelledThisRun = false
        _error.value = null; failedSpec = null
        speechFetch = defaultSpeech; readerFetch = defaultReader
        startQueue = defaultStartQueue
    }

    /** Cancel button: stops the prefetch (the file being fetched starts over next time). */
    @Synchronized fun cancel() {
        cancelledThisRun = true
        val run = runs.next()   // first: what a job says while it is being cancelled is superseded
        job?.cancel()
        fetching.value = false
        report(run, null, 0L)
        synchronized(parts) { parts.clear() }
    }

    /** Re-checks on every network change: "Wi-Fi only" starts as soon as the phone joins Wi-Fi.
     *  Returns the unregister action. */
    fun watchNetwork(context: Context): () -> Unit {
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { maybeStart(app) }
            override fun onAvailable(network: Network) { resumeNow() }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
        return { runCatching { cm.unregisterNetworkCallback(cb) } }
    }
}
