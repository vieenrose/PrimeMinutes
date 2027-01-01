package studio.primeminutes

import studio.primeminutes.ui.shownSummaryPhase
import studio.primeminutes.ui.components.readingColumn
import kotlinx.coroutines.flow.drop
import androidx.compose.runtime.SideEffect
import androidx.compose.material.icons.outlined.BatteryAlert
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.MergeType
import androidx.compose.material.icons.outlined.Restore
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import studio.primeminutes.session.Screen
import studio.primeminutes.session.SessionReducer
import studio.primeminutes.session.SessionUi
import studio.primeminutes.session.SessionViewModel
import studio.primeminutes.session.SharedImport
import studio.primeminutes.session.SharedImports
import studio.primeminutes.service.RunRegistry
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import studio.primeminutes.ui.theme.Radius
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Forward5
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay5
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import studio.primeminutes.ui.confirm
import studio.primeminutes.ui.reject
import studio.primeminutes.ui.toggleOn
import studio.primeminutes.ui.toggleOff
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.core.content.IntentCompat
import studio.primeminutes.core.export.TranscriptExport
import java.io.File
import studio.primeminutes.R
import studio.primeminutes.core.asr.AsrBackend
import studio.primeminutes.core.audio.AudioDecoder
import studio.primeminutes.core.audio.AudioContainer
import studio.primeminutes.core.audio.ImportRecovery
import studio.primeminutes.core.audio.RecordingRecovery
import studio.primeminutes.core.audio.RecoveryGuard
import studio.primeminutes.core.library.ProcessingQueue
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.session.SessionAutosave
import studio.primeminutes.core.config.ConfigStore
import studio.primeminutes.core.config.SummaryScript
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.power.BackgroundReliability
import studio.primeminutes.core.text.ChineseScript
import studio.primeminutes.core.text.OpenCcConverter
import studio.primeminutes.core.session.SessionShare
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.ModelManager
import studio.primeminutes.core.models.DownloadPlan
import studio.primeminutes.core.models.ModelPrefetch
import studio.primeminutes.ui.DownloadConsentDialog
import studio.primeminutes.core.session.RecentSession
import studio.primeminutes.core.session.RecentSessions
import studio.primeminutes.core.session.PrimeMinutesSession
import studio.primeminutes.core.update.UpdateChecker
import studio.primeminutes.core.update.UpdateInfo
import studio.primeminutes.core.update.UpdateInstaller
import studio.primeminutes.data.SpeakerEdits
import studio.primeminutes.data.SpeakerName
import studio.primeminutes.data.computeDiarizationStats
import androidx.compose.ui.graphics.SolidColor
import studio.primeminutes.data.speakerColorOn
import studio.primeminutes.service.TranscriptionService
import studio.primeminutes.ui.AddSourceSheet
import studio.primeminutes.ui.CaptureScreen
import studio.primeminutes.ui.SessionTopBar
import studio.primeminutes.ui.StudioScreen
import studio.primeminutes.ui.ConfigSheet
import studio.primeminutes.ui.EmptyState
import studio.primeminutes.ui.PodcastSheet
import studio.primeminutes.ui.RecoveryBanner
import studio.primeminutes.ui.RecoveryNotice
import studio.primeminutes.ui.UpdateBanner
import studio.primeminutes.ui.renderMarkdown
import studio.primeminutes.ui.SpeakerStatsPanel
import studio.primeminutes.ui.TranscriptSearchBar
import studio.primeminutes.core.embed.EmbedHost
import studio.primeminutes.core.embed.EmbedRegistry
import studio.primeminutes.core.embed.Embedder
import studio.primeminutes.core.embed.LibraryIndexer
import studio.primeminutes.core.embed.LibrarySearch
import studio.primeminutes.core.embed.SessionIndex
import studio.primeminutes.ui.highlightedTranscript
import studio.primeminutes.ui.theme.LanguageController
import studio.primeminutes.ui.theme.LocalLanguageController
import studio.primeminutes.ui.theme.LocalThemeController
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.ThemeController
import studio.primeminutes.ui.theme.PrimeMinutesTheme
import studio.primeminutes.ui.theme.primeMinutesSliderColors
import studio.primeminutes.ui.theme.primeMinutesTextFieldColors
import studio.primeminutes.ui.theme.Spacing
import studio.primeminutes.core.config.ThemeMode
import studio.primeminutes.core.config.ThemeStore
import androidx.compose.runtime.CompositionLocalProvider

/**
 * Phase 4 shell: pick a local audio file (SAF) → run the foreground pipeline → render the
 * transcript with a synced player (tap an utterance to seek, active line highlighted) and
 * export buttons (SRT/VTT/TXT/JSON via SAF).
 */
// Loudness normalization for playback: bring a recording's RMS toward a target, but never
// past a peak ceiling, and never beyond a max gain (so near-silence isn't amplified to noise).
// Boost-only — already-loud sources are left alone. Applied per-track via LoudnessEnhancer.
private const val NORMALIZE_TARGET_RMS = 0.12   // ≈ -18 dBFS, a comfortable listening level
private const val NORMALIZE_PEAK_CEIL = 0.97    // keep boosted peaks below clipping
private const val NORMALIZE_MAX_GAIN = 16.0     // ≈ +24 dB ceiling

/**
 * Measure a mono 16-bit WAV at [uri] and return the normalization gain in millibels: the gain
 * that lifts its RMS to [NORMALIZE_TARGET_RMS], capped by the peak ceiling and max gain. Returns
 * 0 for non-WAV sources (compressed podcast/YouTube audio) or on any error, so they're untouched.
 * eg. a quiet recording at -34 dBFS RMS → ~+16 dB; an already-loud one → ~0.
 */
private fun computeNormalizeGainMb(context: android.content.Context, uri: Uri): Int = runCatching {
    context.contentResolver.openInputStream(uri)?.use { ins ->
        val header = ByteArray(44)
        if (ins.read(header) < 44) return@use 0
        fun tag(off: Int) = String(header, off, 4, Charsets.US_ASCII)
        val bits = (header[34].toInt() and 0xFF) or ((header[35].toInt() and 0xFF) shl 8)
        if (tag(0) != "RIFF" || tag(8) != "WAVE" || bits != 16) return@use 0
        var peak = 0.0; var sumSq = 0.0; var n = 0L
        val buf = ByteArray(1 shl 16)
        while (true) {
            val r = ins.read(buf); if (r < 0) break
            var i = 0
            while (i + 1 < r) {
                val s = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)   // signed LE16
                val f = s / 32768.0
                val a = if (f < 0) -f else f; if (a > peak) peak = a
                sumSq += f * f; n++; i += 2
            }
        }
        if (n == 0L || peak <= 0.0) return@use 0
        val rms = kotlin.math.sqrt(sumSq / n)
        if (rms <= 1e-6) return@use 0
        val gain = minOf(NORMALIZE_TARGET_RMS / rms, NORMALIZE_PEAK_CEIL / peak, NORMALIZE_MAX_GAIN)
            .coerceAtLeast(1.0)
        (2000.0 * kotlin.math.log10(gain)).toInt()        // mB = 100 × 20·log10(gain)
    } ?: 0
}.getOrDefault(0)

/**
 * Reclaim the transient work files under filesDir/audio (import copies, decode outputs, orphaned
 * captures). Every library session keeps its own durable copy elsewhere, so on a cold start these
 * are all disposable — except the WAVs interrupted recordings will be recovered from (named by the
 * recovery marker) and their marks, which are kept. Call only when no pipeline is running. What was written
 * since [before] stays: a file shared at launch is being copied while this runs. Within a second of it too: Android
 * 8 gives file times in whole seconds.
 */
internal fun reclaimAudioTemps(context: android.content.Context, before: Long = Long.MAX_VALUE) {
    val dir = File(context.filesDir, "audio")
    if (!dir.isDirectory) return
    val keep = RecordingRecovery.kept(context)
        .flatMapTo(HashSet()) { listOf(it.absolutePath, studio.primeminutes.core.library.Bookmarks.sidecar(it).absolutePath) }
    ImportRecovery.keptPath(context)?.let(keep::add)   // a shared file a kill interrupted
    ImportRecovery.askedPath(context)?.let(keep::add)  // or one that was waiting for an answer
    dir.listFiles()?.forEach { f ->
        if (f.absolutePath !in keep && f.lastModified() < before - 1_000) runCatching { f.delete() }
    }
}

/** Copy a shared/opened content Uri into the app's audio dir, so a run doesn't depend on the
 *  caller's transient read grant (SEND/VIEW grants aren't persistable). Returns the local file. */
private fun copyToAppAudio(context: android.content.Context, uri: Uri): File {
    val dir = File(context.filesDir, "audio").apply { mkdirs() }
    // currentTimeMillis + the Uri hash avoids a name clash if two files are imported in the same ms.
    // No extension needed — AudioDecoder's MediaExtractor sniffs the container by content, not by name.
    val out = File(dir, "shared_${System.currentTimeMillis()}_${kotlin.math.abs(uri.hashCode())}")
    context.contentResolver.openInputStream(uri).use { input ->
        requireNotNull(input) { "cannot open $uri" }
        out.outputStream().use { input.copyTo(it) }
    }
    return out
}

class MainActivity : ComponentActivity() {

    /** The open session and its run (survives recreation; see [SessionViewModel]). */
    private val sessionVm: studio.primeminutes.session.SessionViewModel by viewModels()

    /** Strings in the language chosen in Settings (the Compose tree re-wraps live, see below). */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(studio.primeminutes.core.config.AppLanguage.wrap(newBase))
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        studio.primeminutes.core.hw.MemoryPressure.onTrim(level)
    }

    /** Keeps the screen on, dimmed, while a meeting is processed on the charger. */
    private val screenHold by lazy { studio.primeminutes.ui.ProcessingScreenHold(window, now = android.os.SystemClock::uptimeMillis) }

    override fun onUserInteraction() {
        super.onUserInteraction()
        screenHold.touched()
    }

    private fun holdScreenWhileProcessing() = lifecycleScope.launch {
        repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            screenHold.touched()   // back in front: the delay before dimming starts now
            studio.primeminutes.service.RunRegistry.jobs.map { it.processing }.distinctUntilChanged().collectLatest { processing ->
                if (processing) screenHold.run { studio.primeminutes.core.power.PowerPolicy.read(applicationContext) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Edge to edge on every API level (Android 15+ forces it anyway with targetSdk 35): the
        // screens draw behind transparent bars and pad themselves with the window insets. The bar
        // icon colours follow the app theme (PrimeMinutesTheme), not the system dark mode.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        holdScreenWhileProcessing()
        // First launch (and after an update / on a new SoC): measure how many threads this phone scales to.
        if (!studio.primeminutes.service.RunRegistry.pipelineActive) lifecycleScope.launch {
            runCatching { studio.primeminutes.core.hw.BackendBench.settleCrash(applicationContext, studio.primeminutes.core.hw.HwInfo.benchKey(applicationContext)) }
            runCatching { studio.primeminutes.core.hw.HwInfo.ensureBench(applicationContext) }
        }
        // Reclaim space from any download the app was killed mid-way through (stale "*.part" temp
        // files) AND the transient audio work files (shared_* import copies, decoded_* decode
        // outputs, orphaned recording_* captures) that filesDir/audio accumulated — the durable
        // copies live under filesDir/library, so these are all reclaimable. Off the main thread —
        // it's file IO. NOT safe while the foreground service is mid-run (an Activity recreation,
        // not a cold start): the sweep would delete the pipeline's in-flight files.
        // Podcast/YouTube downloads go into their library item's directory now; while one runs, leave
        // the sweep for the next cold start anyway (the service is mid-work).
        val downloading = studio.primeminutes.online.ImportDownloads.running
        if (!studio.primeminutes.service.RunRegistry.pipelineActive && studio.primeminutes.service.RunRegistry.exportsInFlight == 0 && !downloading) {
            val launchedAt = System.currentTimeMillis()
            Thread {
                ModelManager(applicationContext).sweepStalePartFiles()
                studio.primeminutes.online.sweepStaleParts(java.io.File(filesDir, "audio"))
                reclaimAudioTemps(applicationContext, before = launchedAt)
            }.start()
        }
        // Only a fresh launch carries a new share/open: a recreation (a config change the manifest
        // doesn't absorb, e.g. a navigation-bar or wallpaper-colour overlay) replays the SAME launch
        // intent, which re-offered an already imported file. New ones arrive via onNewIntent.
        if (savedInstanceState == null) handleIncoming(intent)
        studio.primeminutes.entry.RecordEntry.dropLegacyShortcut(this)
        studio.primeminutes.entry.RecordEntry.follow(this)
        Thread { studio.primeminutes.online.BackgroundCheck.sync(applicationContext, force = true) }.start()
        setContent {
            var themeMode by remember { mutableStateOf(ThemeStore.load(this)) }
            val controller = ThemeController(themeMode) { mode ->
                themeMode = mode
                ThemeStore.save(this, mode)
            }
            var dynamicColor by remember { mutableStateOf(ThemeStore.loadDynamicColor(this)) }
            val dynamicController = studio.primeminutes.ui.theme.DynamicColorController(dynamicColor) { on ->
                dynamicColor = on
                ThemeStore.saveDynamicColor(this, on)
            }
            var fontScale by remember { mutableStateOf(ThemeStore.loadFontScale(this)) }
            val fontController = studio.primeminutes.ui.theme.FontScaleController(fontScale) { v ->
                fontScale = v
                ThemeStore.saveFontScale(this, v)
            }
            // The interface language switches live, no recreation: re-provide the context whose
            // resources carry the chosen locale, and Compose's stringResource follows it.
            var langCode by remember { mutableStateOf(studio.primeminutes.core.config.AppLanguage.load(this)) }
            val langController = LanguageController(langCode) { code ->
                langCode = code
                studio.primeminutes.core.config.AppLanguage.save(this, code)
                studio.primeminutes.core.config.AppLanguage.applyTo(this, code)
            }
            // The Activity handles rotation / size changes itself (configChanges), so the wrapped
            // context must be rebuilt when the real configuration changes — else orientation is frozen.
            val realConfig = androidx.compose.ui.platform.LocalConfiguration.current
            val localized = remember(langCode, realConfig) { studio.primeminutes.core.config.AppLanguage.wrap(this, langCode) }
            CompositionLocalProvider(
                LocalThemeController provides controller,
                studio.primeminutes.ui.theme.LocalDynamicColorController provides dynamicController,
                LocalLanguageController provides langController,
                studio.primeminutes.ui.theme.LocalFontScaleController provides fontController,
                androidx.compose.ui.platform.LocalContext provides localized,
                androidx.compose.ui.platform.LocalConfiguration provides remember(localized, realConfig) {
                    // Sizes/orientation come from Compose's own (always current) configuration; only the
                    // locale list comes from the localized resources.
                    android.content.res.Configuration(realConfig).also { it.setLocales(localized.resources.configuration.locales) }
                },
            ) {
                // The script generated text is written in (an English UI keeps the one in use).
                val hanLang = remember(langCode) {
                    val current = studio.primeminutes.core.config.SummaryScript.fromId(
                        studio.primeminutes.core.config.ConfigStore.load(this@MainActivity).summaryScript)
                    val script = studio.primeminutes.core.config.AppLanguage.scriptFor(langCode, current)
                    if (script == studio.primeminutes.core.config.SummaryScript.SIMPLIFIED) "zh-Hans-CN" else "zh-Hant-TW"
                }
                PrimeMinutesTheme(themeMode, fontScale, dynamicColor, hanLang) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        if (!studio.primeminutes.core.power.CpuSupport.hasDotProd) {
                            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.cpu_unsupported), style = MaterialTheme.typography.titleMedium)
                            }
                            return@Surface
                        }
                        TranscribeScreen(sessionVm, ::startTranscription, ::stopTranscription, ::startRecording, ::processQueue,
                            // A meeting recording is a long job by nature: asked once it is stopped, not over its start.
                            onRecordingStopped = ::maybeAskBatteryExemption, onDownloadPrompt = { downloadPromptUp = it })
                        // The app-level snackbar host; the Session scaffold shows the same queue itself.
                        val rootScreen by sessionVm.state.collectAsState()
                        if (rootScreen.screen != Screen.Session) Box(Modifier.fillMaxSize().navigationBarsPadding().imePadding()
                            // The library's red record button sits bottom-centre: the snackbar (Undo) goes above it.
                            .padding(bottom = if (rootScreen.screen == Screen.Studio && !rootScreen.showConfigSheet) 104.dp else 0.dp),
                            contentAlignment = Alignment.BottomCenter) {
                            SnackbarHost(studio.primeminutes.ui.AppSnackbar.host)
                        }
                        BatteryExemptionDialog()
                    }
                }
            }
        }
    }

    /** The long-job battery explanation is up (see [maybeAskBatteryExemption]). */
    private var batteryAsk by mutableStateOf(false)
    /** The model download prompt is up: the battery question waits for it, never two dialogs at once. */
    private var downloadPromptUp by mutableStateOf(false)

    /**
     * A long job (an import of 10 min or more, or a recording just stopped): unless the app
     * is already exempt, explain once why it should run unrestricted, then open the system dialog.
     * Samsung's FreecessController froze a screen-off import for 15 min despite the foreground
     * service, because the app was still battery-optimized. The answer is remembered (Allow or Not
     * now); dismissing without answering asks again on the next long job. Settings keeps the manual way.
     */
    private fun maybeAskBatteryExemption() {
        if (BackgroundReliability.isIgnoringBatteryOptimizations(this)) return
        if (getSharedPreferences("primeminutes", MODE_PRIVATE).contains(BATTERY_ASK_KEY)) return
        batteryAsk = true
    }

    private fun answerBatteryAsk(allow: Boolean) {
        batteryAsk = false
        getSharedPreferences("primeminutes", MODE_PRIVATE).edit().putString(BATTERY_ASK_KEY, if (allow) "allow" else "not_now").apply()
        if (allow) BackgroundReliability.requestIgnoreBatteryOptimizations(this)
    }

    @Composable
    private fun BatteryExemptionDialog() {
        if (!batteryAsk || downloadPromptUp) return
        AlertDialog(
            onDismissRequest = { batteryAsk = false },
            icon = { androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Outlined.BatteryAlert, contentDescription = null) },
            title = { Text(stringResource(R.string.bg_long_job_title)) },
            text = { Text(stringResource(R.string.bg_long_job_message)) },
            confirmButton = { TextButton(onClick = { answerBatteryAsk(true) }) { Text(stringResource(R.string.bg_long_job_allow)) } },
            dismissButton = { TextButton(onClick = { answerBatteryAsk(false) }) { Text(stringResource(R.string.bg_long_job_not_now)) } },
        )
    }

    private fun startRecording(gen: Int) {
        maybeRequestNotifications()  // asked when first needed, never at launch
        ContextCompat.startForegroundService(
            this,
            Intent(this, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_RECORD)
                .putExtra(TranscriptionService.EXTRA_RUN_GEN, gen),
        )
    }

    /** Drain the processing queue over the library's pending recordings. */
    private fun processQueue() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_PROCESS_QUEUE),
        )
    }

    private fun startTranscription(uri: Uri, gen: Int) {
        maybeRequestNotifications()
        lifecycleScope.launch {
            val sec = withContext(Dispatchers.IO) { probeSeconds(uri) }
            if (sec >= LONG_JOB_SEC) maybeAskBatteryExemption()
        }
        // content:// (SAF) needs a persistable grant; file:// from our own filesDir/audio
        // (podcast downloads) is already owned by the app.
        if (uri.scheme == "content") {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val intent = Intent(this, TranscriptionService::class.java)
            .putExtra(TranscriptionService.EXTRA_AUDIO_URI, uri.toString())
            .putExtra(TranscriptionService.EXTRA_RUN_GEN, gen)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun probeSeconds(uri: Uri): Double {
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(this, uri)
            (mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0
        } catch (t: Throwable) { 0.0 } finally { runCatching { mmr.release() } }
    }

    private fun stopTranscription() {
        startService(
            Intent(this, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_STOP)
        )
    }

    private fun maybeRequestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        // Back in front: a model download paused by the interruption tries again at once.
        ModelPrefetch.resumeNow()
        studio.primeminutes.online.ImportDownloads.resumeNow()
        // The mic may have been granted, or the models fetched: the widget may start directly now.
        studio.primeminutes.entry.RecordEntry.refresh(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    /** A "Share to Prime Minutes" or "Open with Prime Minutes" hands us an audio/video Uri — surface it to the
     *  Compose layer (consumed once), which copies it into app storage and starts a run. */
    private fun handleIncoming(intent: Intent?) {
        // A name/keyword alert's notification (#53): the capture screen, at that line.
        if (studio.primeminutes.core.alerts.KeywordAlerts.fromIntent(intent)) return
        // The launcher shortcut (or the widget / tile when they cannot start it): press the record button.
        if (intent?.action == studio.primeminutes.entry.RecordEntry.ACTION_START_RECORDING) {
            intent.action = Intent.ACTION_MAIN
            startRecordingAsked.value = true; return
        }
        if (intent?.action == studio.primeminutes.entry.RecordEntry.ACTION_SEARCH_MEETINGS) {
            intent.action = Intent.ACTION_MAIN
            searchAsked.value = true; return
        }
        // The "New episodes" notification: open that channel (blank = the shows list).
        intent?.getStringExtra(studio.primeminutes.online.BackgroundCheck.EXTRA_OPEN_CHANNEL)?.let {
            intent.removeExtra(studio.primeminutes.online.BackgroundCheck.EXTRA_OPEN_CHANNEL)
            openChannel.value = it; return
        }
        incomingAudioUri(intent)?.let { sharedAudioUri.value = it; return }
        // A YouTube / PeerTube link (shared as text, or opened): no longer imported — say so instead.
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }
        if (studio.primeminutes.online.VideoLinks.isVideoLink(text)) sharedVideoLink.value = true
    }

    private fun incomingAudioUri(intent: Intent?): Uri? {
        intent ?: return null
        return when (intent.action) {
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme != "http" && it.scheme != "https" }
            else -> null
        }
    }

    companion object {
        /** Latest audio/video Uri received via share / open-with; the UI consumes it once. */
        val sharedAudioUri = MutableStateFlow<Uri?>(null)
        /** A YouTube / PeerTube link reached the app: the UI explains once that it is not imported. */
        val sharedVideoLink = MutableStateFlow(false)
        /** "Start recording" from the launcher shortcut, the widget or the tile; consumed once. */
        val startRecordingAsked = MutableStateFlow(false)
        /** The "Search meetings" shortcut, consumed once by the UI. */
        val searchAsked = kotlinx.coroutines.flow.MutableStateFlow(false)
        /** A channel to open from the "New episodes" notification ("" = the shows list); consumed once. */
        val openChannel = MutableStateFlow<String?>(null)
        /** Set once the online-import notice (personal use, your responsibility) has been accepted. */
        const val ONLINE_NOTICE_KEY = "online_import_notice_ack"
        /** An import at least this long asks for the battery exemption ([maybeAskBatteryExemption]). */
        const val LONG_JOB_SEC = 600.0
        /** The remembered answer to the long-job battery question ("allow" / "not_now"). */
        const val BATTERY_ASK_KEY = "bg_long_job_answer"
    }
}

/** On screen a speaker name never breaks across lines ("語者" / "1"). */
private fun unbreakable(name: String) =
    // NBSP for the space, WORD JOINER between characters: Han text breaks between any two characters.
    name.replace(' ', ' ').toList().joinToString("⁠")

/** The model download prompt that is up: [action] is what the user asked for, [onWait] queues it for Wi-Fi. */
private data class DownloadAsk(
    val pending: DownloadPlan.Pending,
    val action: (() -> Unit)? = null,
    val onWait: (suspend () -> Unit)? = null,
    /** "Later": what was asked for is dropped. */
    val onLater: () -> Unit = {},
)

/**
 * The app's one screen: Studio (library), Capture (live recording) and Session (a meeting). Its
 * session state lives in [SessionViewModel] ([SessionState], changed through [SessionReducer]);
 * what stays here is view state — scroll, the player, find-in-transcript matches, app-level
 * dialogs (crash recovery, update banner) and the Activity-bound launchers.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun TranscribeScreen(
    vm: SessionViewModel,
    onPicked: (Uri, Int) -> Unit,
    onStop: () -> Unit,
    onRecord: (Int) -> Unit,
    onProcessQueue: () -> Unit,
    onRecordingStopped: () -> Unit,
    onDownloadPrompt: (Boolean) -> Unit,
) {
    val pal = LocalPrimeMinutesPalette.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val currentResources by androidx.compose.runtime.rememberUpdatedState(resources)
    val configuration = LocalConfiguration.current
    val s by vm.state.collectAsState()
    // The meeting-reading agent's live state, and the queue drain's (folded even while nobody watches).
    val agent = vm.agent
    val queueAgent = vm.queueAgent
    val snackbarHostState = vm.snackbar
    // Ask (experimental, plan §6): the Studio question being answered; null = sheet closed.
    var askQuestion by remember { mutableStateOf<String?>(null) }
    var studioSearch by remember { mutableStateOf<String?>(null) }
    // Where the library Ask may look (its scope switch); empty: the whole library.
    var askLevels by remember { mutableStateOf<List<studio.primeminutes.core.library.LibraryCollections.AskLevel>>(emptyList()) }
    // The library's collections, read once off the main thread; edits write the file and publish the new doc.
    val collDoc by studio.primeminutes.core.library.LibraryCollections.doc.collectAsState()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { studio.primeminutes.core.library.LibraryCollections.load(context) } }
    val subscriptions by studio.primeminutes.online.Subscriptions.all.collectAsState()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { studio.primeminutes.online.Subscriptions.load(context) } }
    // A speaker merge (from, into) waiting for its confirmation.
    var mergeAsk by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    // The People screen (the directory of named speakers), over whatever screen opened it.
    var peopleOpen by remember { mutableStateOf(false) }
    // People opened from Settings: closing it goes back to Settings (one back = one screen).
    var peopleFromSettings by remember { mutableStateOf(false) }
    var subsOpen by remember { mutableStateOf(false) }
    var subsOpenId by remember { mutableStateOf<String?>(null) }
    // Podcast search / Shows: a one-time notice first (personal use; the right to download is the user's to have).
    var onlineAsk by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun gateOnline(go: () -> Unit) {
        if (context.getSharedPreferences("primeminutes", android.content.Context.MODE_PRIVATE).getBoolean(MainActivity.ONLINE_NOTICE_KEY, false)) go()
        else onlineAsk = go
    }
    var peopleOpenId by remember { mutableStateOf<String?>(null) }
    // Names given before the directory existed become its people (once, in the background).
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { studio.primeminutes.core.people.PeopleStore.migrateIfNeeded(context) } } }
    // People == OS contacts: names and addresses follow the address book (edited in the Contacts app),
    // a deleted contact leaves its person unlinked. Re-read on every return to the app.
    val peopleLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(peopleLifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                runCatching { studio.primeminutes.core.people.PeopleStore.syncContacts(context) }
            }
        }
        peopleLifecycle.addObserver(obs)
        onDispose { peopleLifecycle.removeObserver(obs) }
    }
    // Speaker-boundary editor: the seam (index of the line that starts the new speaker) or the line to split.
    var boundarySeam by remember { mutableStateOf<Int?>(null) }
    // "Find and replace" is open, starting from this text (null: closed).
    var replaceFrom by remember(s.sessionGen) { mutableStateOf<String?>(null) }
    var splitLineAt by remember { mutableStateOf<Int?>(null) }
    // DEV (debug builds only): `am start … --es vox_query "…" --es vox_ask "…"` pre-fills the Studio
    // search or opens Ask with a question, so screenshots and device checks need no CJK typing;
    // `--es vox_type "…"` types the query in, one character at a time (README animations).
    // LocalContext is the localized wrapper, not the Activity: unwrap to reach the launch intent.
    val devExtras = if (BuildConfig.DEBUG) {
        var c: Context? = context
        while (c is android.content.ContextWrapper && c !is android.app.Activity) c = c.baseContext
        (c as? android.app.Activity)?.intent?.extras
    } else null
    val devQuery = devExtras?.getString("vox_query") ?: ""
    LaunchedEffect(Unit) {
        val q = devExtras?.getString("vox_ask") ?: return@LaunchedEffect
        // `--ez vox_ask_legacy true`: the retrieval before meeting routing, for before/after timings.
        studio.primeminutes.core.ask.AskEngine.devRepeat = devExtras.getInt("vox_ask_repeat")
        if (devExtras.getBoolean("vox_ask_legacy")) studio.primeminutes.core.ask.AskEngine.retrieval = studio.primeminutes.core.ask.AskEngine.Retrieval.LEGACY
        delay(3_000); askQuestion = q.trim()
    }
    // DEV: `--es vox_open <library entry id>` opens that meeting (device checks of a given item).
    LaunchedEffect(Unit) {
        val id = devExtras?.getString("vox_open") ?: return@LaunchedEffect
        val e = withContext(Dispatchers.IO) { SessionLibrary.byId(context, id) } ?: return@LaunchedEffect
        delay(1_000); vm.openSessionUri(Uri.fromFile(e.audioFile))
    }
    // DEV: `--ez vox_merge true` asks to merge the open meeting's first speaker into its second (the
    // confirmation, then the Undo snackbar) once its transcript is loaded.
    var devMergeAsked by remember { mutableStateOf(false) }
    if (devExtras?.getBoolean("vox_merge") == true && !devMergeAsked) LaunchedEffect(s.utterances.size) {
        val ids = s.utterances.mapNotNull { it.speaker }.distinct()
        if (ids.size >= 2) { delay(2_000); devMergeAsked = true; mergeAsk = ids[0] to ids[1] }
    }
    // DEV: `--ei vox_boundary N` opens the boundary editor on the N-th speaker change of the open meeting;
    // `--ei vox_split N` opens the split editor on line N.
    var devBoundaryAsked by remember { mutableStateOf(false) }
    if (devExtras != null && !devBoundaryAsked && (devExtras.containsKey("vox_boundary") || devExtras.containsKey("vox_split")))
        LaunchedEffect(s.utterances.size) {
            if (s.utterances.size < 2) return@LaunchedEffect
            delay(2_000); devBoundaryAsked = true
            if (devExtras.containsKey("vox_split")) splitLineAt = devExtras.getInt("vox_split").coerceIn(0, s.utterances.size - 1)
            else {
                val seams = (1 until s.utterances.size).filter { s.utterances[it].speaker != s.utterances[it - 1].speaker }
                seams.getOrNull(devExtras.getInt("vox_boundary"))?.let { boundarySeam = it }
            }
        }

    // DEV: `--es vox_podcast "<query>" [--ei vox_podcast_ep n]` submits episode n (default 2, newest
    // first) of the first series found, as the Podcast sheet does (device checks, no typing).
    LaunchedEffect(Unit) {
        val q = devExtras?.getString("vox_podcast") ?: return@LaunchedEffect
        val n = devExtras.getInt("vox_podcast_ep", 2)
        runCatching {
            val series = studio.primeminutes.online.Podcast.searchSeries(q).first()
            val ep = studio.primeminutes.online.Podcast.fetchEpisodes(series.feedUrl, n + 1)[n]
            android.util.Log.i("primeminutes-dev", "vox_podcast: ${ep.title} (${series.title})")
            studio.primeminutes.online.ImportDownloads.submit(context, ep.title, SessionLibrary.PendingDownload.PODCAST, ep.audioUrl,
                channel = studio.primeminutes.online.Podcast.channelOf(series, ep, null))
        }.onFailure { android.util.Log.w("primeminutes-dev", "vox_podcast failed", it) }
    }

    // DEV: `--es vox_legacy_dl "youtube|peertube" [--es vox_legacy_url <url>]` queues a download of a kind older
    // versions imported, as one left in the library by an update (checks its clean failure).
    LaunchedEffect(Unit) {
        val kind = devExtras?.getString("vox_legacy_dl") ?: return@LaunchedEffect
        val url = devExtras.getString("vox_legacy_url") ?: "https://www.youtube.com/watch?v=jNQXAC9IVRw"
        studio.primeminutes.online.ImportDownloads.submit(context, "Legacy $kind item", kind, url)
    }

    // DEV (podcast subscriptions, device checks without typing):
    //   --es vox_sub "<query>"      subscribe to the first search hit, open its page   [--ei vox_sub_ep n] then queue episode n
    //   --es vox_sub_feed "<url>"   subscribe to a feed URL (the paste path)
    //   --ez vox_sub_check true     check every subscription, log the result, open the list
    //   --ez vox_sub_pause true     pause the first subscription, then check all (it must be skipped)
    //   --ez vox_sub_lowspace true  with vox_sub_ep: take the not-enough-space path
    LaunchedEffect(Unit) {
        val ex = devExtras ?: return@LaunchedEffect
        if (listOf("vox_sub", "vox_sub_feed", "vox_sub_check", "vox_sub_pause").none { ex.containsKey(it) }) return@LaunchedEffect
        val tag = "primeminutes-dev"
        runCatching {
            val A = studio.primeminutes.online.SubscriptionActions
            var sub: studio.primeminutes.online.Subscription? = null
            ex.getString("vox_sub")?.let { q -> sub = A.subscribe(context, studio.primeminutes.online.Podcast.searchSeries(q).first()).getOrThrow() }
            ex.getString("vox_sub_feed")?.let { u ->
                val r = A.preview(u) as studio.primeminutes.online.FeedFetcher.Result.Ok
                sub = A.subscribe(context, if (r.moved) r.finalUrl else u, r.feed)
            }
            sub?.let { android.util.Log.i(tag, "vox_sub: subscribed ${it.id} '${it.title}' (${it.episodes.size} episodes, ${it.seenGuids.size} seen)") }
            if (ex.getBoolean("vox_sub_pause")) {
                val first = studio.primeminutes.online.Subscriptions.load(context).first()
                A.setPaused(context, first.id, true)
                val before = studio.primeminutes.online.Subscriptions.byId(context, first.id)!!.lastChecked
                kotlinx.coroutines.delay(1100); A.checkAll(context)
                android.util.Log.i(tag, "vox_sub_pause: ${first.id} skipped=${studio.primeminutes.online.Subscriptions.byId(context, first.id)!!.lastChecked == before}")
            }
            if (ex.getBoolean("vox_sub_check")) {
                A.checkAll(context)
                studio.primeminutes.online.Subscriptions.load(context).forEach {
                    android.util.Log.i(tag, "vox_sub_check: ${it.id} new=${it.newEpisodes.size} error=${it.checkError} paused=${it.paused}")
                }
            }
            val s = sub
            if (s != null && ex.containsKey("vox_sub_ep")) {
                val ep = s.episodes[ex.getInt("vox_sub_ep")]
                val r = A.queue(context, s.id, ep, forceLowSpace = ex.getBoolean("vox_sub_lowspace"))
                android.util.Log.i(tag, "vox_sub_ep: ${ep.title} -> $r")
                val again = A.queue(context, s.id, ep)
                android.util.Log.i(tag, "vox_sub_ep: second submit -> $again")
            }
            subsOpenId = s?.id; subsOpen = true
        }.onFailure { android.util.Log.w(tag, "vox_sub failed", it) }
    }

    // --- Update notifier: once/day GitHub release check → dismissible banner → download+install. ---
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateDismissed by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableStateOf<Float?>(null) }   // non-null while downloading
    var updateApk by remember { mutableStateOf<File?>(null) }         // cached so a perms-retry skips re-download
    LaunchedEffect(Unit) { updateInfo = runCatching { UpdateChecker.check(context) }.getOrNull() }

    // --- Crash recovery: a live recording the OS killed mid-capture (OEM freeze, OOM, swipe-away)
    // is repaired and offered on next launch, so a meeting is never silently lost. ---
    // What launch recovery did or still offers: calm, non-blocking notices, and nothing here deletes audio.
    val recoveryNotices = remember { mutableStateListOf<RecoveryNotice>() }
    // Read before any collector consumes it: a new share at launch outranks resuming an old import.
    val shareAtLaunch = remember { MainActivity.sharedAudioUri.value != null }
    // A share/open-with import that arrived while a recording or run is active — confirm before it
    // supersedes (a co-installed app firing ACTION_SEND/VIEW must not silently kill a live capture).
    val sharedImports = remember { SharedImports(context, recoveryNotices) }

    val scope = rememberCoroutineScope()
    // The update banner as a reusable slot: rendered on BOTH the Studio home (where the user lands)
    // and the Session screen.
    val updateBannerSlot: @Composable () -> Unit = {
        recoveryNotices.forEach { n ->
            RecoveryBanner(n, onDismiss = { recoveryNotices.remove(n) })
            Spacer(Modifier.height(Spacing.sm))
        }
        updateInfo?.takeIf { !updateDismissed }?.let { info ->
            UpdateBanner(
                versionTag = info.tag,
                notes = info.notes,
                progress = updateProgress,
                onUpdate = {
                    scope.launch {
                        val apk = updateApk ?: run {
                            updateProgress = 0f
                            val f = runCatching {
                                UpdateInstaller.download(context, info.apkUrl) { updateProgress = it }
                            }.getOrNull()
                            updateProgress = null
                            f?.also { updateApk = it }
                        }
                        if (apk == null) {
                            val msg = resources.getString(R.string.update_download_failed)
                            studio.primeminutes.ui.AppSnackbar.show(msg)
                        } else UpdateInstaller.install(context, apk)
                    }
                },
                onDismiss = { updateDismissed = true },
            )
            Spacer(Modifier.height(Spacing.sm))
        }
    }
    // Session tabs (portrait, redesign segmented): 0 = Summary, 1 = Notes, 2 = Transcript. Each session
    // opens on Summary when one exists, else on the (possibly still streaming) Transcript.
    var sessTab by remember { mutableIntStateOf(2) }
    /** The Agent panel as a sheet ("看過程" on the summary's AI status line). */
    var agentSheet by remember { mutableStateOf(false) }
    var deleteAsk by remember { mutableStateOf<SessionLibrary.Entry?>(null) }
    var playerExpanded by remember { mutableStateOf(false) }
    var playbackSpeed by remember { mutableStateOf(1f) }
    // Title changes — the LLM title arriving OR a user edit — propagate to the library entry's meta +
    // its home-screen row, so the auto-saved name upgrades to the real title automatically.
    LaunchedEffect(s.title, s.libraryDir) {
        val dir = s.libraryDir ?: return@LaunchedEffect
        val t = s.title?.trim()?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        withContext(Dispatchers.IO) { SessionLibrary.rename(context, dir, t) }
        vm.bumpRecents()
    }

    // Find-in-transcript: search by meaning inside the open session ("≈" in the find bar) adds the
    // chunk starts whose vector matches the query to the match set.
    var semanticSearch by remember { mutableStateOf(false) }
    var semanticTargets by remember { mutableStateOf<List<Int>>(emptyList()) }
    // ≈ is on and this meeting's index is being built: the results area says so, and the effect
    // re-runs (key: indexingIds) once the index lands, so the empty keyword-only list is not sticky.
    var semanticIndexing by remember { mutableStateOf(false) }
    // In-meeting search (docs/design/in-session-search-ask.md): the open meeting's passages found by
    // meaning (notes and chunks), and whether the results list under the bar is unfolded.
    var densePassages by remember { mutableStateOf<List<studio.primeminutes.core.embed.LibrarySearch.Passage>>(emptyList()) }
    var resultsOpen by remember { mutableStateOf(true) }
    // In-meeting Ask: the question (empty = open on the field); null = sheet closed.
    var askMeeting by remember { mutableStateOf<String?>(null) }
    // The in-meeting Ask needs the AI notes model only (without the search model it uses keywords).
    var readerReady by remember { mutableStateOf(false) }
    // A library search passage was tapped: scroll to that time once the session is loaded.
    var pendingSeekSec by remember { mutableStateOf<Double?>(null) }
    // The citation preview: the cited turn (-1 = closed), the turns shown, a bump per citation tapped.
    var citeTarget by remember { mutableIntStateOf(-1) }
    var citeWindow by remember { mutableStateOf(IntRange.EMPTY) }
    var citeGen by remember { mutableIntStateOf(0) }
    var citeSec by remember { mutableIntStateOf(0) }
    // The load a search hit opened its preview for (the close-on-load effect spares it).
    var citeOwner by remember { mutableStateOf<Pair<Any?, Int>?>(null) }
    fun closeCite() { citeTarget = -1; citeWindow = IntRange.EMPTY; citeOwner = null }
    // Semantic search model (EmbeddingGemma): presence, download progress, meetings being indexed.
    var searchModelReady by remember { mutableStateOf(EmbedHost.ready(context)) }
    // Ask's models (the AI notes model, and the search model its excerpts come from): re-checked when
    // a run ends or a prefetch finishes.
    val prefetching by ModelPrefetch.progress.collectAsState()
    var askModelReady by remember { mutableStateOf(false) }
    LaunchedEffect(s.config.llmModelId, s.running, prefetching == null, searchModelReady) {
        askModelReady = withContext(Dispatchers.IO) { studio.primeminutes.core.ask.AskEngine.available(context) }
        readerReady = withContext(Dispatchers.IO) { ModelManager(context).let { it.llmReady(it.readerSpec(s.config.llmModelId)) } }
    }
    var searchDownload by remember { mutableStateOf<Float?>(null) }
    val indexingIds by LibraryIndexer.indexing.collectAsState()
    LaunchedEffect(Unit) { if (searchModelReady) LibraryIndexer.catchUp(context) }
    // Edits saved to their journal but not yet into their session file when the app last stopped.
    LaunchedEffect(Unit) { studio.primeminutes.service.EditSaver.foldLeftovers(context) }
    // A download finished from Settings must flip the Studio's search too (it used to need a restart).
    val searchProvisioned by EmbedHost.provisioned.collectAsState()
    LaunchedEffect(searchProvisioned) { if (searchProvisioned > 0) searchModelReady = EmbedHost.ready(context) }
    fun downloadSearchModel() {
        if (searchDownload != null) return
        searchDownload = 0f
        scope.launch {
            val r = runCatching {
                ModelManager(context).ensureEmbed(EmbedRegistry.byId(EmbedRegistry.DEFAULT_ID)) { f -> searchDownload = f }
            }
            searchDownload = null
            searchModelReady = EmbedHost.ready(context)
            if (r.isFailure) studio.primeminutes.ui.AppSnackbar.show(context, R.string.search_model_download_failed)
            else LibraryIndexer.catchUp(context)
        }
    }
    var matchPos by remember { mutableIntStateOf(0) }

    // --- Synced player (android MediaPlayer; no extra dep). ---
    val pc = remember { PlayerController(context, scope) { vm.now.screen == Screen.Session } }
    var player by pc::player
    // Height of the docked player bar, so the import-download banner is laid above it, not over it.
    var playerBarPx by remember { mutableIntStateOf(0) }
    var enhancer by pc::enhancer
    var isPlaying by pc::isPlaying
    var positionMs by pc::positionMs
    var durationMs by pc::durationMs
    var volume by pc::volume
    var muted by pc::muted
    var dragMs by pc::dragMs
    var buffering by pc::buffering
    val listState = rememberLazyListState()
    val audioUri = s.audioUri
    DisposableEffect(audioUri) {
        pc.rebuild(audioUri)
        onDispose { pc.retire() }
    }
    // Measure the loaded track off the main thread and apply its normalization gain.
    LaunchedEffect(audioUri, enhancer) {
        val e = enhancer ?: return@LaunchedEffect
        val uri = audioUri ?: return@LaunchedEffect
        val gainMb = withContext(Dispatchers.IO) { computeNormalizeGainMb(context, uri) }
        runCatching { e.setTargetGain(gainMb) }
    }
    fun resumeOrRecover(seekMs: Int?) = pc.resumeOrRecover(seekMs)

    /**
     * Jump the recording to [ms] and play from there — what tapping a summary bullet's `[m:ss]`
     * anchor does.
     */
    fun seekAndPlay(ms: Int) {
        if (vm.now.audioUri == null) return
        pc.seekAndPlay(ms)
    }

    // Boundary editor preview: play [from, to] once, then pause (a newer preview cancels the older stop).
    var previewJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // Where the player was before a voice sample (position, playing): the sample puts it back.
    var previewBack by remember { mutableStateOf<Pair<Int, Boolean>?>(null) }
    fun boundaryPreview(from: Double, to: Double, restore: Boolean = false) {
        if (vm.now.audioUri == null) return
        previewJob?.cancel()
        // A second sample while one plays still returns to where the first one started.
        val back = if (restore) previewBack ?: (pc.positionMs to pc.isPlaying) else null
        previewBack = back
        pc.seekAndPlay((from * 1000).toInt())
        previewJob = scope.launch {
            // [from, to] is media time: at 2x it takes half as long.
            delay(((to - from) * 1000 / playbackSpeed).toLong().coerceAtLeast(300))
            runCatching { pc.player?.pause() }; pc.isPlaying = false
            if (back != null) {
                previewBack = null
                pc.positionMs = back.first
                pc.seekTo(back.first)
                if (back.second) pc.resumeOrRecover(back.first)
            }
        }
    }
    // Closing the editor stops a preview that is still playing (it must not run on into the meeting).
    fun stopBoundaryPreview() {
        if (previewJob?.isActive == true) { runCatching { pc.player?.pause() }; pc.isPlaying = false }
        previewJob?.cancel(); previewJob = null; previewBack = null
    }

    // Also keyed on player: a source swap must cancel the old loop — its gentle start() retry
    // otherwise races the NEW player's async prepare.
    LaunchedEffect(isPlaying, player) { pc.poll() }

    // Playback belongs to the Session view only (see PlayerController.pauseOffScreen).
    LaunchedEffect(s.screen) { if (s.screen != Screen.Session) pc.pauseOffScreen() }

    // What the session's transitions ask of the Activity and the player.
    DisposableEffect(vm, pc) {
        val ui = object : SessionUi {
            override fun startImport(uri: Uri, gen: Int) = onPicked(uri, gen)
            override fun startRecording(gen: Int) = onRecord(gen)
            override fun stopRun() = onStop()
            override fun processQueue() = onProcessQueue()
            override fun pausePlayer() {
                runCatching { pc.player?.takeIf { it.isPlaying }?.pause() }
                pc.isPlaying = false; pc.buffering = false
            }
            override fun showPaused() { pc.isPlaying = false }
            // Swap the source to another file of the SAME audio, carrying the playhead and play-state.
            override fun carryPlayhead(uri: Uri) = pc.carryPlayhead(uri)
            override fun startActivity(intent: Intent) { runCatching { context.startActivity(intent) } }
        }
        vm.ui = ui
        onDispose { if (vm.ui === ui) vm.ui = null }
    }

    // Live-recording timer.
    var recSeconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(s.isRecording) {
        // A recording this screen re-attached to has been going for a while already.
        recSeconds = vm.recordingStartedAt()?.let { ((System.currentTimeMillis() - it) / 1000).toInt().coerceAtLeast(0) } ?: 0
        while (vm.now.isRecording) { delay(1000); recSeconds++ }
    }

    // Leaving the app (Home, app switch, screen off) must not lose edits: Android may kill the
    // process before the user ever comes back through Back. Flush on ON_PAUSE, while the app is
    // still foreground and allowed to start the service.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
            if (ev == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                if (vm.now.screen == Screen.Session) runCatching { vm.persistEdits() }
                // The edits are safe in their journal already; folding them into the m4a now, while
                // the app is idle, keeps the session files current for other readers and old versions.
                studio.primeminutes.service.EditSaver.foldSoon(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // --- First-use model downloads (DownloadPlan): the size, and a warning off Wi-Fi, before any byte. ---
    // Shown once at first launch, and again before a recording or an import that would download.
    var dlAsk by remember { mutableStateOf<DownloadAsk?>(null) }
    var dlUnmetered by remember { mutableStateOf(true) }
    fun withModels(onWait: (suspend () -> Unit)? = null, onLater: () -> Unit = {}, action: () -> Unit) {
        scope.launch {
            val p = withContext(Dispatchers.IO) { ModelPrefetch.pending(context) }
            val unmetered = ModelPrefetch.unmetered(context)
            if (DownloadPlan.decide(ModelPrefetch.consent(context), unmetered, p) == DownloadPlan.Action.PROCEED) action()
            else {
                dlAsk?.onLater?.invoke()   // the question this one takes the place of can no longer be answered
                dlUnmetered = unmetered; dlAsk = DownloadAsk(p, action, onWait, onLater)
            }
        }
    }
    // PM-03: meetings recorded before the models arrived wait in the queue. It starts when they do,
    // and a download that needs consent is asked for after the recording, never in front of it.
    var speechReady by remember { mutableStateOf(true) }
    var modelsReady by remember { mutableStateOf(true) }
    var seenQueued by remember { mutableStateOf(-1) }
    LaunchedEffect(s.config.asrLatencyMs, s.config.llmModelId, s.running, s.isRecording, s.recentsVersion, prefetching == null) {
        val (speech, all, queued) = withContext(Dispatchers.IO) {
            val mm = ModelManager(context)
            val speech = mm.asrReady(s.config.asrLatencyMs)
            val summarizes = LlmRegistry.summarizerSupported(studio.primeminutes.core.config.ConfigStore.totalMem(context))
            Triple(speech, speech && (!summarizes || mm.llmReady(mm.readerSpec(s.config.llmModelId))),
                studio.primeminutes.core.library.ProcessingQueue.size(context))
        }
        val arrived = speech && !speechReady || all && !modelsReady
        speechReady = speech
        modelsReady = all
        val idle = !s.running && !s.isRecording
        if (arrived && idle && queued > 0) studio.primeminutes.service.QueueStarter.start(context, modelsIn = all)
        // The first look is the launch's: its own prompt below covers it.
        if (seenQueued < 0) seenQueued = queued
        else if (idle && !all && queued > seenQueued && dlAsk == null) {
            seenQueued = queued
            val p = withContext(Dispatchers.IO) { ModelPrefetch.pending(context) }
            val unmetered = ModelPrefetch.unmetered(context)
            if (DownloadPlan.decide(ModelPrefetch.consent(context), unmetered, p) == DownloadPlan.Action.ASK && dlAsk == null) {
                dlUnmetered = unmetered; dlAsk = DownloadAsk(p)
            }
        } else if (idle) seenQueued = queued
    }
    /** "Only on Wi-Fi" was chosen: these wait in the queue, which starts when their models arrive (above) or
     *  at the next launch. [ids] runs off the main thread. */
    suspend fun queueForWifi(ids: () -> List<String>) {
        // Counted before the list is re-read: the user just chose to wait, so is not asked again at once.
        seenQueued = withContext(Dispatchers.IO) {
            ProcessingQueue.enqueue(context, ids())
            ProcessingQueue.size(context)
        }
        RunRegistry.queueStopped = false   // queued by the user
        vm.bumpRecents()
        // With the speech model already here, the transcript need not wait for the summary model.
        if (speechReady) onProcessQueue()
    }
    /** The app's copy of an import that cannot run yet (no consent for its models on this network): kept in
     *  the library and queued. The marker stays if that fails, so the next launch offers it. */
    suspend fun queueImport(local: File) {
        val queued = withContext(Dispatchers.IO) {
            SessionLibrary.promoteImport(context, local, title = null,
                captureStart = studio.primeminutes.core.audio.MediaDate.captureStartMs(context, Uri.fromFile(local)) ?: SessionLibrary.UNKNOWN_START)
        }
        vm.setStatus("")
        if (queued != null) { ImportRecovery.clearOwn(context, local); queueForWifi { listOf(queued.id) } }
    }
    /** A recording or a run an import would end without asking (the queue only makes way). */
    fun workUnderWay() = vm.now.isRecording || (vm.now.running && !vm.now.watchingQueue)
    fun declineImport(file: SharedImport) { sharedImports.decline(file); if (!workUnderWay()) vm.setStatus("") }
    /** Import a shared [file]; it waits in the library when its models may not be fetched now. [confirmed]: the
     *  user agreed to end what is running. */
    fun startImport(file: SharedImport, confirmed: Boolean = false) {
        withModels(onWait = { sharedImports.dropRepeated(file.copy); queueImport(file.copy) },
            onLater = { declineImport(file) }) {
            scope.launch {
                // Something may have started since the file came, behind the model question.
                if (!sharedImports.start(file, mayStart = { confirmed || !workUnderWay() }) { vm.launchAudio(Uri.fromFile(file.copy)) })
                    sharedImports.ask(file)
            }
        }
    }
    sharedImports.asking?.let { file ->
        AlertDialog(
            onDismissRequest = { if (sharedImports.answered(file)) declineImport(file) },
            title = { Text(stringResource(R.string.import_confirm_title)) },
            text = { Text(stringResource(if (s.isRecording) R.string.import_confirm_recording else R.string.import_confirm_running)) },
            confirmButton = {
                TextButton(onClick = {
                    if (sharedImports.answered(file)) startImport(file, confirmed = true)
                }) {
                    Text(stringResource(R.string.import_confirm_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { if (sharedImports.answered(file)) declineImport(file) }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    fun recoveryBusy() = RecoveryGuard.busy(vm.now.isRecording, RunRegistry.recordingJobActive,
        MainActivity.startRecordingAsked.value, vm.now.running, vm.now.watchingQueue)
    /** The one way a recovery offer starts a run: never over a live recording or another job (checked at
     *  the tap, and again once the model check is done), and no download without consent. */
    fun recoverGuarded(notice: RecoveryNotice, onWait: (suspend () -> Unit)? = null, launch: () -> Unit) {
        if (recoveryBusy()) { vm.notify(currentResources.getString(R.string.recovery_busy)); return }
        withModels(onWait = onWait?.let { wait -> suspend { recoveryNotices.remove(notice); wait() } }) {
            if (recoveryBusy()) vm.notify(currentResources.getString(R.string.recovery_busy))
            else { recoveryNotices.remove(notice); launch() }
        }
    }
    /** An interrupted import the user was asked to drop: its marker and the app's copy. */
    var discardImport by remember { mutableStateOf<Triple<RecoveryNotice, File, String>?>(null) }
    discardImport?.let { (notice, copy, name) ->
        AlertDialog(
            onDismissRequest = { discardImport = null },
            title = { Text(stringResource(R.string.recovery_discard_title)) },
            text = { Text(stringResource(R.string.recovery_discard_message, name)) },
            confirmButton = {
                TextButton(onClick = {
                    discardImport = null; recoveryNotices.remove(notice)
                    // Only this import's own marker: one started since must keep its recovery.
                    ImportRecovery.discard(context, copy)
                }) { Text(stringResource(R.string.recovery_discard)) }
            },
            dismissButton = { TextButton(onClick = { discardImport = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    // --- Launch recovery, without questions. (1) Interrupted live recordings: each repaired WAV is
    // promoted into the app library and queued. (2) An interrupted import carries on from its saved
    // progress, once, if nothing needs consent; else it is only offered. (3) A stopped session is only offered.
    // One effect, so the paths can't race each other's RecordingRecovery.pending() side effects. ---
    LaunchedEffect(Unit) {
        // recordingJobActive is set on MAIN in onStartCommand — before any recreation could run
        // this check — closing the window where recordingActive (set later, on the pipeline
        // thread) was still false and pending() would "recover" (move!) a live capture's WAV.
        if (RunRegistry.recordingActive || RunRegistry.recordingJobActive) { sharedImports.launchRecovered(); return@LaunchedEffect }
        // Read first: with no interrupted import, a file shared at launch need not wait for the rest. Not while one
        // runs (the Activity recreated): the marker names that very file.
        val pendingImport = if (RunRegistry.pipelineActive || workUnderWay()) null
            else withContext(Dispatchers.IO) { ImportRecovery.pending(context) }
        if (pendingImport == null) sharedImports.launchRecovered()
        val res = resources
        val recovered = withContext(Dispatchers.IO) {
            RecordingRecovery.pending(context).map { wav ->
                val secs = RecordingRecovery.seconds(wav)
                Triple(RecordingRecovery.intoLibrary(context, wav), wav, secs)
            }
        }
        recovered.forEach { (entry, wav, secs) ->
            vm.bumpRecents()
            recoveryNotices += if (entry != null) {
                RecoveryNotice(res.getString(R.string.recovery_recording_queued, fmtSec(secs)))
            } else {
                // Not in the library (no room?): the marker stays, and saving it can be tried again from here.
                RecoveryNotice(res.getString(R.string.recovery_recording_found, fmtSec(secs)), res.getString(R.string.recover_finish), { n ->
                    recoverGuarded(n) {
                        scope.launch {
                            if (withContext(Dispatchers.IO) { RecordingRecovery.intoLibrary(context, wav) } == null) {
                                recoveryNotices += n   // still no room: still on offer
                                vm.notify(res.getString(R.string.sub_no_space))
                                return@launch
                            }
                            vm.bumpRecents()
                            recoveryNotices += RecoveryNotice(res.getString(R.string.recovery_recording_queued, fmtSec(secs)))
                            onProcessQueue()
                        }
                    }
                })
            }
        }
        var importStarted = false
        pendingImport?.let { (copy, name) ->
            // Continue after the progress saved while it was transcribed, if any.
            val finish = {
                TranscriptionService.importResumeRequested = true
                vm.launchAudio(Uri.fromFile(copy))
            }
            val prefs = context.getSharedPreferences("recovery", Context.MODE_PRIVATE)
            // Both models: a foreground import also fetches a missing summary model.
            val ready = withContext(Dispatchers.IO) {
                val mm = ModelManager(context)
                mm.asrReady(s.config.asrLatencyMs) &&
                    (!LlmRegistry.summarizerSupported(studio.primeminutes.core.config.ConfigStore.totalMem(context)) ||
                        mm.llmReady(mm.readerSpec(s.config.llmModelId)))
            }
            // Read on main, after the IO: a record shortcut or a tap may have started something meanwhile.
            if (RecoveryGuard.autoResume(shareAtLaunch, prefs.getString("auto_import", null) == copy.absolutePath,
                    recoveryBusy(), RunRegistry.pipelineActive, ready, ModelPrefetch.consent(context), ModelPrefetch.unmetered(context))
            ) {
                prefs.edit().putString("auto_import", copy.absolutePath).apply()
                importStarted = true
                finish()
                recoveryNotices += RecoveryNotice(res.getString(R.string.recovery_import_resumed, name))
            } else {
                recoveryNotices += RecoveryNotice(res.getString(R.string.recovery_import_found, name), res.getString(R.string.recover_finish),
                    { n -> recoverGuarded(n, onWait = { queueImport(copy) }) { finish() } },
                    onDiscard = { n -> discardImport = Triple(n, copy, name) }, copy = copy)
            }
        }
        sharedImports.launchRecovered()   // its offer is up: a file shared at launch can be compared with it
        if (recovered.isEmpty() && pendingImport == null && !RunRegistry.pipelineActive) {
            withContext(Dispatchers.IO) {
                SessionLibrary.list(context)
                    .filter { SessionLibrary.interrupted(context, it.id) }
                    .maxByOrNull { it.createdAt }
            }?.let { e ->
                val title = e.title ?: SessionLibrary.defaultTitle(context, e.createdAt)
                recoveryNotices += RecoveryNotice(res.getString(R.string.resume_prompt_message, title), res.getString(R.string.action_resume), { n ->
                    recoverGuarded(n, onWait = { queueForWifi { listOf(e.id) } }) { vm.resumeEntry(e) }
                }, entryId = e.id)
            }
        }
        // Podcast / YouTube items whose download a kill cut short carry on (from their partial file).
        studio.primeminutes.online.ImportDownloads.kick(context)
        // SessionAutosave is legacy: the library durably holds every session. Discard any old snapshot.
        withContext(Dispatchers.IO) { SessionAutosave.clear(context) }
        // Invariant: a non-empty queue means the user already asked for processing — so if no
        // pipeline is live (process death mid-drain, or a kill before the post-run auto-resume),
        // restart the drain. Runs even when a recording was recovered above: the queue's ⋮ menu has
        // no "start" action, so returning early stranded every queued item.
        // (An import just resumed above owns the pipeline; the queue follows it.)
        // The Activity recreated in the same process comes here too: a queue the user stopped stays stopped.
        if (!importStarted && !RunRegistry.pipelineActive)
            withContext(Dispatchers.IO) { studio.primeminutes.service.QueueStarter.start(context, modelsIn = false) }
    }
    // The offer to resume a meeting goes once that meeting was finished, queued, deleted or taken up another way.
    LaunchedEffect(s.recentsVersion, s.running, s.libraryDir, s.queueItemId) {
        val running = s.libraryDir?.name?.takeIf { s.running }
        val over = recoveryNotices.filter { n ->
            n.entryId != null && (n.entryId == running || !withContext(Dispatchers.IO) { SessionLibrary.interrupted(context, n.entryId) })
        }
        recoveryNotices.removeAll(over)
    }
    LaunchedEffect(dlAsk != null) { onDownloadPrompt(dlAsk != null) }
    var wasRecording by rememberSaveable { mutableStateOf(false) }
    var recStartedAt by rememberSaveable { mutableStateOf(0L) }
    LaunchedEffect(s.isRecording, s.pendingNextTalk) {
        // "Split & next": the capture only pauses between two recordings, nothing is asked over the next one.
        if (s.pendingNextTalk) return@LaunchedEffect
        if (s.isRecording && recStartedAt == 0L) recStartedAt = vm.recordingStartedAt() ?: System.currentTimeMillis()
        if (wasRecording && !s.isRecording) {
            // A few seconds of recording is not the long job the question is about.
            if (System.currentTimeMillis() - recStartedAt >= MainActivity.LONG_JOB_SEC * 1000) onRecordingStopped()
            recStartedAt = 0L
        }
        wasRecording = s.isRecording
    }
    /** A downloaded podcast / YouTube item, tapped: processed now, or after the job that runs (one at a time). */
    fun processDownloaded(e: SessionLibrary.Entry) {
        if (RunRegistry.busy || vm.now.isRecording) {
            studio.primeminutes.online.ImportDownloads.markReady(e.id)
            vm.notify(resources.getString(R.string.dl_will_start))
        } else withModels(onWait = { queueForWifi { listOf(e.id) } }) { vm.processDownloaded(e) }
    }
    LaunchedEffect(Unit) {
        // A replaced reader model whose successor already loads (a migration that finished): its files go.
        val p = withContext(Dispatchers.IO) { runCatching { ModelManager(context).reclaimReplacedLlm() }; ModelPrefetch.pending(context) }
        val unmetered = ModelPrefetch.unmetered(context)
        // DEV (debug builds): `--ez vox_dlgate true` shows the prompt with the full sizes, models present or not.
        if (devExtras?.getBoolean("vox_dlgate") == true) {
            val mm = ModelManager(context); val llm = LlmRegistry.byId(s.config.llmModelId)
            dlUnmetered = devExtras.getBoolean("vox_dlgate_wifi", false)
            dlAsk = DownloadAsk(DownloadPlan.pending(false, mm.asrDownloadBytes(s.config.asrLatencyMs), false, llm.totalBytes))
        } else if (p.any && ModelPrefetch.consent(context) == DownloadPlan.Consent.UNSET && !ModelPrefetch.laterThisRun) {
            // A file shared at launch may already be asking: its question also starts the import.
            if (dlAsk != null) return@LaunchedEffect
            dlUnmetered = unmetered; dlAsk = DownloadAsk(p)
        } else ModelPrefetch.maybeStart(context)
    }
    DisposableEffect(Unit) {
        val off = ModelPrefetch.watchNetwork(context)
        onDispose { off() }
    }
    dlAsk?.let { ask ->
        val (p, action, onWait, onLater) = ask
        /** False for a second tap, or one on a question another has just replaced. */
        fun answered() = (dlAsk === ask).also { if (it) dlAsk = null }
        DownloadConsentDialog(
            pending = p, unmetered = dlUnmetered,
            summarize = studio.primeminutes.core.models.LlmRegistry.summarizerSupported(studio.primeminutes.core.config.ConfigStore.totalMem(context)),
            embedReady = remember(ask, searchModelReady) { EmbedHost.ready(context) },
            onNow = now@{
                if (!answered()) return@now
                // "Download now" on Wi-Fi is no leave to use mobile data later: that is asked when it comes up.
                ModelPrefetch.setConsent(context, if (dlUnmetered) DownloadPlan.Consent.WIFI_ONLY else DownloadPlan.Consent.ANY_NETWORK)
                // With a run waiting, the run fetches what it needs (with its own progress); else prefetch now.
                if (action != null) action() else ModelPrefetch.maybeStart(context, userAsked = true)
            },
            onWifiOnly = wifi@{
                if (!answered()) return@wifi
                ModelPrefetch.setConsent(context, DownloadPlan.Consent.WIFI_ONLY)
                if (dlUnmetered) { if (action != null) action() else ModelPrefetch.maybeStart(context, userAsked = true) }
                else {
                    // Off Wi-Fi nothing starts: what was asked for is queued, and an earlier Cancel is lifted so
                    // the download starts by itself when Wi-Fi is back.
                    ModelPrefetch.maybeStart(context, userAsked = true)
                    onWait?.let { scope.launch { it() } }
                    studio.primeminutes.ui.AppSnackbar.show(context, R.string.dl_consent_waiting_wifi)
                }
            },
            onLater = { if (answered()) { ModelPrefetch.laterThisRun = true; onLater() } },
        )
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        // Same path as a share: copied into app storage and marked (ImportRecovery), so a kill
        // mid-import can finish it on the next launch.
        if (uri != null) MainActivity.sharedAudioUri.value = uri
    }

    // A share / "open with" from another app lands in MainActivity.sharedAudioUri. Copy the stream
    // into app storage while its transient grant is live, then transcribe it like any other source.
    // A shared file may itself be a saved Prime Minutes session (.ogg/.m4a) — recover it instead.
    // --- a received meeting (docs: SessionShare): restore into the library, duplicate check by session id ---
    var dupImport by remember { mutableStateOf<Triple<File, org.json.JSONObject, SessionLibrary.Entry>?>(null) }
    fun restoreShared(local: File, man: org.json.JSONObject, keepId: Boolean, fromOutside: Boolean) {
        scope.launch {
            val configured = SummaryScript.scriptFor(vm.now.config.summaryScript, context)
            val uiLang = studio.primeminutes.core.config.AppLanguage.load(context)
            val entry = withContext(Dispatchers.IO) {
                SessionLibrary.importShared(context, local, man, { m ->
                    // A Simplified-Chinese meeting stays Simplified unless the user explicitly chose 繁體中文.
                    val texts = m.optJSONArray("utterances")?.let { us -> List(us.length()) { us.optJSONObject(it)?.optString("text").orEmpty() } }.orEmpty()
                    val script = studio.primeminutes.core.reader.SummaryScriptPolicy.scriptFor(
                        configured, uiLang, studio.primeminutes.core.reader.TranscriptLanguageDetector.detect(texts),
                    )
                    val gen = OpenCcConverter.get(context, script)
                    val tr = if (script == ChineseScript.TRADITIONAL) OpenCcConverter.getTranscriptTraditional(context) else OpenCcConverter.getTranscriptSimplified(context)
                    SessionShare.convertScript(m, gen::convert, tr::convert)
                }, keepId)
            }
            vm.setStatus("")
            if (entry == null) { vm.notify(currentResources.getString(R.string.import_failed)); return@launch }
            vm.bumpRecents()
            if (vm.now.isRecording || (vm.now.running && !vm.now.watchingQueue)) vm.notify(currentResources.getString(R.string.share_received))
            else vm.openSessionUri(Uri.fromFile(entry.sessionFile))
            // Quick Share / Files leave the original where it landed (Downloads): ours is a copy. Said once.
            val prefs = context.getSharedPreferences("share", android.content.Context.MODE_PRIVATE)
            if (fromOutside && !prefs.getBoolean("hint_original_shown", false)) {
                prefs.edit().putBoolean("hint_original_shown", true).apply()
                delay(1500)
                vm.notify(currentResources.getString(R.string.share_hint_original))
            }
        }
    }
    fun receiveMeeting(local: File, man: org.json.JSONObject, fromOutside: Boolean) {
        scope.launch {
            val existing = SessionShare.sessionId(man)?.let { id -> withContext(Dispatchers.IO) { SessionLibrary.findBySessionId(context, id) } }
            if (existing != null) dupImport = Triple(local, man, existing)
            else restoreShared(local, man, keepId = true, fromOutside = fromOutside)
        }
    }
    dupImport?.let { (local, man, existing) ->
        AlertDialog(
            onDismissRequest = { dupImport = null; local.delete(); vm.setStatus("") },
            title = { Text(stringResource(R.string.share_dup_title)) },
            text = { Text(stringResource(R.string.share_dup_message, existing.title ?: SessionLibrary.defaultTitle(context, existing.createdAt))) },
            confirmButton = { TextButton(onClick = {
                dupImport = null; local.delete(); vm.setStatus("")
                vm.openSessionUri(Uri.fromFile(existing.sessionFile))
            }) { Text(stringResource(R.string.share_dup_open)) } },
            dismissButton = { TextButton(onClick = { dupImport = null; restoreShared(local, man, keepId = false, fromOutside = false) }) { Text(stringResource(R.string.share_dup_copy)) } },
        )
    }

    var pendingSharedImport by remember { mutableStateOf<Uri?>(null) }
    LaunchedEffect(Unit) {
        MainActivity.sharedAudioUri.collect { u ->
            if (u == null) return@collect
            // Consume exactly the value we observed (latest-share-wins, no lost update).
            if (!MainActivity.sharedAudioUri.compareAndSet(u, null)) return@collect
            vm.setStatus(currentResources.getString(R.string.status_importing))
            val local = withContext(Dispatchers.IO) { runCatching { copyToAppAudio(context, u) }.getOrNull() }
            if (local != null) {
                // A shared meeting (AirDrop from iOS, Quick Share, any app): restored as sent, no model needed.
                val man = withContext(Dispatchers.IO) { SessionShare.readManifest(local) }
                if (man != null && SessionShare.gate(man) == SessionShare.Gate.OK) {
                    receiveMeeting(local, man, fromOutside = u.scheme == "content")
                    return@collect
                }
                // Not a meeting and not typed as audio (octet-stream / .pmin without a manifest): refuse.
                if (man == null && !withContext(Dispatchers.IO) {
                        PrimeMinutesSession.importableReceived(
                            runCatching { context.contentResolver.getType(u) }.getOrNull(),
                            SessionViewModel.documentLabel(context, u), u.scheme == "content")
                    }) {
                    local.delete(); vm.setStatus(currentResources.getString(R.string.empty_status))
                    vm.notify(currentResources.getString(R.string.share_not_meeting))
                    return@collect
                }
                // Written by a newer app: say so, then import it as plain audio.
                if (man != null) vm.notify(currentResources.getString(R.string.share_too_new))
                // Until the service saves it into the library, this copy is the only one: a kill from here on
                // offers to finish it on the next launch.
                val file = SharedImport(local, SessionViewModel.documentLabel(context, u))
                sharedImports.arrived(file)
                // Importing supersedes the open session/recording: a share arriving mid-recording
                // must not silently kill a live capture — confirm first.
                if (workUnderWay()) sharedImports.ask(file) else startImport(file)
            } else {
                vm.setStatus(currentResources.getString(R.string.empty_status))
                vm.notify(currentResources.getString(R.string.import_failed))
            }
        }
    }

    val recordPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) vm.beginRecording()
        else vm.notify(currentResources.getString(R.string.mic_permission_required))
    }
    // Never gated on the models: the meeting is recorded at once and waits in the queue for them.
    fun requestRecord() {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) vm.beginRecording() else recordPermission.launch(Manifest.permission.RECORD_AUDIO)
    }
    LaunchedEffect(Unit) {
        MainActivity.startRecordingAsked.collect { asked ->
            if (!asked || !MainActivity.startRecordingAsked.compareAndSet(true, false)) return@collect
            // Already recording (started from the widget, say): the screen shows that capture.
            if (!vm.now.isRecording && !RunRegistry.recordingJobActive) requestRecord()
            else if (vm.now.isRecording) vm.showScreen(Screen.Capture)
        }
    }
    // The "Search meetings" shortcut: the library, search field focused. A live capture goes on.
    var focusLibrarySearch by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        MainActivity.searchAsked.collect { asked ->
            if (!asked || !MainActivity.searchAsked.compareAndSet(true, false)) return@collect
            if (vm.now.screen != Screen.Studio) vm.leaveToStudio()
            focusLibrarySearch = true
        }
    }
    // A jump to a line asked by a name/keyword alert (#53): the capture screen shows, and scrolls there.
    val alertJump by studio.primeminutes.core.alerts.KeywordAlerts.jump.collectAsState()
    LaunchedEffect(alertJump, s.isRecording) { if (alertJump != null && s.isRecording) vm.showScreen(Screen.Capture) }

    // A shared file that turned out to embed a session (detected above) is recovered here.
    LaunchedEffect(pendingSharedImport) {
        pendingSharedImport?.let { vm.openSessionUri(it); pendingSharedImport = null }
    }

    // --- Transcript text exports (portable TXT / SRT / VTT / Markdown + copy & share). ---
    val speakerLabel: (Int) -> String = { sid -> s.speakerNames[sid]?.name ?: resources.getString(R.string.speaker_n, sid + 1) }
    /** Model text (title, summary, actions, notes) as shown and exported: its S1, S2 become the
     *  transcript's speaker names, in the app's language. The saved text keeps S1, S2. */
    fun refs(text: String?, screen: Boolean = false): String? = text?.let { t ->
        studio.primeminutes.core.reader.SpeakerRefs.resolveNeutral(
            t,
            named = { sid -> s.speakerNames[sid]?.name?.takeIf { it.isNotBlank() } },
            known = s.utterances.mapNotNull { it.speaker }.toSet().ifEmpty { null },
            wrap = if (screen) ::unbreakable else ({ n -> n }),
        )
    }
    // Shared documents carry an old meeting's saved action items (new meetings have none: notes and actions
    // were retired with the v4 reader).
    fun exportActions(): studio.primeminutes.core.export.ExportNotes.Section? =
        studio.primeminutes.core.export.ExportNotes.documentActions(resources.getString(R.string.export_heading_actions), s.actionItems, null) { refs(it) ?: it }
    // Active utterance for the synced highlight: the line whose [start, end] holds the playhead.
    // In an inter-utterance gap (silence), switch to the next line at the gap's MIDPOINT so the
    // highlight anticipates upcoming speech instead of staying a line behind during the pause.
    // Derived: the playhead moves every 150 ms while playing; only a change of line recomposes.
    val activeIndex by remember { derivedStateOf {
        val sec = positionMs / 1000.0
        val utts = s.utterances
        val n = utts.size
        var i = -1
        while (i + 1 < n && utts[i + 1].startSec <= sec) i++
        if (i >= 0 && i + 1 < n && sec > utts[i].endSec) {
            val mid = (utts[i].endSec + utts[i + 1].startSec) / 2.0
            if (sec >= mid) i + 1 else i
        } else i
    } }

    val summarizes = remember { studio.primeminutes.core.models.LlmRegistry.summarizerSupported(studio.primeminutes.core.config.ConfigStore.totalMem(context)) }
    // Below the RAM gate there is no summary to land on: the transcript.
    LaunchedEffect(s.sessionGen) { sessTab = if (s.summary != null && summarizes) 0 else 2 }
    val utterances = s.utterances
    val stats = computeDiarizationStats(utterances)
    // Landscape uses a two-pane layout: title/summary/stats move to a left overview pane.
    // Window size, not LocalConfiguration: the latter is wrapped for the language switch and must
    // never be the source of truth for layout.
    val landscape = studio.primeminutes.ui.components.rememberIsLandscape()
    val hasOverview = s.title != null || s.summary != null || s.actionItems != null || stats.perSpeaker.isNotEmpty()
    // Landscape, or a window 840 dp wide (foldable, tablet), with something to show → side-by-side
    // overview + transcript panes; otherwise a single column with the two tabs.
    val twoPane = studio.primeminutes.ui.components.WidthClass.twoPane(
        studio.primeminutes.ui.components.rememberWindowWidthDp(), landscape, hasOverview)
    // Hoisted so fold / unfold and tab swipes keep their place.
    val overviewScroll = remember(s.sessionGen) { androidx.compose.foundation.ScrollState(0) }
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(initialPage = if (sessTab == 0) 0 else 1) { 2 }
    val headerCount = 0   // tabs (portrait) and the left pane (landscape) own the overview now
    // Matches for find-in-transcript; recompute when the query or the transcript changes.
    val searchMatches = remember(s.searchQuery, utterances, semanticTargets) {
        if (s.searchQuery.isBlank()) emptyList()
        else {
            val lex = utterances.indices.filter { utterances[it].text.contains(s.searchQuery, ignoreCase = true) }
            if (semanticTargets.isEmpty()) lex
            else (lex + semanticTargets.filter { it in utterances.indices }).distinct().sorted()
        }
    }
    // A run rewrites the texts, so a replacement made now would be lost (like every line edit).
    val canReplace = utterances.isNotEmpty() && !s.running && !s.isRecording
    // DEV: `--es vox_replace "佩"` (with vox_open) opens "Find and replace" on that text; `--es vox_replace_with "…"` fills the other field.
    var devReplaceAsked by remember { mutableStateOf(false) }
    if (devExtras?.getString("vox_replace") != null && !devReplaceAsked) LaunchedEffect(s.utterances.size) {
        if (s.utterances.isEmpty()) return@LaunchedEffect
        delay(1_500); devReplaceAsked = true; sessTab = 2; replaceFrom = devExtras.getString("vox_replace")
    }
    // Dense pass over the open session's index (index.bin next to its session file). Only for a
    // library session with the model present; the index is requested when it is missing.
    val semanticAvailable = searchModelReady && s.libraryDir != null && !s.running   // a meeting still processing has no index yet
    LaunchedEffect(s.searchQuery, semanticSearch, s.libraryDir, s.searchActive, indexingIds) {
        val wasIndexing = semanticIndexing
        semanticTargets = emptyList(); densePassages = emptyList(); semanticIndexing = false
        val dir = s.libraryDir
        val q = s.searchQuery.trim()
        if (!s.searchActive || !semanticSearch || !semanticAvailable || dir == null || q.isBlank()) return@LaunchedEffect
        delay(300)
        val e = withContext(Dispatchers.IO) { SessionLibrary.byId(context, dir.name) } ?: return@LaunchedEffect
        LibrarySearch.load(context, e)
        if (!withContext(Dispatchers.IO) { LibrarySearch.indexed(e) }) {
            // No index yet: the merge below would be keyword-only and look like "no matches". Say so
            // (results area) and queue the build; indexingIds re-runs this effect when it lands.
            semanticIndexing = true
            android.util.Log.i("primeminutes-search", "≈ on ${dir.name}: index missing, keyword-only for now, index requested")
            LibraryIndexer.request(context, dir.name)
            return@LaunchedEffect
        }
        if (wasIndexing) android.util.Log.i("primeminutes-search", "index ready for ${dir.name}: semantic search re-run")
        val qv = runCatching { EmbedHost.use(context, 1) { it.embed(Embedder.Prompts.query(q)) } }.getOrNull() ?: return@LaunchedEffect
        // One meeting through the library's dense pass: its notes and chunks above the shared threshold.
        val ps = LibrarySearch.dense(context, listOf(e), qv, maxPassages = studio.primeminutes.core.embed.MeetingSearch.DENSE_PASSAGES, snippetChars = 300)
            .flatMap { it.passages }
        densePassages = ps
        semanticTargets = ps.filter { it.kind == SessionIndex.Kind.CHUNK }.map { it.uttIndex }
    }
    // The results list under the bar: AI notes then lines, the meaning-only ones when ≈ is on.
    val meetingResults = remember(s.searchQuery, utterances, densePassages, s.searchActive) {
        if (!s.searchActive) emptyList()
        else studio.primeminutes.core.embed.MeetingSearch.results(s.searchQuery, utterances, emptyList(), densePassages)
    }
    LaunchedEffect(s.searchQuery) { if (s.searchQuery.isNotBlank()) resultsOpen = true }
    // DEV: `--es vox_msearch "…"` (with vox_open) opens the in-meeting search with that query; `--ez vox_sem true` adds ≈.
    var devSearchAsked by remember { mutableStateOf(false) }
    if (devExtras?.getString("vox_msearch") != null && !devSearchAsked) LaunchedEffect(s.utterances.size) {
        if (s.utterances.isEmpty()) return@LaunchedEffect
        delay(1_500); devSearchAsked = true; sessTab = 2
        semanticSearch = devExtras.getBoolean("vox_sem"); vm.setSearch(true, devExtras.getString("vox_msearch")!!)
    }
    // The search model's cold load was most of an in-meeting Ask's retrieval (3.8–5.7 s of ~4–6 s on the
    // Note10+, the passes themselves 40 ms): load it while the user types, as the Studio search box does.
    LaunchedEffect(s.searchActive) { if (s.searchActive && searchModelReady && !s.running) EmbedHost.preload(context, 2) }
    // The open meeting as a library entry (the in-meeting Ask's scope); null for a file opened from outside.
    // A meeting on screen with its result is read (the library's "Unread" filter).
    LaunchedEffect(s.screen, s.libraryDir, s.recentsVersion, s.running) {
        val dir = s.libraryDir ?: return@LaunchedEffect
        if (s.screen == Screen.Session && !s.running &&
            withContext(Dispatchers.IO) { SessionLibrary.markOpened(dir) }) vm.bumpRecents()
    }
    val meetingEntry by produceState<SessionLibrary.Entry?>(null, s.libraryDir, s.recentsVersion) {
        value = s.libraryDir?.let { d -> withContext(Dispatchers.IO) { SessionLibrary.byId(context, d.name) } }
    }
    // An untitled meeting is renamed from the name it is listed under.
    val titleToEdit = SessionReducer.titleToEdit(s, meetingEntry?.let { it.title ?: SessionLibrary.defaultTitle(context, it.createdAt) })
    // What is typed in the title editor, kept across the portrait / two-pane layouts (the editor moves).
    val titleDraft = rememberSaveable(s.editingTitle, s.titleStart) { arrayOf(s.titleStart) }
    // Below the RAM gate the entry stays: tapping it says why Ask is missing and offers the transcript search.
    val askMeetingAvailable = s.config.askEnabled && (askModelReady || !summarizes) && meetingEntry != null && utterances.isNotEmpty()
    fun pickResult(r: studio.primeminutes.core.embed.MeetingSearch.Result) {
        resultsOpen = false
        searchMatches.indexOf(r.line).takeIf { it >= 0 }?.let { matchPos = it }
        // The library-passage path: transcript tab, the line in view, the player parked there (paused).
        pendingSeekSec = if (r.kind == studio.primeminutes.core.embed.MeetingSearch.Kind.LINE) utterances.getOrNull(r.line)?.startSec ?: r.timeSec else r.timeSec
    }
    // A passage tapped in the library search: once the session is open, show the transcript at it.
    LaunchedEffect(pendingSeekSec, s.opening, s.transcriptReady) {
        val t = pendingSeekSec ?: return@LaunchedEffect
        if (s.opening || !s.transcriptReady || s.utterances.isEmpty()) return@LaunchedEffect
        pendingSeekSec = null
        val idx = studio.primeminutes.core.embed.MeetingSearch.lineAt(s.utterances, t).coerceAtLeast(0)
        // A search hit opens the same citation preview as a summary anchor (the tab stays); its
        // "View in transcript" button goes to the line. Set before any suspension (the effect's own key
        // change cancels it), and owned by this load so the close-on-load effect leaves it open.
        citeOwner = s.sessionGen to s.utterances.size
        citeTarget = idx
        citeSec = s.utterances.getOrNull(idx)?.startSec?.toInt() ?: t.toInt()
        citeWindow = studio.primeminutes.core.cite.CiteWindow.around(idx, s.utterances.size)
        citeGen++
        // The player waits there too (paused), as on iOS: Play starts at the passage, not at 0:00. At the
        // line's start rounded up: a truncated 65.3337 s (or a note's whole 3:22 before a line at 202.4 s)
        // made the line above the playing one.
        val ms = s.utterances.getOrNull(idx)?.let { studio.primeminutes.core.embed.MeetingSearch.parkMs(it.startSec) } ?: (t * 1000).toInt()
        positionMs = ms
        kotlinx.coroutines.withTimeoutOrNull(5_000) { snapshotFlow { durationMs }.first { it > 0 } }
        positionMs = ms.coerceIn(0, maxOf(durationMs, ms))
        pc.seekTo(positionMs)
    }
    LaunchedEffect(s.searchQuery) { matchPos = 0 }
    fun searchPrev() { if (searchMatches.isNotEmpty()) matchPos = (matchPos - 1 + searchMatches.size) % searchMatches.size }
    fun searchNext() { if (searchMatches.isNotEmpty()) matchPos = (matchPos + 1) % searchMatches.size }
    fun closeSearch() { vm.setSearch(false, ""); semanticTargets = emptyList() }
    // Playback auto-follow — karaoke-style, but it must not FIGHT the user. Suppressed while
    // searching, while editing a line/speaker, when NOT actively playing, and for a few seconds after
    // the user manually scrolls. `autoScrolling` tags our OWN programmatic scroll.
    var autoScrolling by remember { mutableStateOf(false) }
    var lastUserScrollNanos by remember { mutableLongStateOf(0L) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling && !autoScrolling) lastUserScrollNanos = System.nanoTime()
        }
    }
    LaunchedEffect(activeIndex) {
        val editing = s.editingIndex >= 0 || s.editingSpeakerId != null
        val recentlyUserScrolled = System.nanoTime() - lastUserScrollNanos < 4_000_000_000L
        if (s.searchQuery.isBlank() && isPlaying && !editing && !recentlyUserScrolled &&
            activeIndex in s.utterances.indices
        ) {
            autoScrolling = true
            runCatching { listState.animateScrollToItem(headerCount + activeIndex, scrollOffset = -200) }
            autoScrolling = false
        }
    }
    // Keep the current search match in view as the user steps through, and move the player
    // there too (as iOS does): stepping through matches leaves the playhead behind otherwise,
    // so Play starts at 0:00 instead of the match on screen.
    LaunchedEffect(matchPos, searchMatches) {
        searchMatches.getOrNull(matchPos)?.let { idx ->
            runCatching { listState.animateScrollToItem(headerCount + idx, scrollOffset = -120) }
            s.utterances.getOrNull(idx)?.let { u ->
                positionMs = studio.primeminutes.core.embed.MeetingSearch.parkMs(u.startSec)
                pc.seekTo(positionMs)
            }
        }
    }

    // Active-model summary for the summary/title cards' attribution chip.
    val llmId = s.sessionModels?.first ?: s.config.llmModelId
    val llmDisplay = LlmRegistry.RETIRED_NAMES[llmId] ?: LlmRegistry.byId(llmId).displayName
    // Provenance for the TRANSCRIPT half of the pipeline, mirroring the summary's "via ..." line:
    // the ids that ACTUALLY produced this transcript, not today's default.
    val asrDisplay = AsrBackend.fromId(s.sessionModels?.third ?: s.config.asrBackend).shortName
    val diarizationDisplay = stringResource(R.string.pipeline_diar_nemotron)

    // The utterance list — shared by the portrait (single column) and landscape (right pane) layouts.
    val speakerIds = utterances.mapNotNull { it.speaker }.distinct().sorted()
    // Boundary handles are out of the way while reading; ⋮ or a line's long-press shows them.
    var showSeams by remember(s.sessionGen) { mutableStateOf(false) }
    var focusSpeaker by remember(s.sessionGen) { mutableStateOf<Int?>(null) }
    val uiHints = remember { context.getSharedPreferences("ui_hints", android.content.Context.MODE_PRIVATE) }
    var skipSilence by remember { mutableStateOf(uiHints.getBoolean("skip_silence", false)) }
    val silenceJumps = remember(skipSilence, utterances) {
        if (!skipSilence) emptyList() else studio.primeminutes.core.audio.SkipSilence.jumps(
            utterances.map { (it.startSec * 1000).toInt() to (it.endSec * 1000).toInt() })
    }
    SideEffect {
        pc.silenceJumps = silenceJumps
        // A voice sample or boundary preview is a few seconds long: it must not jump into the next speaker.
        pc.skipSuppressed = { previewJob?.isActive == true }
    }
    // Pins of the moments marked while recording.
    val bookmarks = remember(s.libraryDir, s.sessionGen) { studio.primeminutes.core.library.Bookmarks.of(s.libraryDir) }
    val markedRows = remember(bookmarks, utterances) {
        studio.primeminutes.core.library.Bookmarks.markedLines(utterances.map { it.startSec }, bookmarks)
    }
    val canAdjustSpeakers = !s.running && speakerIds.size > 1
    val transcriptItems: LazyListScope.() -> Unit = {
        items(count = utterances.size, key = { utterances[it].index }) { idx ->
            val u = utterances[idx]
            // Consecutive utterances from the same speaker read as one turn: only the
            // first line of a run carries the speaker chip (timestamps stay per line).
            val speakerChanged = idx == 0 || utterances[idx - 1].speaker != u.speaker
            // A seam handle between two speakers (finished transcripts only: live lines still move).
            val seam = !s.running && idx > 0 && speakerChanged && u.speaker != null && utterances[idx - 1].speaker != null
            if (seam && showSeams) {
                val a = utterances[idx - 1].speaker!!; val b = u.speaker!!
                studio.primeminutes.ui.SpeakerSeam(
                    Color(speakerColorOn(a, pal.isDark)), Color(speakerColorOn(b, pal.isDark)),
                    s.speakerNames[a]?.name ?: stringResource(R.string.speaker_n, a + 1),
                    s.speakerNames[b]?.name ?: stringResource(R.string.speaker_n, b + 1),
                    onOpen = { boundarySeam = idx },
                )
            }
            UtteranceRow(
                utt = u,
                showSpeaker = speakerChanged,
                active = idx == activeIndex,
                highlight = if (s.searchActive) s.searchQuery else "",
                isEditing = s.editingIndex == idx,
                speakerNames = s.speakerNames,
                // The name is given in the people picker (a sheet), not inline any more.
                editingSpeakerId = null,
                onSeek = { sec -> lastUserScrollNanos = 0L; resumeOrRecover((sec * 1000).toInt()) },
                onBeginEdit = { vm.beginLineEdit(idx) },
                onSaveText = { newText -> vm.saveLineText(idx, newText) },
                onCancelEdit = { vm.cancelLineEdit() },
                onBeginSpeakerEdit = { sid -> vm.beginSpeakerEdit(sid, idx) },
                onCommitSpeakerName = { sid, name -> vm.commitSpeakerName(sid, name) },
                onCancelSpeakerEdit = { vm.cancelSpeakerEdit() },
                speakerIds = speakerIds,
                onReassignLine = { target -> vm.reassignLine(idx, target) },
                // A merge relabels every line of a speaker: confirmed first, then offered for Undo.
                onMergeSpeaker = { target -> u.speaker?.let { mergeAsk = it to target } },
                onSplitLine = if (!s.running && studio.primeminutes.data.BoundaryEdits.tokenize(u.text).size > 1) ({ splitLineAt = idx }) else null,
                topPadding = if (seam && showSeams) 0.dp else null,
                onAdjustSpeakers = if (canAdjustSpeakers && !showSeams) ({ showSeams = true }) else null,
                // Like the seams: a run rewrites the lines, so a move/merge/edit made now would be lost.
                editable = !s.running,
                bookmarked = idx in markedRows,
                continues = studio.primeminutes.core.events.SoftSplit.continues(utterances, idx),
            )
        }
    }

    // Title / summary / speaker-stats overview — the Summary tab in portrait, the left pane in
    // landscape. onSeek only when there IS audio to seek.
    // A citation (summary pill, 核對, in-meeting Ask) plays from there AND opens the preview of the
    // turns around it above the player; with no audio, the preview alone.
    fun openCite(ms: Int) {
        val target = studio.primeminutes.core.cite.CiteWindow.target(ms / 1000, s.utterances.map { it.startSec })
        if (target != null) {
            citeTarget = target
            citeSec = ms / 1000
            citeWindow = studio.primeminutes.core.cite.CiteWindow.around(target, s.utterances.size)
            citeGen++
        }
        if (s.audioUri != null) { lastUserScrollNanos = 0L; seekAndPlay(ms) }
    }
    // Another meeting, or a transcript rewritten under it: the preview's indices mean nothing any more.
    LaunchedEffect(s.sessionGen, s.utterances.size) { if (citeOwner != (s.sessionGen to s.utterances.size)) closeCite() }
    // While playing, the highlight follows playback inside the panel (the window moves on once it leaves).
    LaunchedEffect(activeIndex, isPlaying) {
        if (citeTarget >= 0 && isPlaying) citeWindow = studio.primeminutes.core.cite.CiteWindow.follow(citeWindow, activeIndex, s.utterances.size)
    }
    // A few seconds after the cited passage has played out, the preview steps aside (the player plays on).
    val citePlayedOut by remember { derivedStateOf {
        val u = s.utterances.getOrNull(citeTarget)
        // The passage: the cited turn, and at least 15 s from the cite (a short turn would close it at once).
        u != null && isPlaying && positionMs / 1000.0 > maxOf(u.endSec, citeSec + 15.0)
    } }
    LaunchedEffect(citePlayedOut, citeGen) {
        if (citePlayedOut) { delay(5_000); closeCite() }
    }
    // 「看完整逐字稿 →」: the transcript tab, at the cited line (playback is left as it is).
    fun openCiteInTranscript() {
        val idx = citeTarget.takeIf { it >= 0 } ?: return
        closeCite()
        sessTab = 2
        scope.launch {
            kotlinx.coroutines.withTimeoutOrNull(3_000) {
                snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > headerCount + idx }
            }
            lastUserScrollNanos = System.nanoTime()
            runCatching { listState.scrollToItem(headerCount + idx, scrollOffset = -120) }
        }
    }
    val anchorSeek: ((Int) -> Unit)? = if (s.audioUri != null || s.utterances.isNotEmpty()) ({ ms -> openCite(ms) }) else null
    // The download item this screen shows (re-read as its download state changes on disk).
    val dlChangesNow by studio.primeminutes.online.ImportDownloads.changes.collectAsState()
    val dlStateNow by studio.primeminutes.online.ImportDownloads.state.collectAsState()
    val dlEntry by produceState<SessionLibrary.Entry?>(null, s.downloadEntryId, dlChangesNow) {
        value = s.downloadEntryId?.let { id -> withContext(Dispatchers.IO) { SessionLibrary.byId(context, id) } }
    }
    val copySummaryHaptic = LocalHapticFeedback.current
    fun copySummary() {
        val sm = s.summary ?: return
        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
        cm?.setPrimaryClip(android.content.ClipData.newPlainText("Prime Minutes summary", studio.primeminutes.core.share.ShareKit.withNotice(refs(sm) ?: sm, resources.getString(R.string.summary_ai_caution))))
        copySummaryHaptic.confirm()
        scope.launch { snackbarHostState.showSnackbar(resources.getString(R.string.summary_copied)) }
    }
    /** The summary paragraph whose picture is previewed (issue #102), as shown on screen. */
    var cardParagraph by rememberSaveable(s.sessionGen) { mutableStateOf<String?>(null) }
    val cardStages = remember { File(context.cacheDir, "card_preview") }
    // Old cards go at launch and on every return to the app.
    val cardLifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(cardLifecycle) {
        withContext(Dispatchers.IO) { studio.primeminutes.core.share.ParagraphCard.deleteStages(cardStages) }   // left by a kill
        cardLifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            withContext(Dispatchers.IO) { studio.primeminutes.core.share.ParagraphCard.deleteOld(File(context.cacheDir, "share_out")) }
        }
    }
    val paragraphActions = studio.primeminutes.ui.ParagraphActions(
        onCopy = { p ->
            context.getSystemService(android.content.ClipboardManager::class.java)
                ?.setPrimaryClip(android.content.ClipData.newPlainText("Prime Minutes summary", studio.primeminutes.core.share.ShareKit.withNotice(studio.primeminutes.core.share.ParagraphCard.clean(p), resources.getString(R.string.card_ai_notice))))
            copySummaryHaptic.confirm()
            scope.launch { snackbarHostState.showSnackbar(resources.getString(R.string.paragraph_copied)) }
        },
        onEdit = if (!s.running) ({ vm.editSummary(true) }) else null,
        onShareCard = { cardParagraph = it },
    )
    val summaryCards: @Composable () -> Unit = {
        CompositionLocalProvider(
            studio.primeminutes.ui.LocalSpeakerRefs provides { t -> refs(t, screen = true) ?: t },
            studio.primeminutes.ui.LocalSpeakerNames provides utterances.mapNotNull { it.speaker }.toSet().associateWith { unbreakable(speakerLabel(it)) },
        ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // An English meeting summarised in Chinese: say so once, and where English answers are.
            val hints = remember { context.getSharedPreferences("ui_hints", android.content.Context.MODE_PRIVATE) }
            val bannerKey = "en_banner_" + (s.libraryDir?.name ?: s.sessionGen.toString())
            var bannerDismissed by remember(bannerKey) { mutableStateOf(hints.getBoolean(bannerKey, false)) }
            val english = remember(s.utterances) { studio.primeminutes.core.library.SpeechCheck.mostlyEnglish(s.utterances.map { it.text }) }
            if (english && s.summary != null && !bannerDismissed) Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(pal.Fill).padding(start = Spacing.md).testTag("summary-english-notice"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.summary_english_notice), style = MaterialTheme.typography.bodyMedium, color = pal.Slate200,
                    modifier = Modifier.weight(1f).padding(vertical = Spacing.md))
                IconButton(onClick = { bannerDismissed = true; hints.edit().putBoolean(bannerKey, true).apply() }) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cd_dismiss), tint = pal.Slate400)
                }
            }
            // A podcast / YouTube item still downloading: its download, and what can be done about it.
            dlEntry?.takeIf { it.download != null }?.let { e ->
                studio.primeminutes.ui.ItemDownloadCard(
                    e, dlStateNow,
                    onRetry = { studio.primeminutes.online.ImportDownloads.retry(context, e) },
                    onDelete = { vm.deleteEntries(listOf(e)); vm.leaveToStudio() },
                )
            }
            // The reading agent at work (live during recording/processing; stays after as a log).
            val effectivePhase = shownSummaryPhase(s.running, s.summary != null, s.summaryPhase)
            // Redesign: one line for the reader; 看過程 opens the full Agent panel in a sheet.
            if (showsAgentLine(s.running, s.summary != null, s.summaryPhase)) AgentStatusLine(
                running = s.running,
                onOpen = { agentSheet = true },
                phase = effectivePhase,
                partIndex = s.partIndex,
                totalParts = s.totalPartsEst,
                doneMeta = s.summaryRunMeta,
            )
            // Two panes only: in portrait the header (or its editor) below the top bar carries the title,
            // and a second card here would mean two editors for one title.
            (if (s.editingTitle) titleDraft[0] else s.title?.takeIf { it.isNotBlank() })?.takeIf { twoPane }?.let { t ->
                val useCrossfade = studio.primeminutes.ui.theme.EinkPolicy.motionAllowed(pal) && !s.editingTitle
                if (useCrossfade) {
                    androidx.compose.animation.Crossfade(
                        targetState = t,
                        animationSpec = androidx.compose.animation.core.tween(220),
                        label = "title_crossfade",
                    ) { animTitle ->
                        TitleCard(animTitle, llmDisplay, s.editingTitle,
                            onBeginEdit = { titleToEdit?.let(vm::editTitle) },
                            onSave = { vm.saveTitle(it) },
                            onCancel = { vm.editTitle(null) }, onText = { titleDraft[0] = it })
                    }
                } else {
                    TitleCard(t, llmDisplay, s.editingTitle,
                        onBeginEdit = { titleToEdit?.let(vm::editTitle) },
                        onSave = { vm.saveTitle(it) },
                        onCancel = { vm.editTitle(null) }, onText = { titleDraft[0] = it })
                }
            }
            // Copy feedback: the snackbar is easy to miss on a long transcript, so the moment the text
            // is provably in the clipboard gets a light tap (iOS pairs the same moment with haptics).
            val copyHaptic = LocalHapticFeedback.current
            if (s.summaryPhase == studio.primeminutes.core.events.SummaryPhase.FAILED && !s.running) {
                SectionCard {
                    Column(Modifier.fillMaxWidth().padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        Text(
                            stringResource(R.string.summary_failed_banner, s.status.ifBlank { "Error" }),
                            style = MaterialTheme.typography.bodyMedium,
                            color = pal.Slate200,
                        )
                        androidx.compose.material3.TextButton(onClick = { vm.reSummarize() }) {
                            Text(stringResource(R.string.summary_failed_retry), color = pal.Sky)
                        }
                    }
                }
            }
            val hasStreamingProse = s.running && (s.completedParts.isNotEmpty() || s.streamingSettledBlocks.isNotEmpty() || s.streamingTail.isNotEmpty())
            if (hasStreamingProse) {
                val resolveRefs = studio.primeminutes.ui.LocalSpeakerRefs.current
                SummaryProse(
                    completedParts = s.completedParts.map(resolveRefs),
                    settledBlocks = s.streamingSettledBlocks.map(resolveRefs),
                    activeTail = resolveRefs(s.streamingTail),
                    isStreaming = true,
                    onSeek = anchorSeek,
                    totalPartsEst = s.totalPartsEst,
                    currentPartIndex = s.partIndex,
                )
            } else {
                s.summary?.let { sm ->
                    // A long summary scrolls inside a short field under Save / Cancel, all above the keyboard.
                    if (s.editingSummary) UtteranceTextEditor(initial = sm, onSave = { vm.saveSummary(it) }, onCancel = { vm.editSummary(false) }, minLines = 4, maxLines = 5, actionsOnTop = true)
                    else SummaryProse(studio.primeminutes.ui.LocalSpeakerRefs.current(sm), anchorSeek, paragraphActions)
                }
            }
            if (stats.perSpeaker.isNotEmpty()) SectionCard {
                SpeakerStatsPanel(stats = stats, label = { sid ->
                    s.speakerNames[sid]?.name ?: stringResource(R.string.speaker_n, sid + 1)
                })
            }
            if (s.title == null && s.summary == null && !hasStreamingProse && stats.perSpeaker.isEmpty()) {
                if (s.running) {
                    Column(Modifier.fillMaxWidth().padding(top = Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        val hintId = if (s.summaryPhase == studio.primeminutes.core.events.SummaryPhase.TRANSCRIBING) {
                            R.string.summary_skeleton_asr_hint
                        } else {
                            R.string.summary_skeleton_llm_hint
                        }
                        Box(Modifier.fillMaxWidth(0.55f).height(14.dp).clip(RoundedCornerShape(4.dp)).background(pal.Slate700.copy(alpha = 0.5f)))
                        Box(Modifier.fillMaxWidth(0.92f).height(12.dp).clip(RoundedCornerShape(4.dp)).background(pal.Slate700.copy(alpha = 0.35f)))
                        Box(Modifier.fillMaxWidth(0.78f).height(12.dp).clip(RoundedCornerShape(4.dp)).background(pal.Slate700.copy(alpha = 0.35f)))
                        Spacer(Modifier.height(Spacing.xs))
                        Text(stringResource(hintId), style = MaterialTheme.typography.labelMedium, color = pal.Slate400)
                    }
                } else {
                    Text(
                        // Empty is "no speech" only once processed: the same persisted flag as the transcript tab.
                        if (utterances.isEmpty()) stringResource(when {
                            meetingEntry?.noSpeech == true -> R.string.status_no_speech
                            !speechReady -> R.string.waiting_models_hint
                            else -> R.string.transcript_empty
                        })
                        else if (!studio.primeminutes.core.models.LlmRegistry.summarizerSupported(studio.primeminutes.core.config.ConfigStore.totalMem(context)))
                            stringResource(R.string.summary_unsupported_hint, studio.primeminutes.core.models.LlmRegistry.RC2_MIN_RAM_GB)
                        else stringResource(R.string.summary_missing_hint),
                        color = pal.Slate400,
                        modifier = Modifier.padding(top = Spacing.xxl),
                    )
                }
            }
        }
        }
    }
    val overviewCards: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            summaryCards()
        }
    }

    // Blank slate → the EmptyState hero carries the primary "Add audio" CTA.
    val isEmptyState = utterances.isEmpty() && !s.running && player == null && s.downloadEntryId == null

    // --- Share (spec v2): one sheet — WHAT (session .pmin / PDF ± audio / audio), then WHERE. ---
    var shareFor by remember { mutableStateOf<SessionLibrary.Entry?>(null) }
    var sharePdf by remember { mutableStateOf<File?>(null) }
    var shareDocx by remember { mutableStateOf<File?>(null) }
    val sharePrefs = remember { context.getSharedPreferences("share", android.content.Context.MODE_PRIVATE) }
    var sharePrep by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    fun shareTitle(e: SessionLibrary.Entry) = e.title?.takeIf { it.isNotBlank() } ?: SessionLibrary.defaultTitle(context, e.createdAt)
    /** The PDF's content: the open meeting as shown (live AI notes included), any other from its file. */
    suspend fun pdfDocFor(e: SessionLibrary.Entry): studio.primeminutes.core.export.PdfExport.Doc? {
        val loc = configuration.locales[0]
        val open = s.libraryDir?.name == e.id && s.utterances.isNotEmpty()
        val utts: List<studio.primeminutes.core.events.TranscriptEvent.Utterance>
        val label: (Int) -> String
        val doc: studio.primeminutes.core.export.PdfExport.Doc
        val sumH = resources.getString(R.string.export_heading_summary)
        val txH = resources.getString(R.string.export_heading_transcript)
        val back = resources.getString(R.string.share_pdf_back)
        val notice = resources.getString(R.string.summary_ai_caution)
        if (open) {
            utts = s.utterances; label = speakerLabel
            doc = studio.primeminutes.core.export.PdfExport.Doc(utts, label, refs(s.title) ?: shareTitle(e), emptyList(), refs(s.summary), sumH, txH,
                exportActions(), back, loc, notice)
        } else {
            val c = withContext(Dispatchers.IO) { PrimeMinutesSession.peek(e.sessionFile)?.let { SessionLibrary.Content.of(it) } } ?: return null
            utts = c.utterances
            label = { sid -> c.speakerNames[sid]?.name?.takeIf { it.isNotBlank() } ?: resources.getString(R.string.speaker_n, sid + 1) }
            val known = utts.mapNotNull { it.speaker }.toSet().ifEmpty { null }
            val r: (String?) -> String? = { t -> t?.let {
                studio.primeminutes.core.reader.SpeakerRefs.resolveNeutral(
                    it,
                    named = { sid -> c.speakerNames[sid]?.name?.takeIf { n -> n.isNotBlank() } },
                    known = known,
                )
            } }
            val actH = resources.getString(R.string.export_heading_actions)
            val acts = studio.primeminutes.core.export.ExportNotes.actions(actH, c.actionItems) { r(it) ?: it }
                ?: c.notes?.let { studio.primeminutes.core.llm.MeetingNotes.parse(it) }?.actions?.takeIf { it.isNotEmpty() }
                    ?.let { l -> studio.primeminutes.core.export.ExportNotes.actions(actH, l.joinToString("\n") { "- $it" }) { r(it) ?: it } }
            doc = studio.primeminutes.core.export.PdfExport.Doc(utts, label, r(c.title ?: e.title) ?: shareTitle(e), emptyList(), r(c.summary), sumH, txH,
                acts, back, loc, notice)
        }
        val start = SessionLibrary.meetingStart(e) ?: e.createdAt
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.LONG, java.text.DateFormat.SHORT, loc).format(java.util.Date(start))
        val sec = maxOf(e.durationSec.toDouble(), utts.maxOfOrNull { it.endSec } ?: 0.0)
        val mins = maxOf(1, Math.round(sec / 60.0).toInt())
        val speakers = utts.mapNotNull { it.speaker }.distinct().map(label)
        val meta = listOf("$date · " + resources.getString(R.string.share_pdf_minutes, mins)) +
            listOfNotNull(speakers.takeIf { it.isNotEmpty() }?.let { resources.getString(R.string.share_pdf_speakers, it.joinToString(", ")) })
        return doc.copy(meta = meta)
    }
    /** The PDF and the .docx of [e], side by side in cache/share_pdf (built when the sheet opens: their sizes are shown). */
    suspend fun buildDocs(e: SessionLibrary.Entry): Pair<File?, File?> {
        val raw = pdfDocFor(e) ?: return null to null
        val script = SummaryScript.scriptFor(vm.now.config.summaryScript, context)
        val zh = when (script) {
            ChineseScript.TRADITIONAL -> "zh-TW"; ChineseScript.SIMPLIFIED -> "zh-CN"; else -> null
        }
        return withContext(Dispatchers.IO) {
            // The documents follow the Settings script, like the screens (the stored session is left as is).
            val gen = OpenCcConverter.get(context, script)
            val tr = if (script == ChineseScript.TRADITIONAL) OpenCcConverter.getTranscriptTraditional(context) else OpenCcConverter.getTranscriptSimplified(context)
            val d = studio.primeminutes.core.export.ExportScript.apply(raw, gen::convert, tr::convert)
            val dir = File(context.cacheDir, "share_pdf").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
            val pdf = runCatching {
                File(dir, PrimeMinutesSession.suggestFileName(shareTitle(e), "pdf")).also { f -> f.outputStream().use { studio.primeminutes.core.export.PdfExport.write(it, d) } }
            }.onFailure { android.util.Log.w("PrimeMinutes", "share pdf failed", it) }.getOrNull()
            val docx = runCatching {
                File(dir, PrimeMinutesSession.suggestFileName(shareTitle(e), "docx")).also { f -> f.outputStream().use { studio.primeminutes.core.export.DocxExport.write(it, d, zh) } }
            }.onFailure { android.util.Log.w("PrimeMinutes", "share docx failed", it) }.getOrNull()
            pdf to docx
        }
    }
    fun openShare(e: SessionLibrary.Entry) {
        if (s.running && s.libraryDir?.name == e.id) { vm.notify(resources.getString(R.string.session_share_failed)); return }
        sharePdf = null; shareDocx = null; shareFor = e
        if (e.sessionFile.isFile) scope.launch { val (p, w) = buildDocs(e); if (shareFor?.id == e.id) { sharePdf = p; shareDocx = w } }
    }
    /** The files of a choice, written into cache/share_out (cleared each time). */
    suspend fun prepareShare(e: SessionLibrary.Entry, what: studio.primeminutes.core.share.ShareKit.What, attach: Boolean,
                             format: studio.primeminutes.core.share.ShareKit.DocFormat): List<Pair<File, String>>? {
        val dir = File(context.cacheDir, "share_out")
        val title = shareTitle(e)
        val audioExt = e.audioFile.extension.ifEmpty { "m4a" }
        val items = studio.primeminutes.core.share.ShareKit.items(what, attach, audioExt, format)
        withContext(Dispatchers.IO) { dir.mkdirs(); dir.listFiles()?.forEach { it.delete() } }
        val out = ArrayList<Pair<File, String>>()
        for (it in items) {
            val f: File? = when (it.ext) {
                PrimeMinutesSession.SHARE_EXT -> SessionLibrary.shareMeeting(context, e, File(dir, PrimeMinutesSession.suggestFileName(title, it.ext)), vm.now.config.summaryScript)
                "pdf" -> (sharePdf?.takeIf { f -> f.isFile } ?: buildDocs(e).first)
                "docx" -> (shareDocx?.takeIf { f -> f.isFile } ?: buildDocs(e).second)
                else -> SessionLibrary.shareAudioOnly(e, File(dir, PrimeMinutesSession.suggestFileName(title, it.ext)), title)
            }
            out += (f ?: return null) to it.mime
        }
        return out
    }
    fun sendIntent(files: List<Pair<File, String>>, subject: String): Intent? {
        val uris = files.map { (f, _) -> runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f) }.getOrNull() ?: return null }
        val mime = studio.primeminutes.core.share.ShareKit.mimeOf(files.map { studio.primeminutes.core.share.ShareKit.Item(it.first.extension, it.second) })
        return (if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))).apply {
            type = mime
            putExtra(Intent.EXTRA_SUBJECT, subject)
            clipData = android.content.ClipData.newUri(context.contentResolver, subject, uris[0]).also { c -> uris.drop(1).forEach { c.addItem(android.content.ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
    fun doShare(e: SessionLibrary.Entry, what: studio.primeminutes.core.share.ShareKit.What, attach: Boolean,
                format: studio.primeminutes.core.share.ShareKit.DocFormat,
                where: studio.primeminutes.core.share.ShareKit.Where) {
        val subject = shareTitle(e)
        sharePrep = scope.launch {
            try {
                val files = prepareShare(e, what, attach, format)
                if (files.isNullOrEmpty()) { vm.notify(resources.getString(R.string.session_share_failed)); return@launch }
                shareFor = null
                run {
                        val send = sendIntent(files, subject) ?: run { vm.notify(resources.getString(R.string.session_share_failed)); return@launch }
                        when (where) {
                            studio.primeminutes.core.share.ShareKit.Where.NEARBY -> {
                                // Quick Share: Samsung's (sharelive) or Google's (Play services' Nearby Share) activity.
                                val qs = context.packageManager.queryIntentActivities(send, 0).firstOrNull { ri ->
                                    val a = ri.activityInfo
                                    a.packageName == "com.samsung.android.app.sharelive" ||
                                        (a.packageName == "com.google.android.gms" && (a.name.contains("nearby", true) || a.name.contains("sharing", true)))
                                }
                                if (qs != null) {
                                    send.setClassName(qs.activityInfo.packageName, qs.activityInfo.name)
                                    runCatching { context.startActivity(send) }.onFailure {
                                        context.startActivity(Intent.createChooser(send.setComponent(null), resources.getString(R.string.share_title)))
                                    }
                                } else {
                                    vm.notify(resources.getString(R.string.share_nearby_missing))
                                    runCatching { context.startActivity(Intent.createChooser(send, resources.getString(R.string.share_title))) }
                                }
                            }
                            studio.primeminutes.core.share.ShareKit.Where.MAIL -> {
                                send.putExtra(Intent.EXTRA_TEXT, resources.getString(R.string.share_mail_body, subject))
                                // Only mail apps (those answering SENDTO mailto:), each sent the SEND with the files attached.
                                // (A SENDTO selector on a SEND_MULTIPLE matches nothing in the chooser.)
                                val pm = context.packageManager
                                val mailPkgs = pm.queryIntentActivities(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")), 0)
                                    .map { it.activityInfo.packageName }.distinct()
                                    .filter { pkg -> pm.queryIntentActivities(Intent(send).setPackage(pkg), 0).isNotEmpty() }
                                if (mailPkgs.isEmpty()) vm.notify(resources.getString(R.string.share_mail_none))
                                else {
                                    val targeted = mailPkgs.map { Intent(send).setPackage(it) }
                                    val go = if (targeted.size == 1) targeted[0]
                                        else Intent.createChooser(targeted[0], resources.getString(R.string.share_where_mail))
                                            .putExtra(Intent.EXTRA_INITIAL_INTENTS, targeted.drop(1).toTypedArray())
                                    runCatching { context.startActivity(go) }.onFailure { vm.notify(resources.getString(R.string.share_mail_none)) }
                                }
                            }
                            else -> runCatching { context.startActivity(Intent.createChooser(send, resources.getString(R.string.share_title))) }
                        }
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { File(context.cacheDir, "share_out").listFiles()?.forEach { it.delete() } }
                throw c
            } finally { sharePrep = null }
        }
    }
    shareFor?.let { e ->
        studio.primeminutes.ui.ShareSheet(
            title = shareTitle(e),
            hasSession = e.sessionFile.isFile && e.status == SessionLibrary.Status.DONE,
            online = SessionLibrary.onlineSource(e) != null,
            sessionBytes = e.sessionFile.takeIf { it.isFile }?.length() ?: 0L,
            audioBytes = e.audioFile.takeIf { it.isFile }?.length() ?: 0L,
            pdfBytes = sharePdf?.length(),
            docxBytes = shareDocx?.length(),
            format = runCatching { studio.primeminutes.core.share.ShareKit.DocFormat.valueOf(sharePrefs.getString("doc_format", "PDF")!!) }
                .getOrDefault(studio.primeminutes.core.share.ShareKit.DocFormat.PDF),
            onFormat = { sharePrefs.edit().putString("doc_format", it.name).apply() },
            onGo = { what, attach, format, where -> doShare(e, what, attach, format, where) },
            onDismiss = { shareFor = null },
        )
    }
    // DEV: `--ez vox_share true` opens the Share sheet on the open meeting (device checks, screenshots).
    var devShareAsked by remember { mutableStateOf(false) }
    if (devExtras?.getBoolean("vox_share") == true && !devShareAsked) LaunchedEffect(s.utterances.size, s.libraryDir) {
        if (s.utterances.isEmpty() || s.libraryDir == null || s.running) return@LaunchedEffect
        delay(3_000); devShareAsked = true
        SessionLibrary.byId(context, s.libraryDir!!.name)?.let { openShare(it) }
    }
    cardParagraph?.let { p ->
        // The title as the screen shows it.
        val title = refs(s.title?.takeIf { it.isNotBlank() }) ?: meetingEntry?.let(::shareTitle).orEmpty()
        val card = remember(p, title) { studio.primeminutes.core.share.ParagraphCard.content(title, p) }
        val onScreen = MaterialTheme.typography.bodyLarge.localeList?.firstOrNull()?.toLanguageTag()
        studio.primeminutes.ui.ParagraphCardPreview(card, studio.primeminutes.core.share.ParagraphCard.locale(onScreen, configuration.locales[0]), cardStages,
            onShare = { pictures ->
                cardParagraph = null
                scope.launch {
                    val files = withContext(Dispatchers.IO) {
                        runCatching { studio.primeminutes.core.share.ParagraphCard.publish(File(context.cacheDir, "share_out"), pictures) }.getOrNull()
                    }
                    val sent = files != null && sendIntent(files.map { it to "image/png" }, title)
                        ?.let { runCatching { context.startActivity(Intent.createChooser(it, null)) }.isSuccess } == true
                    if (!sent) vm.notify(resources.getString(R.string.card_failed))
                }
            },
            onDismiss = { cardParagraph = null })
    }
    if (sharePrep != null) AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.share_preparing)) },
        text = { androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth()) },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { sharePrep?.cancel() }) { Text(stringResource(R.string.cancel)) } },
    )


    // Back inside the stack: Capture/Session → Studio (sheets keep their own handler below).
    BackHandler(
        s.screen != Screen.Studio && !s.showConfigSheet && !s.showPodcastSheet &&
            !s.showAddSourceSheet,
    ) { vm.leaveToStudio() }

    // Back during a session-wide search closes the search first: leaving the meeting while the
    // transcript is still on screen loses the bar and the results list (iOS: back stays in the
    // view). The bar's ✕ still does the same thing; this catches the hardware button and gesture.
    BackHandler(
        (s.screen == Screen.Session || s.screen == Screen.Capture) &&
            s.searchActive && !s.showConfigSheet && !s.showPodcastSheet &&
            !s.showAddSourceSheet,
    ) { closeSearch() }

    // Back while adjusting speaker segments leaves the mode, not the meeting (declared last: it wins).
    BackHandler(s.screen == Screen.Session && showSeams && !s.showConfigSheet && !s.showPodcastSheet && !s.showAddSourceSheet) { showSeams = false }

    when (s.screen) {
        Screen.Studio -> {
            // Read once in place (so the first frame is not an empty library), then off the main
            // thread on every change: list() opens one meta.json per meeting.
            var studioEntries by remember { mutableStateOf(SessionLibrary.list(context)) }
            var studioQueuedIds by remember { mutableStateOf(ProcessingQueue.ids(context).toSet()) }
            val dlChanges by studio.primeminutes.online.ImportDownloads.changes.collectAsState()
            val dlState by studio.primeminutes.online.ImportDownloads.state.collectAsState()
            LaunchedEffect(s.recentsVersion, s.queueItemId, dlChanges) {
                withContext(Dispatchers.IO) { SessionLibrary.list(context) to ProcessingQueue.ids(context).toSet() }
                    .let { (e, q) -> studioEntries = e; studioQueuedIds = q }
            }
            // Provenance upkeep once per run (channel backfill from subscriptions, artwork cache): never blocks the list.
            LaunchedEffect(Unit) {
                if (withContext(Dispatchers.IO) { studio.primeminutes.online.LibrarySources.upkeepOnce(context) }) vm.bumpRecents()
            }
            // Titles saved in the other script read in the chosen one (the file itself is untouched).
            // A title that is itself Simplified Chinese is kept as is unless the user explicitly chose 繁體中文
            // (the title of a Simplified meeting, see SummaryScriptPolicy.scriptFor).
            val listUiLang = LocalLanguageController.current.code
            val titleConv by produceState<OpenCcConverter?>(null, s.config.summaryScript) {
                value = withContext(Dispatchers.IO) {
                    runCatching { OpenCcConverter.get(context, SummaryScript.scriptFor(s.config.summaryScript, context)) }.getOrNull()
                }
            }
            val shownEntries = remember(studioEntries, titleConv, listUiLang) {
                val keepSimplified = SummaryScript.scriptFor(s.config.summaryScript, context) == ChineseScript.TRADITIONAL && listUiLang != studio.primeminutes.core.config.AppLanguage.ZH_TW
                titleConv?.let { c ->
                    studioEntries.map { e ->
                        val t = e.title
                        if (t == null || (keepSimplified && studio.primeminutes.core.reader.TranscriptLanguageDetector.detect(t) == studio.primeminutes.core.reader.TranscriptLanguage.ZH_CN)) e
                        else e.copy(title = c.convert(t))
                    }
                } ?: studioEntries
            }
            val peopleVersion by studio.primeminutes.core.people.PeopleStore.version.collectAsState()
            val peopleDoc by studio.primeminutes.core.people.PeopleStore.doc.collectAsState()
            val studioPeople by produceState(emptyList<Pair<studio.primeminutes.core.people.Person, Set<String>>>(), peopleVersion, peopleDoc, studioEntries) {
                value = withContext(Dispatchers.IO) {
                    val ids = studioEntries.map { it.id }.toSet()
                    val by = studio.primeminutes.core.people.PeopleStore.meetingsByPerson(studio.primeminutes.core.people.PeopleStore.allLinks(context))
                    peopleDoc.people.mapNotNull { p -> by[p.id]?.filter { it in ids }?.toSet()?.takeIf { it.isNotEmpty() }?.let { p to it } }
                        .sortedWith(compareByDescending<Pair<studio.primeminutes.core.people.Person, Set<String>>> { it.second.size }.thenBy { it.first.name })
                }
            }
            StudioScreen(
                entries = shownEntries,
                queuedIds = studioQueuedIds,
                processingId = s.queueItemId,
                processingLabel = s.queueLabel,
                processingFraction = s.queueFraction,
                processingPhase = s.queuePhase,
                foregroundPhase = s.summaryPhase,
                processingSummary = s.queueSummary,
                pausedPct = pausedPct(context, s.queueItemId, s.queueFraction, studioQueuedIds),
                isRecording = s.isRecording,
                recSeconds = recSeconds,
                // !deferStopped: after ⏹ Stop&save, running stays true until the deferred Complete
                // lands — that short window must not flash a "processing: saved for later" banner.
                foregroundRun = s.running && !s.watchingQueue && !s.deferStopped,
                foregroundLabel = s.title ?: s.status,
                onResumeSession = { vm.showScreen(Screen.Session) },
                // The screen's own run over a library item (a downloaded podcast / YouTube item, a Resume):
                // that row is live, and tapping it returns to the run.
                foregroundId = s.libraryDir?.name?.takeIf { s.running && !s.watchingQueue && !s.deferStopped },
                foregroundFraction = s.progress,
                downloadState = dlState,
                onOpenDownload = { e -> vm.openDownload(e) },
                onRetryDownload = { e -> studio.primeminutes.online.ImportDownloads.retry(context, e) },
                // Exclude already-queued items: they show the Queued glyph on their row.
                pendingCount = studioEntries.count {
                    it.status == SessionLibrary.Status.RECORDED && !it.corrupt && it.wavFile.exists() && it.id !in studioQueuedIds
                },
                onRecord = { requestRecord() },
                onResumeCapture = { vm.showScreen(Screen.Capture) },
                // audioFile, not sessionFile: a DONE entry whose session.m4a is missing still has its
                // raw capture — open that (→ re-transcribe) instead of a dead toast.
                onOpen = { e -> vm.openSessionUri(Uri.fromFile(e.audioFile)) },
                onOpenAt = { e, t -> pendingSeekSec = t; vm.openSessionUri(Uri.fromFile(e.audioFile)) },
                searchModelReady = searchModelReady,
                initialQuery = devQuery,
                searchRequest = studioSearch,
                onSearchRequestConsumed = { studioSearch = null },
                focusSearch = focusLibrarySearch, onFocusSearchConsumed = { focusLibrarySearch = false },
                typeQuery = devExtras?.getString("vox_type") ?: "",
                // Ask shows once its models are there (AskEngine.available).
                onAsk = if (s.config.askEnabled && askModelReady) { q, levels -> askLevels = levels; askQuestion = q.trim() } else null,
                collections = collDoc,
                onEditCollections = { edit ->
                    scope.launch { withContext(Dispatchers.IO) { studio.primeminutes.core.library.LibraryCollections.update(context, edit) } }
                },
                searchDownload = searchDownload,
                onDownloadSearchModel = { downloadSearchModel() },
                indexingIds = indexingIds,
                onWatchLive = { e -> vm.watchQueueItem(e) },
                onProcessNow = { e ->
                    if (e.sourceOnly) processDownloaded(e)
                    else withModels(onWait = { queueForWifi { listOf(e.id) } }) { vm.enqueueAndStart(listOf(e.id)) }
                },
                onResume = { e -> vm.resumeEntry(e) },
                onRemoveFromQueue = { e ->
                    scope.launch { withContext(Dispatchers.IO) { ProcessingQueue.remove(context, e.id) }; vm.bumpRecents() }
                },
                // Stop the drain: ACTION_STOP cancels the pipeline job; the current item stays
                // RECORDED and queued items remain, so "Process pending" resumes them.
                onStopProcessing = { onStop() },
                onProcessAll = {
                    val pendingIds = {
                        SessionLibrary.list(context)
                            .filter { it.status == SessionLibrary.Status.RECORDED && !it.corrupt && it.wavFile.exists() }
                            .map { it.id }
                    }
                    withModels(onWait = { queueForWifi(pendingIds) }) { vm.enqueueAndStart(pendingIds()) }
                },
                onRename = { e, n ->
                    scope.launch { withContext(Dispatchers.IO) { SessionLibrary.rename(context, e.dir, n) }; vm.bumpRecents() }
                },
                onShare = { e -> openShare(e) },
                onExportOriginal = { e -> scope.launch { exportOriginal(context, e) } },
                onDelete = { e -> vm.deleteEntries(listOf(e)) },
                onDeleteMany = vm::deleteEntries,
                onImport = { vm.showAddSourceSheet(true) },
                onSettings = { vm.showConfigSheet(true) },
                updateBanner = updateBannerSlot,
                people = studioPeople,
                onOpenChannel = { key -> subsOpenId = key; subsOpen = true },
                subscriptions = remember(subscriptions) {
                    subscriptions.map {
                        studio.primeminutes.core.library.LibraryCollections.SubscribedChannel(
                            id = it.id,
                            title = it.title,
                            feedUrl = it.feedUrl,
                            artworkUrl = it.artworkUrl.ifBlank { null },
                            addedAtMs = (it.addedAt.takeIf { t -> t > 0 } ?: it.lastChecked) * 1000L,
                            episodeCount = it.episodes.size,
                        )
                    }
                },
                onOpenShows = { gateOnline { subsOpenId = null; subsOpen = true } },
            )
        }
        Screen.Capture -> {
            var agentOpen by remember { mutableStateOf(false) }
            CaptureScreen(
            isRecording = s.isRecording,
            recSeconds = recSeconds,
            micLevel = s.micLevel,
            utterances = utterances,
            stable = s.liveStable,
            agent = agent,
            notice = s.status.takeIf { it != stringResource(R.string.status_recording) },
            onNextTalk = { vm.nextTalk() },
            onStop = { vm.stop() },
            onBack = { vm.showScreen(Screen.Studio) },
            summaryPhase = s.summaryPhase,
            partIndex = s.partIndex,
            readerDeferred = s.summaryRunMeta?.readerDeferred == true,
            onOpenAgent = { agentOpen = true },
            )
            // The full Agent panel over the recording, as on iOS (the recording keeps running beneath).
            if (agentOpen) androidx.compose.material3.ModalBottomSheet(
                onDismissRequest = { agentOpen = false },
                containerColor = pal.PanelSurface,
            ) {
                CompositionLocalProvider(
                    studio.primeminutes.ui.LocalSpeakerRefs provides { t -> refs(t, screen = true) ?: t },
                ) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                        studio.primeminutes.ui.AgentPanel(agent)
                    }
                }
            }
        }
        Screen.Session -> {
    deleteAsk?.let { e ->
        studio.primeminutes.ui.DeleteMeetingDialog(
            e.title ?: SessionLibrary.defaultTitle(context, e.createdAt),
            onConfirm = { deleteAsk = null; vm.deleteEntries(listOf(e)); vm.leaveToStudio() },
            onDismiss = { deleteAsk = null },
        )
    }
    if (agentSheet) androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = { agentSheet = false },
        containerColor = pal.PanelSurface,
    ) {
        CompositionLocalProvider(studio.primeminutes.ui.LocalSpeakerRefs provides { t -> refs(t, screen = true) ?: t }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                studio.primeminutes.ui.AgentPanel(
                    agent = if (s.watchingQueue) queueAgent else agent,
                    onSeek = if (s.audioUri != null) ({ ms -> agentSheet = false; seekAndPlay(ms) }) else null,
                    phase = shownSummaryPhase(s.running, s.summary != null, s.summaryPhase),
                    partIndex = s.partIndex,
                    totalParts = s.totalPartsEst,
                    runMeta = s.summaryRunMeta,
                )
                // Which engines produced the transcript (not on the transcript itself: provenance, not reading).
                if (utterances.isNotEmpty()) TranscriptPipelineNote(asr = asrDisplay, diarization = diarizationDisplay)
            }
        }
    }
    // Pinned: Back, the title and the ⋯ menu stay reachable, and the title never slides under the status bar.
    Scaffold(
        modifier = Modifier.fillMaxSize().background(pal.Slate900Grad),
        containerColor = Color.Transparent,
        topBar = {
            // No generated title yet (just recorded / still processing): show the entry's provisional
            // name, as the library row does, rather than the app name.
            val entryTitle = remember(s.libraryDir, s.recentsVersion) {
                s.libraryDir?.let { d -> SessionLibrary.byId(context, d.name) }?.let { it.title ?: SessionLibrary.defaultTitle(context, it.createdAt) }
            }
            val resumableEntry = remember(s.libraryDir, s.recentsVersion, s.running) {
                s.libraryDir?.let { d -> SessionLibrary.byId(context, d.name) }
                    ?.takeIf { SessionLibrary.hasProgress(it) }
            }
            SessionTopBar(
                cover = null,   // no per-session art (the generated identicon was removed)
                // The title lives in the top bar on every tab (tap it to edit); the two-pane overview
                // carries its own title card, so the bar stays blank there.
                title = if (twoPane && (!s.title.isNullOrBlank() || s.editingTitle)) "" else refs(s.title?.takeIf { it.isNotBlank() }, screen = true) ?: entryTitle,
                onTitleClick = if (!twoPane && titleToEdit != null) ({ sessTab = 0; vm.editTitle(titleToEdit ?: s.title) }) else null,
                // The body already says there is no speech.
                status = if (s.status == stringResource(R.string.status_no_speech)) "" else s.status,
                running = s.running,
                progress = s.progress,
                summaryPhase = shownSummaryPhase(s.running, s.summary != null, s.summaryPhase),
                partIndex = s.partIndex,
                totalPartsEst = s.totalPartsEst,
                engineFlavor = s.summaryRunMeta?.engineFlavor ?: studio.primeminutes.core.events.SummaryEngineFlavor.PRIME6,
                transcriptAvailable = utterances.isNotEmpty(),
                statusIsError = s.statusIsError,
                // Same contract as the system BackHandler: leaving a watched queue item also releases
                // the borrowed running flag, or Studio paints a stuck phantom banner.
                onBack = { vm.leaveToStudio() },
                onStop = { vm.stop() },
                canUndo = studio.primeminutes.session.SessionReducer.canUndoEdit(s),
                canRedo = studio.primeminutes.session.SessionReducer.canRedoEdit(s),
                onUndo = { vm.undoEdit() }, onRedo = { vm.redoEdit() },
                showNextTalk = s.running && s.recordingRun && !s.isRecording,
                onNextTalk = { vm.nextTalk() },
                canExport = utterances.isNotEmpty() && !s.running,
                // All re-run actions are disabled while a run is in flight. Re-transcribe only needs
                // the audio source, NOT a completed transcript (a stopped first transcription must be
                // retryable).
                canReTranscribe = !s.running && s.audioUri != null,
                onReTranscribe = { vm.askRerun(studio.primeminutes.session.RerunAsk.RETRANSCRIBE) },
                // Nothing was said: no AI notes to write (the reader never runs on a silent meeting).
                adjustingSpeakers = showSeams,
                onAdjustSpeakers = if (canAdjustSpeakers) ({ showSeams = !showSeams; if (showSeams) sessTab = 2 }) else null,
                canReSummarize = summarizes && s.transcriptReady && !s.running &&
                    remember(s.utterances) { studio.primeminutes.core.library.SpeechCheck.hasSpeech(s.utterances.map { it.text }) },
                onReSummarize = { vm.askRerun(studio.primeminutes.session.RerunAsk.RESUMMARIZE) },
                canResume = !s.running && resumableEntry != null,
                onResume = { resumableEntry?.let { vm.resumeEntry(it) } },
                onSearch = {
                    sessTab = 2
                    val on = !vm.now.searchActive
                    vm.setSearch(on, if (on) vm.now.searchQuery else "")
                },
                onSettings = { vm.showConfigSheet(true) },
                // No pre-decode here; the picker callback hands the build+write to the service.
                onAskMeeting = if (askMeetingAvailable) ({ askMeeting = "" }) else null,
                onShare = s.libraryDir?.takeIf { !s.running }?.let { d -> { SessionLibrary.byId(context, d.name)?.let { openShare(it) } ?: vm.notify(resources.getString(R.string.session_share_failed)) } },
                scrollBehavior = null,
                // Redesign: the title sits in the content header (portrait); ⋯ gains rename, copy/edit summary, delete.
                showTitle = twoPane,
                onReplace = if (canReplace) ({ replaceFrom = "" }) else null,
                onRename = if (titleToEdit != null) ({ vm.editTitle(titleToEdit ?: s.title) }) else null,
                onCopySummary = if (s.summary != null && !s.editingSummary) ({ copySummary() }) else null,
                onEditSummary = if (s.summary != null && !s.running && !s.editingSummary) ({ sessTab = 0; vm.editSummary(true) }) else null,
                onDelete = meetingEntry?.takeIf { !s.running }?.let { e -> { deleteAsk = e } },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            // Docked "now playing" bar — like a music player, the controls stay pinned at the
            // bottom while the transcript scrolls above.
            if (player != null) {
                fun doSeek(ms: Int) {
                    lastUserScrollNanos = 0L   // an explicit jump: the highlight is followed again at once
                    positionMs = ms.coerceIn(0, durationMs)
                    resumeOrRecover(positionMs)
                }
                // Redesign: a flat bar with a hairline on top — compact (play, speaker-lane scrubber, time,
                // speed) and expandable to the full controls (±5 s, volume).
                LaunchedEffect(playbackSpeed, isPlaying, player) {
                    // setPlaybackParams starts a paused MediaPlayer: only applied while it plays.
                    if (isPlaying) player?.let { p -> runCatching { p.playbackParams = p.playbackParams.setSpeed(playbackSpeed) } }
                }
                Surface(
                    color = pal.Slate800, tonalElevation = 0.dp, shadowElevation = 0.dp,
                    modifier = Modifier.onGloballyPositioned { playerBarPx = it.size.height },
                ) {
                    Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
                        androidx.compose.material3.HorizontalDivider(color = pal.Hairline)
                        Column(
                            (if (twoPane) Modifier else Modifier.readingColumn()).fillMaxWidth().padding(horizontal = Spacing.lg),
                        ) {
                            val playPause = {
                                val p = player
                                if (p != null) {
                                    if (isPlaying) { runCatching { p.pause() }; isPlaying = false; buffering = false }
                                    else resumeOrRecover(null)
                                }
                            }
                            if (playerExpanded) PlayerBar(
                                utterances = utterances,
                                positionMs = positionMs,
                                durationMs = durationMs,
                                dragMs = dragMs,
                                isPlaying = isPlaying,
                                volume = volume,
                                muted = muted,
                                activeIndex = activeIndex,
                                onPlayPause = playPause,
                                onSeekTo = { doSeek(it) },
                                onDragChange = { dragMs = it },
                                onSkip = { delta -> doSeek((dragMs ?: positionMs) + delta) },
                                onVolume = { v -> volume = v; muted = v == 0f; player?.setVolume(v, v) },
                                onToggleMute = {
                                    muted = !muted
                                    val v = if (muted) 0f else volume.coerceAtLeast(0.05f).also { volume = it }
                                    player?.setVolume(v, v)
                                },
                                compact = landscape,
                                buffering = buffering,
                                speakers = speakerIds.map { it to speakerLabel(it) },
                                // A speaker merged away while focused must not leave every line dimmed.
                                focusSpeaker = focusSpeaker?.takeIf { it in speakerIds },
                                onFocusSpeaker = { focusSpeaker = it },
                                skipSilence = skipSilence,
                                onSkipSilence = { on ->
                                    skipSilence = on
                                    uiHints.edit().putBoolean("skip_silence", on).apply()
                                },
                                speed = playbackSpeed,
                                onSpeed = { playbackSpeed = nextSpeed(playbackSpeed) },
                                onCollapse = {
                                    playerExpanded = false
                                    focusSpeaker = null   // its chips are gone with the bar
                                },
                            )
                            else CompactPlayer(
                                utterances = utterances, positionMs = positionMs, durationMs = durationMs, dragMs = dragMs,
                                isPlaying = isPlaying, buffering = buffering, activeIndex = activeIndex,
                                speed = playbackSpeed,
                                onSpeed = { playbackSpeed = nextSpeed(playbackSpeed) },
                                expanded = playerExpanded, onExpand = {
                                    playerExpanded = !playerExpanded
                                    if (!playerExpanded) focusSpeaker = null   // its chips are gone with the bar
                                },
                                onPlayPause = playPause, onSeekTo = { doSeek(it) }, onDragChange = { dragMs = it },
                                focusSpeaker = focusSpeaker?.takeIf { it in speakerIds },
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            Modifier
                .padding(innerPadding)
                .fillMaxSize()
                // One reading column, at most 720 dp; the two panes use the whole window.
                .then(if (twoPane) Modifier else Modifier.readingColumn())
                .padding(horizontal = Spacing.lg),
        ) {
            Spacer(Modifier.height(2.dp))
            updateBannerSlot()
            if (showSeams && canAdjustSpeakers) studio.primeminutes.ui.AdjustSpeakersBar(onDone = { showSeams = false })
            // Add audio / Stop / Re-run live in the top bar (top = functions, middle = text,
            // bottom = player), so the content area is just the empty state or the transcript.

            if (isEmptyState) {
                EmptyState(
                    onAddSource = { vm.showAddSourceSheet(true) },
                    modifier = Modifier.weight(1f),
                )
            } else if (s.downloadEntryId != null && utterances.isEmpty() && !s.running) {
                // A podcast / YouTube item not downloaded yet: its download card alone (no tabs, nothing to read yet).
                Spacer(Modifier.height(Spacing.sm))
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) { summaryCards() }
            } else if (twoPane) {
                // Landscape: two panes — the overview on the left scrolls independently of the
                // transcript on the right.
                Spacer(Modifier.height(Spacing.sm))
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Column(
                        Modifier
                            .weight(0.40f)
                            .fillMaxHeight()
                            .citeDismissOnTap(citeTarget >= 0) { closeCite() }
                            .verticalScroll(overviewScroll),
                    ) {
                        if (askMeetingAvailable) AskEntry { askMeeting = "" }
                        overviewCards()
                        Spacer(Modifier.height(Spacing.sm))
                    }
                    Spacer(Modifier.width(Spacing.md))
                    Column(Modifier.weight(0.60f).fillMaxHeight()) {
                        if (s.searchActive) TranscriptSearchBar(
                            query = s.searchQuery, onQuery = { vm.setSearchQuery(it) },
                            matchCount = searchMatches.size, matchPos = matchPos,
                            onPrev = { searchPrev() }, onNext = { searchNext() }, onClose = { closeSearch() },
                            semanticAvailable = semanticAvailable, semantic = semanticSearch,
                            onSemantic = { semanticSearch = !semanticSearch }, indexing = semanticIndexing,
                            resultsOpen = resultsOpen && (meetingResults.isNotEmpty() || semanticIndexing), onToggleResults = { resultsOpen = !resultsOpen },
                            onAsk = if (askMeetingAvailable) ({ askMeeting = s.searchQuery.trim() }) else null,
                            onReplace = if (canReplace) ({ replaceFrom = s.searchQuery.trim() }) else null,
                        )
                        if (s.searchActive && resultsOpen && (meetingResults.isNotEmpty() || semanticIndexing)) studio.primeminutes.ui.MeetingSearchResults(
                            meetingResults, s.searchQuery, speakerName = { speakerLabel(it) }, onPick = { pickResult(it) },
                            onAsk = if (askMeetingAvailable) ({ askMeeting = s.searchQuery.trim() }) else null,
                            indexing = semanticIndexing,
                        )
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            content = transcriptItems,
                        )
                    }
                }
            } else {
                // Portrait: Summary · Transcript tabs — each job gets a shallow room
                // instead of one long scroll (Prime Minutes 2.0).
                // Redesign: the header (title, meta, speaker chips) over the segmented 摘要 / 筆記 n / 逐字稿.
                val editedTitle = if (s.editingTitle) titleDraft[0] else null
                if (editedTitle != null) TitleCard(editedTitle, llmDisplay, true,
                    onBeginEdit = {}, onSave = { vm.saveTitle(it) }, onCancel = { vm.editTitle(null) },
                    onText = { titleDraft[0] = it })
                else MeetingHeader(
                    title = refs(s.title?.takeIf { it.isNotBlank() }, screen = true) ?: meetingEntry?.let { it.title ?: SessionLibrary.defaultTitle(context, it.createdAt) } ?: "",
                    meta = listOfNotNull(
                        meetingEntry?.let { java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM, configuration.locales[0]).format(java.util.Date(SessionLibrary.meetingStart(it) ?: it.createdAt)) },
                        (durationMs.takeIf { it > 0 } ?: meetingEntry?.durationSec?.times(1000))?.takeIf { it > 0 }?.let { fmtMs(it) },
                    ).joinToString(" · "),
                    speakers = speakerIds.map { it to speakerLabel(it) },
                    onTitleClick = if (titleToEdit != null) ({ vm.editTitle(titleToEdit ?: s.title) }) else null,
                    onNameSpeakers = speakerIds.takeIf { ids -> !s.running && ids.isNotEmpty() && ids.all { s.speakerNames[it] == null } }
                        ?.let { ids -> { vm.beginSpeakerEdit(ids.first(), -1) } },
                )
                if (askMeetingAvailable) AskEntry { askMeeting = "" }
                studio.primeminutes.ui.SessionSegmented(
                    // Two tabs (summary, transcript); sessTab keeps its old values (0, 2).
                    selected = if (sessTab == 0) 0 else 1,
                    labels = listOf(
                        stringResource(R.string.tab_summary),
                        stringResource(R.string.tab_transcript),
                    ),
                    onSelect = { sessTab = if (it == 0) 0 else 2; scope.launch { pagerState.animateScrollToPage(it) } },
                )
                Spacer(Modifier.height(Spacing.sm))
                // The tabs also swipe. The audio scrubber lives in the bottom bar, outside the pager,
                // so dragging it can never change the tab.
                val tabPage = if (sessTab == 0) 0 else 1
                LaunchedEffect(tabPage) { if (pagerState.targetPage != tabPage) pagerState.scrollToPage(tabPage) }
                LaunchedEffect(pagerState) {
                    snapshotFlow { pagerState.settledPage }.drop(1).collect { sessTab = if (it == 0) 0 else 2 }
                }
                androidx.compose.foundation.pager.HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.weight(1f).fillMaxWidth().testTag("session-pager"),
                    // Leaving a page disposes it: not while something on it is being typed.
                    userScrollEnabled = !s.editingSummary && !s.editingActions && s.editingIndex < 0 && s.editingSpeakerId == null,
                ) { page ->
                    if (page == 0) Column(
                        Modifier.fillMaxSize().citeDismissOnTap(citeTarget >= 0) { closeCite() }.verticalScroll(overviewScroll),
                    ) { summaryCards(); Spacer(Modifier.height(Spacing.sm)) }
                    else Column(Modifier.fillMaxSize()) {
                        if (s.searchActive) TranscriptSearchBar(
                            query = s.searchQuery, onQuery = { vm.setSearchQuery(it) },
                            matchCount = searchMatches.size, matchPos = matchPos,
                            onPrev = { searchPrev() }, onNext = { searchNext() }, onClose = { closeSearch() },
                            semanticAvailable = semanticAvailable, semantic = semanticSearch,
                            onSemantic = { semanticSearch = !semanticSearch }, indexing = semanticIndexing,
                            resultsOpen = resultsOpen && (meetingResults.isNotEmpty() || semanticIndexing), onToggleResults = { resultsOpen = !resultsOpen },
                            onAsk = if (askMeetingAvailable) ({ askMeeting = s.searchQuery.trim() }) else null,
                            onReplace = if (canReplace) ({ replaceFrom = s.searchQuery.trim() }) else null,
                        )
                        if (s.searchActive && resultsOpen && (meetingResults.isNotEmpty() || semanticIndexing)) studio.primeminutes.ui.MeetingSearchResults(
                            meetingResults, s.searchQuery, speakerName = { speakerLabel(it) }, onPick = { pickResult(it) },
                            onAsk = if (askMeetingAvailable) ({ askMeeting = s.searchQuery.trim() }) else null,
                            indexing = semanticIndexing,
                        )
                        // A silent meeting and a not-yet-transcribed one are different states: the
                        // entry's persisted no-speech flag (SpeechCheck at save, like iOS) tells
                        // them apart once the transcript is in. While it loads, say nothing.
                        val silent = meetingEntry?.noSpeech == true
                        // A silent meeting named after it says so already: one message, the title.
                        val titleSaysSilent = silent && meetingEntry?.title?.trim() in studio.primeminutes.core.library.SpeechCheck.LEGACY_TITLES
                        if (utterances.isEmpty() && !s.running && !s.opening && s.transcriptReady && !titleSaysSilent) {
                            Column(modifier = Modifier.padding(top = Spacing.xxl)) {
                                Text(
                                    stringResource(if (silent) R.string.status_no_speech else R.string.transcript_empty_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = pal.Slate200,
                                )
                                if (!silent) Text(
                                    stringResource(R.string.transcript_empty),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = pal.Slate400,
                                )
                            }
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                transcriptItems(this)
                            }
                            // 目前播放: the playing line scrolled out of view → one tap brings it back.
                            val playingOffscreen by remember { derivedStateOf {
                                val vis = listState.layoutInfo.visibleItemsInfo
                                val target = headerCount + activeIndex
                                activeIndex >= 0 && vis.isNotEmpty() && (target < vis.first().index || target > vis.last().index)
                            } }
                            if (player != null && activeIndex >= 0 && playingOffscreen) NowPlayingJump(
                                onClick = {
                                    lastUserScrollNanos = 0L
                                    scope.launch { runCatching { listState.animateScrollToItem(headerCount + activeIndex, scrollOffset = -200) } }
                                },
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = Spacing.md),
                            )
                        }
                    }
                }
            }
            // The citation preview, docked between the content and the player (never over it).
            if (citeTarget >= 0 && !isEmptyState && citeWindow.first in utterances.indices) {
                val winPx = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.height
                CitePreviewPanel(
                    utterances = utterances, window = citeWindow,
                    highlighted = if (s.audioUri != null && activeIndex in citeWindow) activeIndex else citeTarget,
                    speakerLabel = speakerLabel,
                    maxHeight = with(LocalDensity.current) { (winPx * 0.3f).toDp() },
                    onSeek = { sec -> if (s.audioUri != null) seekAndPlay((sec * 1000).toInt()) },
                    onOpenTranscript = { openCiteInTranscript() },
                    onClose = { closeCite() },
                )
            }
        }
    }
        }
    }   // end when(screen)

    // A status line is a string made when its event happened; after a language switch an idle one
    // would stay in the old language, so it is rebuilt (or dropped) instead. Runs and errors keep theirs.
    val uiLangCode = LocalLanguageController.current.code
    LaunchedEffect(uiLangCode) { vm.languageChanged() }
    // A hand-edited transcript makes its summary/action-items children stale → offer a one-tap re-summarize (once per
    // edit episode; the flag stays set while the snackbar shows so further edits don't stack it).
    LaunchedEffect(s.transcriptDirty) {
        // Only on the Session screen: this snackbar carries a Re-summarize action.
        if (s.transcriptDirty && (!s.summary.isNullOrBlank() || s.actionItems != null) && !s.running && s.screen == Screen.Session) {
            val res = snackbarHostState.showSnackbar(
                message = resources.getString(R.string.transcript_changed_resummarize),
                actionLabel = resources.getString(R.string.re_summarize),
                duration = SnackbarDuration.Long,
            )
            vm.clearTranscriptDirty()
            if (res == SnackbarResult.ActionPerformed) vm.askRerun(studio.primeminutes.session.RerunAsk.REGENERATE_STALE)
        }
    }
    // A session saved in the other script (or by an older build) reads in the chosen one as soon as
    // it is opened. A no-op, and no rewrite of the file, when it already matches.
    // A Simplified-Chinese session stays Simplified unless the user explicitly chose 繁體中文 (SummaryScriptPolicy.scriptFor).
    LaunchedEffect(s.sessionGen) {
        if (s.utterances.isNotEmpty() && !s.running) {
            val configured = SummaryScript.scriptFor(s.config.summaryScript, context)
            val script = withContext(Dispatchers.Default) {
                studio.primeminutes.core.reader.SummaryScriptPolicy.scriptFor(
                    configured, uiLangCode,
                    studio.primeminutes.core.reader.TranscriptLanguageDetector.detect(s.utterances.map { it.text }),
                )
            }
            vm.applyChineseScript(script)
        }
    }
    // When Settings closes after a change that needs the LLM (and a summary exists), offer a one-tap
    // re-summarize. Keyed on `screen` too: a flag raised while in Studio surfaces when the session
    // is next opened.
    LaunchedEffect(s.showConfigSheet, s.screen, s.running) {
        if (!s.showConfigSheet && s.transcriptStale && !s.running && s.screen == Screen.Session) {
            vm.clearTranscriptStale()
            // Informational only — deliberately NO action button: re-transcribing discards the
            // summary, hand edits and speaker names; the user takes that step through the ⋮ menu.
            snackbarHostState.showSnackbar(
                message = resources.getString(R.string.asr_language_changed),
                duration = SnackbarDuration.Long,
            )
        }
        if (!s.showConfigSheet && s.summaryStale && !s.summary.isNullOrBlank() && !s.running && s.screen == Screen.Session) {
            vm.clearSummaryStale()
            val res = snackbarHostState.showSnackbar(
                message = resources.getString(R.string.summary_settings_changed),
                actionLabel = resources.getString(R.string.re_summarize),
                duration = SnackbarDuration.Long,
            )
            if (res == SnackbarResult.ActionPerformed) vm.askRerun(studio.primeminutes.session.RerunAsk.REGENERATE_STALE)   // re-titles + re-extracts too
        }
    }
    // A re-run would replace what the user typed: ask first (the summary's Undo snackbar still follows).
    s.confirmRerun?.let { k ->
        val retx = k == studio.primeminutes.session.RerunAsk.RETRANSCRIBE
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { vm.answerRerun(false) },
            title = { Text(stringResource(if (retx) R.string.confirm_retranscribe_title else R.string.confirm_resummarize_title)) },
            text = { Text(stringResource(if (retx) R.string.confirm_retranscribe_body else R.string.confirm_resummarize_body)) },
            confirmButton = { TextButton(onClick = { vm.answerRerun(true) }, modifier = Modifier.testTag("rerun-confirm")) {
                Text(stringResource(if (retx) R.string.re_transcribe else R.string.re_summarize)) } },
            dismissButton = { TextButton(onClick = { vm.answerRerun(false) }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (s.showConfigSheet) {
        ConfigSheet(
            config = s.config,
            enabled = !s.running,
            onChange = { newCfg -> vm.configChanged(newCfg) },
            onDismiss = { vm.showConfigSheet(false) },
            // Manual "Check for updates" found a newer release → surface the banner, close settings.
            onUpdateFound = { info -> updateInfo = info; updateDismissed = false; vm.showConfigSheet(false) },
            onOpenPeople = { vm.showConfigSheet(false); peopleFromSettings = true; peopleOpen = true },
        )
    }
    studio.primeminutes.ui.VoiceOutlierPrompt()
    // People, Ask and the channel page read in the Settings script (display only; nothing stored changes).
    val screenScript = studio.primeminutes.ui.rememberScreenScript(s.config.summaryScript)
    if (peopleOpen) androidx.compose.runtime.CompositionLocalProvider(studio.primeminutes.ui.LocalScreenScript provides screenScript) {
        studio.primeminutes.ui.PeopleScreen(
            onClose = {
                peopleOpen = false; peopleOpenId = null
                if (peopleFromSettings) { peopleFromSettings = false; vm.showConfigSheet(true) }
            },
            initialPersonId = peopleOpenId,
            onOpenMeeting = { e, t -> peopleOpen = false; peopleOpenId = null; peopleFromSettings = false; pendingSeekSec = t; vm.openSessionUri(Uri.fromFile(e.audioFile)) },
            voiceHeader = { studio.primeminutes.ui.VoiceSettingsCard() },
            voiceOfPerson = { p -> studio.primeminutes.ui.PersonVoiceRow(p) },
        )
    }
    // Podcast/YouTube items: their row and their screen show the download (no floating card any more).
    // A finished download is processed as soon as nothing else runs (one job at a time); a failure is said
    // once here, and stays on the item.
    val dlReady by studio.primeminutes.online.ImportDownloads.ready.collectAsState()
    val runJobs by RunRegistry.jobs.collectAsState()
    LaunchedEffect(dlReady, runJobs.busy, s.isRecording) {
        val id = dlReady.firstOrNull() ?: return@LaunchedEffect
        if (runJobs.busy || s.isRecording) return@LaunchedEffect
        val e = withContext(Dispatchers.IO) { SessionLibrary.byId(context, id) }
        // Consumed only after the last suspension: it changes this effect's key, which cancels it.
        studio.primeminutes.online.ImportDownloads.consumeReady(id)
        if (e != null && e.sourceOnly) withModels(onWait = { queueForWifi { listOf(e.id) } }) { vm.processDownloaded(e) }
    }
    val dlFailure by studio.primeminutes.online.ImportDownloads.failure.collectAsState()
    LaunchedEffect(dlFailure) {
        dlFailure?.let { vm.notify(resources.getString(R.string.dl_failed_reason, it)); studio.primeminutes.online.ImportDownloads.consumeFailure() }
    }
    if (s.showPodcastSheet) androidx.compose.runtime.CompositionLocalProvider(studio.primeminutes.ui.LocalScreenScript provides screenScript) {
        PodcastSheet(onDismiss = { vm.showPodcastSheet(false) }, onOpenShow = { subsOpenId = it; subsOpen = true })
    }
    replaceFrom?.let { from ->
        if (!canReplace) { replaceFrom = null; return@let }
        val sources = remember(s.utterances, s.title, s.summary, s.actionItems) { studio.primeminutes.session.SessionReducer.replaceSources(s) }
        studio.primeminutes.ui.FindReplaceSheet(
            initialFind = from, initialReplacement = devExtras?.getString("vox_replace_with") ?: "",
            sources = sources, utterances = s.utterances, speakerName = speakerLabel, refs = { refs(it, screen = true) ?: it }, script = screenScript,
            onApply = { ms, to -> replaceFrom = null; vm.replaceAll(sources, ms, to) },
            onDismiss = { replaceFrom = null },
        )
    }
    boundarySeam?.let { seamIdx ->
        val us = s.utterances
        if (seamIdx !in 1 until us.size) { boundarySeam = null; return@let }
        val a = us[seamIdx - 1]; val b = us[seamIdx]
        val sm = remember(a, b) { studio.primeminutes.data.BoundaryEdits.seam(a, b) }
        val nm = { sid: Int? -> sid?.let { s.speakerNames[it]?.name ?: resources.getString(R.string.speaker_n, it + 1) } ?: "" }
        val col = { sid: Int? -> Color(speakerColorOn(sid ?: 0, pal.isDark)) }
        studio.primeminutes.ui.BoundaryEditorSheet(
            tokens = sm.tokens, starts = sm.starts, end = sm.end, initialSplit = sm.split,
            colorA = col(a.speaker), labelA = nm(a.speaker), colorB = col(b.speaker), labelB = nm(b.speaker),
            estimated = remember(a, b) { studio.primeminutes.data.BoundaryEdits.run { estimated(a) || estimated(b) } },
            canPlay = s.audioUri != null,
            onPreview = { from, to -> boundaryPreview(from, to) },
            onApply = { k, _ -> stopBoundaryPreview(); boundarySeam = null; vm.moveBoundary(seamIdx, k) },
            onDismiss = { stopBoundaryPreview(); boundarySeam = null },
        )
    }
    splitLineAt?.let { li ->
        val us = s.utterances
        if (li !in us.indices) { splitLineAt = null; return@let }
        val u = us[li]
        val toks = remember(u) { studio.primeminutes.data.BoundaryEdits.tokenize(u.text) }
        val starts = remember(u) { studio.primeminutes.data.BoundaryEdits.tokenStarts(u, toks) }
        val nm = { sid: Int -> s.speakerNames[sid]?.name ?: resources.getString(R.string.speaker_n, sid + 1) }
        val col = { sid: Int -> Color(speakerColorOn(sid, pal.isDark)) }
        // The likeliest owner of the rest first: the neighbouring lines' other speaker, then the others,
        // then a new speaker.
        val order = remember(us, li) { studio.primeminutes.data.BoundaryEdits.splitCandidates(us, li) }
        val known = us.mapNotNull { it.speaker }.toSet()
        studio.primeminutes.ui.BoundaryEditorSheet(
            tokens = toks, starts = starts, end = u.endSec, initialSplit = toks.size / 2,
            colorA = col(u.speaker ?: 0), labelA = nm(u.speaker ?: 0), colorB = col(order.first()), labelB = nm(order.first()),
            choices = order.map { studio.primeminutes.ui.SpeakerChoice(it, nm(it), col(it), isNew = it !in known) },
            estimated = remember(u) { studio.primeminutes.data.BoundaryEdits.estimated(u) },
            canPlay = s.audioUri != null,
            onPreview = { from, to -> boundaryPreview(from, to) },
            onApply = { k, spk -> stopBoundaryPreview(); splitLineAt = null; vm.splitLine(li, k, spk ?: order.first()) },
            onDismiss = { stopBoundaryPreview(); splitLineAt = null },
        )
    }
    mergeAsk?.let { (from, into) ->
        val name = { sid: Int -> s.speakerNames[sid]?.name ?: resources.getString(R.string.speaker_n, sid + 1) }
        AlertDialog(
            onDismissRequest = { mergeAsk = null },
            icon = { androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Outlined.MergeType, contentDescription = null) },
            text = { Text(stringResource(R.string.speaker_merge_confirm, name(from), name(into))) },
            confirmButton = {
                TextButton(onClick = { mergeAsk = null; vm.mergeSpeaker(from, into) }) { Text(stringResource(R.string.speaker_merge), color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { mergeAsk = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    // Naming a speaker: the people picker (docs/design/speaker-tags.md §2.1).
    s.editingSpeakerId?.let { sid ->
        val pickerSpeakers = speakerIds.map { studio.primeminutes.ui.PickerSpeaker(it, speakerLabel(it), s.speakerNames[it]?.person) }
        val me = pickerSpeakers.firstOrNull { it.id == sid } ?: studio.primeminutes.ui.PickerSpeaker(sid, speakerLabel(sid), s.speakerNames[sid]?.person)
        val voice = studio.primeminutes.ui.rememberVoiceSuggestions(s.libraryDir, sid, s.speakerNames, s.utterances)
        studio.primeminutes.ui.SpeakerNameFlow(
            speaker = me, speakers = pickerSpeakers,
            suggestions = voice.first, voiceNote = voice.second, voiceAction = voice.third,
            onPlaySample = if (s.audioUri != null) ({
                studio.primeminutes.core.people.CleanSpeech.sampleStart(s.utterances, sid)?.let { t -> boundaryPreview(t, t + 3.0, restore = true) }
            }) else null,
            onLink = { p -> vm.linkPerson(sid, p.id) },
            onNew = { n, e, edit ->
                vm.linkNewPerson(sid, n, e, if (!edit) null else ({ p ->
                    val i = p.contact?.let { studio.primeminutes.core.people.ContactsProvider.editIntent(it) }
                    try { if (i != null) context.startActivity(i) } catch (_: android.content.ActivityNotFoundException) {
                        studio.primeminutes.ui.AppSnackbar.show(context, R.string.contacts_no_app)
                    }
                }))
            },
            onOpenPerson = { p -> vm.cancelSpeakerEdit(); peopleOpenId = p.id; peopleFromSettings = false; peopleOpen = true },
            onClear = { vm.clearSpeakerName(sid) },
            onLabel = { n -> vm.labelSpeaker(sid, n) },
            onMerge = { into -> vm.cancelSpeakerEdit(); vm.mergeSpeaker(sid, into) },
            onDismiss = { vm.cancelSpeakerEdit() },
        )
    }
    // The job Ask is waiting on, for the time left it shows.
    val askJobFraction = when {
        s.queueItemId != null -> s.queueFraction
        s.running && !s.isRecording -> s.progress
        else -> null
    }?.takeIf { it > 0f }
    val askJobKey: Any? = s.queueItemId ?: s.libraryDir
    askQuestion?.let { q ->
        // Ask waits for the summarizer's download, except on a phone that has none (below Prime6 v2's RAM gate).
        if (studio.primeminutes.core.models.LlmRegistry.summarizerSupported(studio.primeminutes.core.config.ConfigStore.totalMem(context)) &&
            !ModelManager(context).let { it.llmReady(it.readerSpec(s.config.llmModelId)) }) {
            LaunchedEffect(q) {
                studio.primeminutes.ui.AppSnackbar.show(context, R.string.ask_no_model); askQuestion = null
            }
        } else androidx.compose.runtime.CompositionLocalProvider(studio.primeminutes.ui.LocalScreenScript provides screenScript) {
            studio.primeminutes.ui.AskSheet(
                question = q, entries = remember(s.recentsVersion) { SessionLibrary.list(context) },
                levels = askLevels,
                onOpenAt = { e, t -> askQuestion = null; askLevels = emptyList(); pendingSeekSec = t; vm.openSessionUri(Uri.fromFile(e.audioFile)) },
                onDismiss = { askQuestion = null; askLevels = emptyList() },
                onSearch = { words -> askQuestion = null; askLevels = emptyList(); studioSearch = words },
                jobFraction = askJobFraction,
                jobKey = askJobKey,
            )
        }
    }
    // In-meeting Ask: this meeting's excerpts only; a citation moves the transcript and player there.
    val askScope = meetingEntry
    val unsupportedAsk = askMeeting.takeIf { !summarizes }
    if (unsupportedAsk != null) LaunchedEffect(unsupportedAsk) {
        studio.primeminutes.ui.AppSnackbar.showAction(
            resources.getString(R.string.ask_unsupported_ram, studio.primeminutes.core.models.LlmRegistry.RC2_MIN_RAM_GB),
            resources.getString(R.string.ask_search_instead),
        ) { search -> if (search) vm.setSearch(true, unsupportedAsk) }
        askMeeting = null
    }
    if (summarizes && askMeeting != null && askScope != null) androidx.compose.runtime.CompositionLocalProvider(studio.primeminutes.ui.LocalScreenScript provides screenScript) {
        studio.primeminutes.ui.AskSheet(
            question = askMeeting ?: "", entries = listOf(askScope), scope = askScope,
            // This meeting, then its collection (or its source), then all: a citation elsewhere opens that meeting.
            levels = remember(askScope.id, collDoc, s.recentsVersion) {
                studio.primeminutes.core.library.LibraryCollections.askLevels(SessionLibrary.list(context), collDoc, null, null, meeting = askScope)
            },
            onOpenAt = { e, t ->
                askMeeting = null; resultsOpen = false
                if (e.id != askScope.id) { pendingSeekSec = t; vm.openSessionUri(Uri.fromFile(e.audioFile)) }
                else openCite((t * 1000).toInt())
            },
            onDismiss = { askMeeting = null },
            onSearch = { words -> askMeeting = null; sessTab = 2; vm.setSearch(true, words) },
            jobFraction = askJobFraction,
            jobKey = askJobKey,
        )
    }
    // DEV: `--es vox_ask_meeting "…"` opens the in-meeting Ask on the open meeting (device checks, screenshots).
    var devAskMeetingAsked by remember { mutableStateOf(false) }
    if (devExtras?.getString("vox_ask_meeting") != null && !devAskMeetingAsked) LaunchedEffect(s.utterances.size, askScope) {
        if (s.utterances.isEmpty() || askScope == null) return@LaunchedEffect
        studio.primeminutes.core.ask.AskEngine.devRepeat = devExtras.getInt("vox_ask_repeat")
        delay(3_000); devAskMeetingAsked = true; askMeeting = devExtras.getString("vox_ask_meeting")!!.trim()
    }
    if (s.showAddSourceSheet) {
        AddSourceSheet(
            onPickFile = {
                // One import (spec v2): audio, video, a .pmin or an older .m4a meeting — the manifest sniffing decides.
                picker.launch(arrayOf("audio/*", "video/*", PrimeMinutesSession.SHARE_MIME, "application/octet-stream"))
            },
            onRecord = { requestRecord() },
            onPodcast = { gateOnline { vm.showPodcastSheet(true) } },
            onDismiss = { vm.showAddSourceSheet(false) },
            onShows = { gateOnline { subsOpenId = null; subsOpen = true } },
        )
    }
    onlineAsk?.let { go ->
        AlertDialog(
            onDismissRequest = { onlineAsk = null },
            title = { Text(stringResource(R.string.online_notice_title)) },
            text = { Text(stringResource(R.string.online_notice_body)) },
            confirmButton = { TextButton(onClick = {
                context.getSharedPreferences("primeminutes", android.content.Context.MODE_PRIVATE).edit().putBoolean(MainActivity.ONLINE_NOTICE_KEY, true).apply()
                onlineAsk = null; go()
            }) { Text(stringResource(R.string.online_notice_ok)) } },
            dismissButton = { TextButton(onClick = { onlineAsk = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    val notifChannel by MainActivity.openChannel.collectAsState()
    LaunchedEffect(notifChannel) {
        notifChannel?.let { subsOpenId = it.ifBlank { null }; subsOpen = true; MainActivity.openChannel.value = null }
    }
    val videoLink by MainActivity.sharedVideoLink.collectAsState()
    if (videoLink) AlertDialog(
        onDismissRequest = { MainActivity.sharedVideoLink.value = false },
        title = { Text(stringResource(R.string.link_unsupported_title)) },
        text = { Text(stringResource(R.string.link_unsupported_body)) },
        confirmButton = { TextButton(onClick = { MainActivity.sharedVideoLink.value = false }) { Text(stringResource(R.string.online_notice_ok)) } },
    )
    if (subsOpen) androidx.compose.runtime.CompositionLocalProvider(studio.primeminutes.ui.LocalScreenScript provides screenScript) {
        studio.primeminutes.ui.SubscriptionsScreen(
            onClose = { subsOpen = false; subsOpenId = null },
            initialId = subsOpenId,
            onOpenEntry = { e ->
                subsOpen = false
                if (e.download != null || e.sourceOnly) vm.openDownload(e) else vm.openSessionUri(Uri.fromFile(e.audioFile))
            },
        )
    }
    // An export that lands, felt — iOS fires `Haptics.success()` on the same completion. Armed on
    // the exporting edge, so a screen that opens while an export is already running stays silent.
    val exportDoneHaptic = LocalHapticFeedback.current
    var wasExporting by remember { mutableStateOf(false) }
    LaunchedEffect(s.exporting) {
        if (s.exporting) wasExporting = true
        else if (wasExporting) { wasExporting = false; exportDoneHaptic.confirm() }
    }
    // The overlay waits for TranscriptEvent.ExportDone, which never arrives if the service is
    // killed mid-export: once nothing is exporting in the service any more and no completion has
    // landed, close it and say so.
    if (s.exporting) {
        LaunchedEffect(Unit) {
            delay(2_000)   // let the service actually start and bump the counter
            while (vm.now.exporting && RunRegistry.exportsInFlight > 0) delay(1_000)
            if (vm.now.exporting) {
                vm.setExporting(false)
                snackbarHostState.showSnackbar(
                    message = currentResources.getString(R.string.export_interrupted),
                    duration = SnackbarDuration.Long,
                )
            }
        }
        ExportingOverlay(onDismiss = { vm.setExporting(false) })
    }
    if (s.opening) OpeningOverlay()
    // No BackHandler for the sheets: AddSource/Podcast are ModalBottomSheets, which own back
    // (and its predictive-back shrink) in their own window; full-screen Settings has its own.
}

/** The visible way into the in-meeting Ask (it was only in the ⋮ menu and under a search). */
@Composable
private fun AskEntry(onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        TextButton(onClick = onClick, modifier = Modifier.testTag("session-ask")) {
            Text("💬 " + stringResource(R.string.ask_title), color = LocalPrimeMinutesPalette.current.Sky, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** The percent the queue's item had reached, kept so a paused (or killed) queue can say where it stopped. */
@Composable
private fun pausedPct(context: android.content.Context, itemId: String?, fraction: Float, queued: Set<String>): Int? {
    val prefs = remember { context.getSharedPreferences("queue_progress", android.content.Context.MODE_PRIVATE) }
    val pct = (fraction * 100).toInt()
    LaunchedEffect(itemId, pct) { if (itemId != null && pct > 0) prefs.edit().putString("id", itemId).putInt("pct", pct).apply() }
    if (itemId != null) return null
    return prefs.getInt("pct", 0).takeIf { it > 0 && prefs.getString("id", null) in queued }
}

/** An entry whose audio cannot be decoded: send its file, byte for byte, to another app. */
private suspend fun exportOriginal(context: Context, e: SessionLibrary.Entry) {
    var type: AudioContainer.Type? = null
    val out = withContext(Dispatchers.IO) {
        runCatching {
            val src = SessionLibrary.importSource(e) ?: e.wavFile
            val dir = File(context.cacheDir, "share_out").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val name = (e.title ?: e.id).replace(Regex("[^\\p{L}\\p{N}._ -]"), "_").take(60)
            val head = ByteArray(AudioContainer.HEADER)
            val n = src.inputStream().use { it.read(head) }
            type = AudioContainer.sniff(head.copyOf(n.coerceAtLeast(0)))
            src.copyTo(File(dir, AudioContainer.fileName(name, type)), overwrite = true)
        }.getOrNull()
    }
    val uri = out?.let { runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", it) }.getOrNull() }
    if (uri == null) { studio.primeminutes.ui.AppSnackbar.show(context, R.string.session_share_failed); return }
    val send = Intent(Intent.ACTION_SEND).setType(type?.mime ?: "*/*").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = android.content.ClipData.newRawUri(null, uri)
    runCatching { context.startActivity(Intent.createChooser(send, null)) }
}

private fun nextSpeed(speed: Float): Float {
    val steps = listOf(1f, 1.25f, 1.5f, 2f, 0.75f)
    return steps[(steps.indexOf(speed) + 1) % steps.size]
}
