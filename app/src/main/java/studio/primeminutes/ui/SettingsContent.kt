package studio.primeminutes.ui

import androidx.compose.material.icons.outlined.Delete
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.text.style.TextOverflow
import studio.primeminutes.ui.theme.LocalFontScaleController
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.material3.SliderDefaults
import androidx.compose.ui.unit.DpSize
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.ui.platform.testTag
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import studio.primeminutes.core.models.ModelManager
import studio.primeminutes.core.embed.EmbedHost
import studio.primeminutes.core.embed.EmbedRegistry
import studio.primeminutes.core.embed.LibraryIndexer
import androidx.compose.runtime.collectAsState
import studio.primeminutes.core.power.BackgroundReliability
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import studio.primeminutes.BuildConfig
import studio.primeminutes.R
import studio.primeminutes.core.config.AppLanguage
import studio.primeminutes.core.config.SummaryScript
import studio.primeminutes.core.config.ThemeMode
import studio.primeminutes.core.config.TranscriptionConfig
import kotlin.math.roundToInt
import studio.primeminutes.core.models.LlmRegistry
import studio.primeminutes.core.models.SizeFormat
import studio.primeminutes.core.update.UpdateChecker
import studio.primeminutes.core.update.UpdateInfo
import studio.primeminutes.ui.theme.LocalThemeController
import studio.primeminutes.ui.theme.LocalLanguageController
import studio.primeminutes.ui.theme.LocalPrimeMinutesPalette
import studio.primeminutes.ui.theme.PrimeMinutesPalette
import studio.primeminutes.ui.theme.primeMinutesSliderColors
import studio.primeminutes.ui.theme.primeMinutesSwitchColors
import studio.primeminutes.ui.theme.Spacing

/**
 * Settings: appearance, Chinese script, the live speaker delay, stored models (with the summary
 * model's download state — there is only one, so no picker), background reliability and About.
 * [readyLlm] carries which summary models are on disk. Edits report via [onChange].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsContent(
    config: TranscriptionConfig,
    readyLlm: Set<String>,
    enabled: Boolean = true,
    onChange: (TranscriptionConfig) -> Unit,
    onUpdateFound: (UpdateInfo) -> Unit = {},
    onOpenPeople: (() -> Unit)? = null,
    pageState: androidx.compose.runtime.MutableState<String?>? = null,
) {
    val pal = LocalPrimeMinutesPalette.current
    Column(Modifier.padding(Spacing.xs), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        val ctx = androidx.compose.ui.platform.LocalContext.current
        // The first-use model download in progress, with Cancel: Settings covers the library while it runs.
        val prefetch by studio.primeminutes.core.models.ModelPrefetch.status.collectAsState()
        // Redesign: the top level is one-line rows in grouped hairline blocks; a row opens its detail page.
        // The host (ConfigSheet) owns the page so its top-bar back and scroll follow it.
        val ownPage = androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
        var page by (pageState ?: ownPage)
        androidx.activity.compose.BackHandler(page != null) { page = null }
        if (page == null || page == "storage") {
            prefetch?.let { st -> studio.primeminutes.ui.components.ModelDownloadCard(st, onCancel = { studio.primeminutes.core.models.ModelPrefetch.cancel() }) }
            studio.primeminutes.ui.components.ModelDownloadError()
        }
        if (page == null) {
            val theme = LocalThemeController.current.mode
            val lang = LocalLanguageController.current.code
            val fontScale = LocalFontScaleController.current.scale
            val people by studio.primeminutes.core.people.PeopleStore.doc.collectAsState()
            RowGroup(stringResource(R.string.settings_general)) {
                NavRow(stringResource(R.string.settings_language), when (lang) {
                    AppLanguage.EN -> "English"; AppLanguage.ZH_TW -> "繁體中文"; AppLanguage.ZH_CN -> "简体中文"
                    else -> stringResource(R.string.lang_auto) }, "settings-row-language") { page = "language" }
                NavRow(stringResource(R.string.settings_appearance), stringResource(when (theme) {
                    ThemeMode.LIGHT -> R.string.theme_light; ThemeMode.DARK -> R.string.theme_dark
                    ThemeMode.EINK -> R.string.theme_eink; else -> R.string.theme_auto }) + " · ${(fontScale * 100).roundToInt()}%",
                    "settings-row-appearance") { page = "appearance" }
                if (onOpenPeople != null) NavRow(stringResource(R.string.people_title), "${people.people.size}", "settings-people", enabled, onOpenPeople)
            }
            RowGroup(stringResource(R.string.settings_ai_group)) {
                NavRow(stringResource(R.string.settings_reader_model), readerModelLabel(config.llmModelId)?.let { stringResource(it) } ?: LlmRegistry.byId(config.llmModelId).displayName, "settings-row-reader") { page = "reader" }
                NavRow(stringResource(R.string.settings_storage), "", "settings-row-storage") { page = "storage" }
                NavRow(stringResource(R.string.settings_inference), "", "settings-row-inference") { page = "inference" }
            }
            RowGroup(stringResource(R.string.settings_recording)) {
                NavRow(stringResource(R.string.settings_speaker_delay), stringResource(R.string.settings_seconds, config.speakerDelaySec), "settings-row-recording") { page = "recording" }
                val alertWords = studio.primeminutes.core.alerts.KeywordAlerts.config(ctx).collectAsState().value.words
                NavRow(stringResource(R.string.alerts_title), alertWords.joinToString(" · ").ifEmpty { stringResource(R.string.alerts_off) }, "settings-row-alerts") { page = "alerts" }
                SwitchRow(stringResource(R.string.settings_ask), config.askEnabled, enabled) { onChange(config.copy(askEnabled = it)) }
                var bgOn by remember { mutableStateOf(studio.primeminutes.online.BackgroundCheck.enabled(ctx)) }
                SwitchRow(stringResource(R.string.bg_check_title), bgOn, enabled) { bgOn = it; studio.primeminutes.online.BackgroundCheck.setEnabled(ctx, it) }
                var hwOn by remember { mutableStateOf(studio.primeminutes.core.config.ThemeStore.loadHwMonitor(ctx)) }
                SwitchRow(stringResource(R.string.settings_hw_monitor), hwOn, enabled) { hwOn = it; studio.primeminutes.core.config.ThemeStore.saveHwMonitor(ctx, it) }
            }
            RowGroup(stringResource(R.string.settings_about)) {
                NavRow(stringResource(R.string.settings_background), "", "settings-row-background") { page = "background" }
                NavRow(stringResource(R.string.settings_about), BuildConfig.VERSION_NAME, "settings-row-about") { page = "about" }
            }
        }
        // Everyday choices first (look, language, the notes model), tuning and housekeeping after.
        if (page == "appearance") Section(stringResource(R.string.settings_appearance), header = false) {
        AppearanceSelector(enabled)
        FontScaleSlider(enabled)
        var hwOn by remember { mutableStateOf(studio.primeminutes.core.config.ThemeStore.loadHwMonitor(ctx)) }
        SwitchRow(stringResource(R.string.settings_hw_monitor), hwOn, enabled) {
            hwOn = it; studio.primeminutes.core.config.ThemeStore.saveHwMonitor(ctx, it)
        }
        Text(
            stringResource(R.string.settings_hw_monitor_hint),
            style = MaterialTheme.typography.labelSmall,
            color = pal.Slate400,
        )
        }

        if (page == "language") Section(stringResource(R.string.settings_language), header = false) {
        val lang = LocalLanguageController.current
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                AppLanguage.AUTO to stringResource(R.string.lang_auto),
                AppLanguage.EN to "English",
                AppLanguage.ZH_TW to "繁體中文",
                AppLanguage.ZH_CN to "简体中文",
            ).forEach { (code, label) ->
                FilterChip(
                    selected = lang.code == code,
                    enabled = enabled,
                    onClick = {
                        lang.set(code)
                        val script = AppLanguage.scriptFor(code, SummaryScript.fromId(config.summaryScript))
                        if (script.id != config.summaryScript) onChange(config.copy(summaryScript = script.id))
                    },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = pal.Sky.copy(alpha = 0.15f),
                        selectedLabelColor = pal.Sky,
                        labelColor = pal.Slate400,
                    ),
                )
            }
        }
        Text(
            stringResource(R.string.settings_language_hint),
            style = MaterialTheme.typography.labelSmall,
            color = pal.Slate400,
            modifier = Modifier.padding(top = 2.dp),
        )
        }

        // The people directory (names shared by all meetings; voice recognition lives there too).
        if (page == "people" && onOpenPeople != null) Section(stringResource(R.string.people_title), header = false) {
            val people by studio.primeminutes.core.people.PeopleStore.doc.collectAsState()
            androidx.compose.material3.ListItem(
                headlineContent = { Text(stringResource(R.string.people_settings_open, people.people.size)) },
                supportingContent = { Text(stringResource(R.string.people_settings_desc)) },
                leadingContent = { Icon(Icons.Filled.Person, contentDescription = null) },
                trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
                colors = settingsListItemColors(),
                modifier = Modifier.bleed().fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onOpenPeople)
                    .testTag("settings-people"),
            )
        }

        if (page == "reader") Section(stringResource(R.string.settings_reader_model), header = false) {
        ReaderModelSelector(config.llmModelId, enabled) { onChange(config.copy(llmModelId = it)) }
        }

        if (page == "recording") Section(stringResource(R.string.settings_recording), header = false) {
        SliderRow(
            stringResource(R.string.settings_speaker_delay),
            config.speakerDelaySec.toFloat(),
            TranscriptionConfig.SPEAKER_DELAY_MIN.toFloat(), TranscriptionConfig.SPEAKER_DELAY_MAX.toFloat(),
            enabled,
            steps = 4,
            format = { stringResource(R.string.settings_seconds, it.roundToInt()) },
        ) { onChange(config.copy(speakerDelaySec = it.roundToInt())) }
        Text(
            stringResource(R.string.settings_speaker_delay_hint),
            style = MaterialTheme.typography.bodySmall,
            color = pal.Slate400,
        )
        AsrLatencySlider(config.asrLatencyMs, enabled) { ms ->
            onChange(config.copy(asrLatencyMs = ms, asrModelId = studio.primeminutes.core.models.AsrRegistry.byLatency(ms).modelId))
        }
        }

        // Editable while recording (not `enabled`): the recording watches the new words at once.
        if (page == "alerts") Section(stringResource(R.string.alerts_title), header = false) { KeywordAlertsPanel() }

        if (page == "inference") Section(stringResource(R.string.settings_inference), header = false) {
            InferencePanel(enabled)
            if (BuildConfig.DEBUG) AiBenchmark(enabled)   // its 60 s clip ships in debug builds only
        }

        if (page == "recording") Section(stringResource(R.string.sub_source)) {
        var bgOn by remember { mutableStateOf(studio.primeminutes.online.BackgroundCheck.enabled(ctx)) }
        SwitchRow(stringResource(R.string.bg_check_title), bgOn, enabled) {
            bgOn = it; studio.primeminutes.online.BackgroundCheck.setEnabled(ctx, it)
        }
        Text(
            stringResource(if (bgOn && !studio.primeminutes.online.BackgroundCheck.canNotify(ctx)) R.string.bg_check_no_notif else R.string.bg_check_hint),
            style = MaterialTheme.typography.bodySmall,
            color = pal.Slate400,
        )
        }

        if (page == "recording") Section(stringResource(R.string.ask_title)) {
        SwitchRow(stringResource(R.string.settings_ask), config.askEnabled, enabled) {
            onChange(config.copy(askEnabled = it))
        }
        Text(
            stringResource(R.string.settings_ask_hint),
            style = MaterialTheme.typography.bodySmall,
            color = pal.Slate400,
        )
        }

        if (page == "storage") Section(stringResource(R.string.settings_storage), header = false) {
        StoragePanel(enabled, summaryReady = LlmRegistry.byId(config.llmModelId).id in readyLlm, llmId = config.llmModelId)
        }

        if (page == "background") Section(stringResource(R.string.settings_background), header = false) {
            BackgroundReliabilityPanel(enabled)
        }

        if (page == "about") Section(stringResource(R.string.settings_about), header = false) {
            AboutContent(onUpdateFound)
        }
    }
}

/** Four-way theme picker (Auto / Light / Dark / E-ink) wired to [LocalThemeController]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceSelector(enabled: Boolean) {
    val pal = LocalPrimeMinutesPalette.current
    val theme = LocalThemeController.current
    val options = listOf(
        ThemeMode.AUTO to R.string.theme_auto,
        ThemeMode.LIGHT to R.string.theme_light,
        ThemeMode.DARK to R.string.theme_dark,
        ThemeMode.EINK to R.string.theme_eink,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (mode, labelRes) ->
            FilterChip(
                selected = theme.mode == mode,
                enabled = enabled,
                onClick = { theme.setMode(mode) },
                label = { Text(stringResource(labelRes)) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = pal.Sky.copy(alpha = 0.15f),
                    selectedLabelColor = pal.Sky,
                    labelColor = pal.Slate400,
                ),
            )
        }
    }
    // Wallpaper colours (Material You): Android 12+ only, and not offered with the e-ink palette.
    val dyn = studio.primeminutes.ui.theme.LocalDynamicColorController.current
    if (studio.primeminutes.ui.theme.dynamicColorSupported && theme.mode != ThemeMode.EINK) {
        SwitchRow(stringResource(R.string.theme_dynamic), dyn.on, enabled) { dyn.set(it) }
    }
    Text(
        stringResource(R.string.theme_eink_hint),
        style = MaterialTheme.typography.labelSmall,
        color = pal.Slate400,
        modifier = Modifier.padding(top = 2.dp),
    )
}

/** The speech recognizer's chunk (AsrRegistry): four stops from the most responsive to the most accurate. Saved on
 *  release; the chosen model downloads in the background while the installed one keeps transcribing. */
@Composable
private fun AsrLatencySlider(latencyMs: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    val stops = studio.primeminutes.core.models.AsrRegistry.LATENCIES
    var draft by remember(latencyMs) { mutableFloatStateOf(stops.indexOf(latencyMs).coerceAtLeast(0).toFloat()) }
    val hints = listOf(R.string.settings_asr_latency_fastest, R.string.settings_asr_latency_fast,
        R.string.settings_asr_latency_balanced, R.string.settings_asr_latency_accurate)
    Column(Modifier.padding(top = Spacing.sm).testTag("settings-asr-latency")) {
        SliderRow(
            stringResource(R.string.settings_asr_latency), draft, 0f, (stops.size - 1).toFloat(), enabled,
            steps = stops.size - 2,
            format = { i ->
                val k = i.roundToInt().coerceIn(0, stops.size - 1)
                stringResource(R.string.settings_asr_latency_value, "%.2f".format(stops[k] / 1000f), stringResource(hints[k]))
            },
            onChangeFinished = { stops[draft.roundToInt().coerceIn(0, stops.size - 1)].let { if (it != latencyMs) onSelect(it) } },
        ) { draft = it }
        Text(
            stringResource(R.string.settings_asr_latency_hint),
            style = MaterialTheme.typography.bodySmall,
            color = pal.Slate400,
        )
    }
}

/** App-wide text size, 85–150 % of the system font size, in 5 % steps; applies live. */
@Composable
private fun FontScaleSlider(enabled: Boolean) {
    val pal = LocalPrimeMinutesPalette.current
    val font = studio.primeminutes.ui.theme.LocalFontScaleController.current
    val min = studio.primeminutes.core.config.ThemeStore.FONT_MIN
    val max = studio.primeminutes.core.config.ThemeStore.FONT_MAX
    // Apply on release, not per drag step: every change re-lays out the whole app under the thumb.
    var draft by remember(font.scale) { mutableFloatStateOf(font.scale) }
    Column(Modifier.padding(top = Spacing.sm)) {
        SliderRow(
            stringResource(R.string.settings_font_size), draft, min, max, enabled,
            steps = ((max - min) / 0.05f).roundToInt() - 1,
            format = { "${(it * 100).roundToInt()}%" },
            onChangeFinished = { font.set((draft * 20).roundToInt() / 20f) },
        ) { draft = it }
        Text(
            stringResource(R.string.settings_font_size_hint),
            style = MaterialTheme.typography.labelSmall,
            color = pal.Slate400,
        )
    }
}

/** The AI-notes model: E2B, E4B on 8 GB phones, and the v6 one-pass Prime6 (8 GB phones, once its
 *  artifacts are published). Every model Settings lists is a chip; one the phone cannot hold, or one
 *  still waiting for its artifacts, shows disabled. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReaderModelSelector(selected: String, enabled: Boolean, onSelect: (String) -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    val context = LocalContext.current
    val totalMem = remember {
        val mi = android.app.ActivityManager.MemoryInfo()
        (context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mi)
        mi.totalMem
    }
    // A replaced model's choice shows as its successor (E4B mobile-v1 -> mobile-v2): only those are listed.
    val current = LlmRegistry.current(selected).id
    // v6: only the models this phone may pick (LlmRegistry.v6For); the v4 readers stay until the migration
    // (docs/design/prime6-migration.md) removes them.
    // §13: the v6 models replace every earlier summarizer: one chip, the model this phone's RAM gets.
    val options = LlmRegistry.pickable(totalMem)
        .mapNotNull { spec -> readerModelLabel(spec.id)?.let { spec to it } }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (spec, labelRes) ->
            val id = spec.id
            FilterChip(
                selected = current == id,
                enabled = enabled && !spec.pendingArtifacts && LlmRegistry.fitsRam(spec, totalMem),
                onClick = { onSelect(id) },
                label = { Text(stringResource(labelRes)) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = pal.Sky.copy(alpha = 0.15f),
                    selectedLabelColor = pal.Sky,
                    labelColor = pal.Slate400,
                ),
            )
        }
    }
    Text(
        // Prime6 v2 is the only summarizer, from its registry gate (RC2_MIN_RAM, an "8 GB" phone); below it, no summary at all.
        if (LlmRegistry.summarizerSupported(totalMem)) stringResource(R.string.reader_model_rc2_hint, LlmRegistry.RC2_MIN_RAM_GB)
        else stringResource(R.string.reader_model_unsupported, LlmRegistry.RC2_MIN_RAM_GB),
        style = MaterialTheme.typography.bodySmall,
        color = pal.Slate400,
    )
}

/** The chip label of a listed reader model, null for one Settings does not show. */
private fun readerModelLabel(id: String): Int? = when (id) {
    LlmRegistry.RC2_ID -> R.string.reader_model_rc2
    LlmRegistry.PRIME6_ID -> R.string.reader_model_prime6
    LlmRegistry.PRIME6_2GB_ID -> R.string.reader_model_prime6_2gb
    else -> null
}

/** Lists downloaded models with sizes and a per-item delete (re-downloads on next use). */
@Composable
private fun StoragePanel(enabled: Boolean, summaryReady: Boolean, llmId: String) {
    val pal = LocalPrimeMinutesPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var models by remember { mutableStateOf<List<ModelManager.StoredModel>>(emptyList()) }
    var version by remember { mutableIntStateOf(0) }
    LaunchedEffect(version) {
        models = withContext(Dispatchers.IO) { ModelManager(context).storedModels() }
    }
    // Not while the download runs: its card above says where it is.
    val downloading = studio.primeminutes.core.models.ModelPrefetch.status.collectAsState().value != null
    if (!summaryReady && !downloading) {
        // The one summary model is fetched on first use — say so where its size would be listed.
        val mb = SizeFormat.bytes(LlmRegistry.byId(llmId).totalBytes)
        Text(
            stringResource(R.string.storage_model_pending, mb),
            style = MaterialTheme.typography.bodySmall, color = pal.Slate400,
            modifier = Modifier.padding(bottom = Spacing.xs),
        )
    }
    SearchModelPanel(enabled, onChanged = { version++ })
    if (models.isEmpty()) {
        Text(stringResource(R.string.storage_none), style = MaterialTheme.typography.bodySmall, color = pal.Slate400)
        return
    }
    val fmt = { b: Long -> SizeFormat.bytes(b) }
    Text(
        stringResource(R.string.storage_total, fmt(models.sumOf { it.bytes })),
        style = MaterialTheme.typography.bodySmall, color = pal.Slate400,
        modifier = Modifier.padding(bottom = Spacing.xs),
    )
    // One tap used to delete a model outright — 3.3 GB to download again for the summary model.
    var confirm by remember { mutableStateOf<ModelManager.StoredModel?>(null) }
    confirm?.let { m ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirm = null },
            icon = { androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Outlined.Delete, contentDescription = null) },
            title = { Text(stringResource(R.string.storage_delete_title)) },
            text = { Text(stringResource(R.string.storage_delete_body, kindLabel(m.kind), fmt(m.bytes))) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    confirm = null
                    scope.launch { withContext(Dispatchers.IO) { m.delete() }; version++ }
                }) { Text(stringResource(R.string.action_delete), color = LocalPrimeMinutesPalette.current.WarningText) }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    models.forEach { m ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(kindLabel(m.kind), style = MaterialTheme.typography.bodyMedium, color = pal.Slate200)
                Text("${prettyModelName(m.name)} · ${fmt(m.bytes)}", style = MaterialTheme.typography.labelSmall, color = pal.Slate400)
            }
            IconButton(
                enabled = enabled,
                onClick = { confirm = m },
            ) {
                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.storage_delete), tint = pal.Slate400)
            }
        }
    }
}

/** Semantic search model: download it here, or index the meetings recorded before it arrived.
 *  The indexer itself runs in the background (never during a recording or a transcription). */
@Composable
private fun SearchModelPanel(enabled: Boolean, onChanged: () -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ready by remember { mutableStateOf(EmbedHost.ready(context)) }
    var download by remember { mutableStateOf<Float?>(null) }
    var downloadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var stale by remember { mutableIntStateOf(-1) }
    val pending by LibraryIndexer.pending.collectAsState()
    val indexing by LibraryIndexer.indexing.collectAsState()
    LaunchedEffect(ready, pending, indexing) {
        if (ready) stale = withContext(Dispatchers.IO) { LibraryIndexer.staleIds(context).size }
    }
    val spec = EmbedRegistry.byId(EmbedRegistry.DEFAULT_ID)
    if (!ready) {
        val mb = SizeFormat.bytes(spec.totalBytes)
        val dl = download
        androidx.compose.material3.TextButton(
            enabled = enabled && dl == null,
            onClick = {
                download = 0f
                downloadJob = scope.launch {
                    val r = runCatching { ModelManager(context).ensureEmbed(spec) { f -> download = f } }
                    download = null
                    ready = EmbedHost.ready(context)
                    if (r.isSuccess) { LibraryIndexer.catchUp(context); onChanged() }
                }
            },
            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        ) {
            Text(
                if (dl == null) stringResource(R.string.settings_search_model_get, mb)
                else stringResource(R.string.search_semantic_downloading, (dl * 100).toInt()),
                color = pal.Sky,
            )
        }
        if (dl != null) {
            androidx.compose.material3.LinearProgressIndicator(progress = { dl }, modifier = Modifier.fillMaxWidth())
            androidx.compose.material3.TextButton(
                onClick = { downloadJob?.cancel(); download = null },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
            ) { Text(stringResource(R.string.cancel), color = pal.Sky) }
        }
        return
    }
    val busy = pending > 0 || indexing.isNotEmpty()
    if (stale == 0 && !busy) {
        Text(stringResource(R.string.settings_index_all_done), style = MaterialTheme.typography.bodySmall, color = pal.Slate400)
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.material3.TextButton(
            enabled = enabled && !busy && stale > 0,
            onClick = { LibraryIndexer.catchUp(context) },
            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        ) { Text(stringResource(R.string.settings_index_old), color = pal.Sky) }
        Spacer(Modifier.width(Spacing.sm))
        Text(
            if (busy) stringResource(R.string.studio_indexing) + " " + stringResource(R.string.settings_index_pending, pending + indexing.size)
            else if (stale > 0) stringResource(R.string.settings_index_pending, stale) else "",
            style = MaterialTheme.typography.bodySmall, color = pal.Slate400,
        )
    }
}

/** Human-readable storage row: the raw XNNPACK compile-cache filename
 *  (`model.litertlm.xnnpack_cache_<epoch>_<bytes>`) wraps over two lines and reads
 *  as noise — show it as "<model> (compile cache)" instead. Other files keep their
 *  real names (they double as side-loading documentation). */
@Composable
private fun prettyModelName(name: String): String {
    val i = name.indexOf(".xnnpack_cache")
    if (i > 0) return stringResource(R.string.storage_compile_cache, name.substring(0, i))
    if (name == "nemo") return "X-ASR + Nemotron-3"
    // A reader model folder: its chip name, not the folder.
    when (LlmRegistry.ALL.firstOrNull { it.dirName == name }?.id) {
        LlmRegistry.RC2_ID -> return stringResource(R.string.reader_model_rc2)
        LlmRegistry.PRIME6_ID -> return stringResource(R.string.reader_model_prime6)
        LlmRegistry.PRIME6_2GB_ID -> return stringResource(R.string.reader_model_prime6_2gb)
    }
    return name.removeSuffix("-gguf")
}

@Composable
private fun kindLabel(kind: ModelManager.ModelKind): String = stringResource(
    when (kind) {
        ModelManager.ModelKind.ASR -> R.string.model_kind_asr
        ModelManager.ModelKind.LLM -> R.string.model_kind_llm
        ModelManager.ModelKind.EMBED -> R.string.model_kind_embed
        ModelManager.ModelKind.OTHER -> R.string.model_kind_other
    }
)

/**
 * Battery-optimization exemption (portable, one tap) plus — on battery-aggressive OEMs — a deep-link
 * to the auto-start / auto-freeze screen the app can't toggle itself. Polls the exemption state so it
 * updates when the user returns from the system dialog. See [BackgroundReliability].
 */
@Composable
private fun BackgroundReliabilityPanel(enabled: Boolean) {
    val pal = LocalPrimeMinutesPalette.current
    val context = LocalContext.current
    var exempt by remember { mutableStateOf(BackgroundReliability.isIgnoringBatteryOptimizations(context)) }
    // Cheap re-check while this panel is visible, so returning from the system dialog reflects here.
    LaunchedEffect(Unit) {
        while (true) {
            exempt = BackgroundReliability.isIgnoringBatteryOptimizations(context)
            delay(1500)
        }
    }
    Text(
        stringResource(R.string.bg_explainer),
        style = MaterialTheme.typography.bodySmall,
        color = pal.Slate400,
        modifier = Modifier.padding(bottom = 6.dp),
    )
    Text(
        stringResource(if (exempt) R.string.bg_battery_exempt else R.string.bg_battery_optimized),
        style = MaterialTheme.typography.bodyMedium,
        color = if (exempt) pal.Sky else pal.Slate200,
    )
    if (!exempt) {
        OutlinedButton(
            enabled = enabled,
            onClick = { BackgroundReliability.requestIgnoreBatteryOptimizations(context) },
            modifier = Modifier.padding(top = Spacing.xs),
        ) { Text(stringResource(R.string.bg_allow)) }
    }
    if (BackgroundReliability.isAggressiveOem()) {
        Text(
            stringResource(R.string.bg_oem_hint, Build.MANUFACTURER.replaceFirstChar { it.uppercase() }),
            style = MaterialTheme.typography.bodySmall,
            color = pal.Slate400,
            modifier = Modifier.padding(top = 10.dp),
        )
        OutlinedButton(
            enabled = enabled,
            onClick = { BackgroundReliability.openOemAutoStartSettings(context) },
            modifier = Modifier.padding(top = Spacing.xs),
        ) { Text(stringResource(R.string.bg_open_oem)) }
    }
}

/** Version + GPL notice + a manual update check + the open-source components + repo link. */
@Composable
private fun AboutContent(onUpdateFound: (UpdateInfo) -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var checkState by remember { mutableStateOf<String?>(null) }   // inline status next to the button
    Text(
        "Prime Minutes v${BuildConfig.VERSION_NAME}",
        style = MaterialTheme.typography.bodyMedium,
        color = pal.Slate200,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        stringResource(R.string.about_license),
        style = MaterialTheme.typography.bodySmall,
        color = pal.Slate400,
    )
    Spacer(Modifier.height(Spacing.sm))
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = {
            scope.launch {
                checkState = resources.getString(R.string.update_checking)
                runCatching { UpdateChecker.checkNow(context) }
                    .onSuccess { info ->
                        if (info != null) { checkState = null; onUpdateFound(info) }
                        else checkState = resources.getString(R.string.update_up_to_date)
                    }
                    .onFailure { e -> checkState = resources.getString(R.string.update_check_failed) + (e.userMessage(context)?.let { " — $it" } ?: "") }
            }
        }) { Text(stringResource(R.string.update_check)) }
        checkState?.let {
            Spacer(Modifier.width(10.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = pal.Slate400)
        }
    }
    var showLicenses by remember { mutableStateOf(false) }
    Spacer(Modifier.height(Spacing.sm))
    androidx.compose.material3.ListItem(
        headlineContent = { Text(stringResource(R.string.about_licenses)) },
        supportingContent = { Text(stringResource(R.string.about_licenses_desc)) },
        leadingContent = { Icon(Icons.Filled.Description, contentDescription = null) },
        colors = settingsListItemColors(),
        modifier = Modifier.bleed().fillMaxWidth()
            .clickable(role = androidx.compose.ui.semantics.Role.Button) { showLicenses = true },
    )
    if (showLicenses) LicensesDialog(onDismiss = { showLicenses = false })
    Spacer(Modifier.height(Spacing.sm))
    androidx.compose.material3.ListItem(
        headlineContent = { Text("github.com/vieenrose/PrimeMinutes") },
        leadingContent = { Icon(Icons.Filled.Description, contentDescription = null) },
        colors = settingsListItemColors(headline = pal.Sky),
        modifier = Modifier.bleed().fillMaxWidth()
            .clickable(role = androidx.compose.ui.semantics.Role.Button) { uriHandler.openUri("https://github.com/vieenrose/PrimeMinutes") },
    )
}

/** Settings › About › Open-source licenses: every third-party component and its license (NOTICE). */
@Composable
private fun LicensesDialog(onDismiss: () -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    val uriHandler = LocalUriHandler.current
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = pal.Slate800) {
            Column(Modifier.fillMaxSize().padding(Spacing.lg)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.about_licenses), style = MaterialTheme.typography.titleLarge,
                        color = pal.Slate200, fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f).semantics { heading() })
                    androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(R.string.back)) }
                }
                Column(Modifier.weight(1f).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    studio.primeminutes.core.legal.OpenSourceLicenses.groups.forEach { g ->
                        Text(g.title, style = MaterialTheme.typography.labelMedium, color = pal.Slate400,
                            modifier = Modifier.padding(top = Spacing.md, bottom = Spacing.xs).semantics { heading() })
                        g.items.forEach { c ->
                            Row(Modifier.fillMaxWidth()
                                .clickable(role = androidx.compose.ui.semantics.Role.Button) { runCatching { uriHandler.openUri(c.url) } }
                                .padding(vertical = 6.dp)) {
                                Text(c.name, style = MaterialTheme.typography.bodyMedium, color = pal.Slate200, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(Spacing.sm))
                                Text(c.license, style = MaterialTheme.typography.bodySmall, color = pal.Sky)
                            }
                        }
                    }
                    Text("Prime Minutes · GPL-3.0-or-later", style = MaterialTheme.typography.bodySmall, color = pal.Slate400,
                        modifier = Modifier.padding(top = Spacing.lg))
                }
            }
        }
    }
}

/** Redesign: a group header (12.5/600, ink3) over a grouped block — raised surface, 14 dp, hairline edge. */
@Composable
private fun Section(title: String, header: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    Column(Modifier.fillMaxWidth()) {
        // Section title marked as a heading: TalkBack's heading swipe jumps group to group.
        // Not on a page's first group: the top bar already carries that name.
        if (header) Text(title, style = studio.primeminutes.ui.theme.TypeRole.groupHeader(), color = pal.Ink3,
            modifier = Modifier.padding(start = Spacing.xs, bottom = 6.dp).semantics { heading() })
        Column(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).background(pal.Slate800)
                .border(1.dp, pal.Hairline, MaterialTheme.shapes.large).padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            content = content,
        )
    }
}

/** Title only, for the hidden backend picker inside the Inference card. */
@Composable
private fun Section(title: String) {
    Text(title, style = studio.primeminutes.ui.theme.TypeRole.groupHeader(), color = LocalPrimeMinutesPalette.current.Ink3,
        modifier = Modifier.padding(top = Spacing.sm).semantics { heading() })
}

@Composable
private fun LabeledRow(label: String, content: @Composable () -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    Column(Modifier.padding(vertical = Spacing.xs)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = pal.Slate200)
        content()
    }
}

/**
 * A [androidx.compose.material3.ListItem] keeps its own 16 dp side padding; inside a settings card
 * (already padded) that indented the rows past the card's other text. Bleed the row over the card
 * padding so the label lines up and the ripple spans the card.
 */
private fun Modifier.bleed(x: androidx.compose.ui.unit.Dp = 16.dp) = layout { m, c ->
    val px = x.roundToPx()
    val p = m.measure(c.copy(minWidth = c.minWidth + 2 * px, maxWidth = c.maxWidth + 2 * px))
    layout(p.width - 2 * px, p.height) { p.place(-px, 0) }
}

/** The settings rows are M3 list items on the card surface: transparent container, palette text. */
@Composable
private fun settingsListItemColors(headline: androidx.compose.ui.graphics.Color = LocalPrimeMinutesPalette.current.Slate200) =
    LocalPrimeMinutesPalette.current.let { pal ->
        androidx.compose.material3.ListItemDefaults.colors(
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            headlineColor = headline, supportingColor = pal.Slate400,
            leadingIconColor = pal.Slate400, trailingIconColor = pal.Slate400,
        )
    }

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    androidx.compose.material3.ListItem(
        headlineContent = { Text(label, style = MaterialTheme.typography.bodyMedium) },
        // The Switch has no callback of its own: the whole row is ONE toggleable node (role Switch),
        // so tapping the label toggles it and TalkBack reads "label, switch, on" as a single item.
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled, colors = primeMinutesSwitchColors()) },
        colors = settingsListItemColors(),
        modifier = Modifier.bleed().fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Switch) { on ->
            if (on) haptic.toggleOn() else haptic.toggleOff()
            onChange(on)
        },
    )
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun SliderRow(
    label: String, value: Float, from: Float, to: Float, enabled: Boolean,
    steps: Int = 0,
    format: @Composable (Float) -> String = { "%.2f".format(it) },
    onChangeFinished: (() -> Unit)? = null,
    onChange: (Float) -> Unit,
) {
    val pal = LocalPrimeMinutesPalette.current
    Column(Modifier.padding(vertical = Spacing.xs)) {
        Text(
            "$label: ${format(value)}",
            style = MaterialTheme.typography.bodyMedium,
            color = pal.Slate200,
            modifier = Modifier.wrapContentWidth(),
        )
        val colors = primeMinutesSliderColors()
        val interaction = remember { MutableInteractionSource() }
        // Material3 1.5.0: the stateless Slider overload no longer takes a thumb, so use the
        // stateful overload. rememberSliderState only seeds its initial value, so sync external
        // changes (a reset draft, a benchmark result) into the state; during a drag this is a no-op
        // because onChange has already fed the same value back in.
        val sliderState = rememberSliderState(value = value, steps = steps, trackRange = from..to)
        LaunchedEffect(value) {
            if (sliderState.value != value) sliderState.value = value
        }
        Slider(state = sliderState, onValueChange = onChange, enabled = enabled,
            onValueChangeFinished = onChangeFinished, colors = colors, interactionSource = interaction,
            // A 48 dp touch target needs a real handle, not the default 4 dp sliver.
            thumb = { SliderDefaults.Thumb(interaction, colors = colors, enabled = enabled, thumbSize = DpSize(20.dp, 32.dp)) })
    }
}

/**
 * Times each AI component on this phone: the ASR and diarizer on a shipped 60 s meeting clip, and the
 * summarizer on a fixed prompt. The components run one after the other, so each is measured alone.
 */
@Composable
private fun AiBenchmark(enabled: Boolean) {
    val pal = LocalPrimeMinutesPalette.current
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var lines by remember { mutableStateOf<List<String>>(emptyList()) }
    Text(stringResource(R.string.settings_ai_bench_hint), style = MaterialTheme.typography.bodySmall, color = pal.Slate400)
    OutlinedButton(
        enabled = enabled && !running,
        onClick = {
            running = true; lines = emptyList()
            scope.launch {
                lines = runCatching {
                    val asr = studio.primeminutes.core.bench.ComponentBench.asr(ctx)
                    val sum = studio.primeminutes.core.bench.ComponentBench.summarizer(ctx)
                    listOf(
                        "ASR  RTF %.3f · %.1f s audio in %.1f s · first partial %.2f s · piece p95 %.0f ms"
                            .format(asr.rtf, asr.audioSec, asr.wallSec, asr.firstPartialSec, asr.pieceP95Ms),
                        "Diarizer  %.1f s compute (%.0f%% of wall) · %d speakers · %d turns"
                            .format(asr.diarSec, 100 * asr.diarSec / asr.wallSec, asr.speakers, asr.turns),
                        "ASR graph  %.1f s · load %.1f s · peak RSS %.0f MB"
                            .format(asr.asrSec, asr.loadSec, asr.peakRssMb),
                        "Summarizer  prefill %.0f tok/s (%d tok, %.1f s) · decode %.1f tok/s (%d tok, %.1f s)"
                            .format(sum.prefillTps, sum.prefilled, sum.prefillSec, sum.decodeTps, sum.generated, sum.decodeSec),
                    )
                }.getOrElse { listOf(resources.getString(R.string.settings_ai_bench_failed, it.message ?: it.javaClass.simpleName)) }
                running = false
            }
        },
    ) { Text(stringResource(if (running) R.string.settings_ai_bench_running else R.string.settings_ai_bench_run)) }
    lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = pal.Slate400) }
}

/** Detected hardware, the thread count the engines use, a manual override and the benchmark. */
@Composable
private fun InferencePanel(enabled: Boolean) {
    val pal = LocalPrimeMinutesPalette.current
    val ctx = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var profile by remember { mutableStateOf(studio.primeminutes.core.hw.HwInfo.profile(ctx)) }
    var running by remember { mutableStateOf(false) }
    var benchFailed by remember { mutableStateOf(false) }
    // A slider from 2 to all the cores; moving it is a manual choice. "Run benchmark" goes back to Auto: it
    // measures every count, picks the best one and moves the slider there.
    var draft by remember(profile.threads) { mutableFloatStateOf(profile.threads.toFloat()) }
    if (profile.cores > 2) SliderRow(
        stringResource(R.string.settings_threads), draft, 2f, profile.cores.toFloat(), enabled,
        steps = profile.cores - 3,
        format = { "${it.roundToInt()}" },
        onChangeFinished = {
            val n = draft.roundToInt()
            studio.primeminutes.core.hw.HwInfo.setMode(ctx, studio.primeminutes.core.hw.ThreadMode.entries.first { it.fixed == n })
            profile = studio.primeminutes.core.hw.HwInfo.profile(ctx)
        },
    ) { draft = it }
    if (profile.capped) Text(stringResource(R.string.settings_inference_capped), style = MaterialTheme.typography.bodySmall, color = pal.Slate400)
    androidx.compose.material3.OutlinedButton(
        enabled = enabled && !running,
        onClick = {
            running = true
            // A failed run must not silently drop a manual choice to Auto: remember it, restore it.
            val priorMode = studio.primeminutes.core.hw.HwInfo.mode(ctx)
            scope.launch {
                studio.primeminutes.core.hw.HwInfo.setMode(ctx, studio.primeminutes.core.hw.ThreadMode.AUTO)
                runCatching { studio.primeminutes.core.hw.HwInfo.ensureBench(ctx, force = true) }
                    .onSuccess { profile = it; benchFailed = false }
                    .onFailure {
                        studio.primeminutes.core.hw.HwInfo.setMode(ctx, priorMode)
                        profile = studio.primeminutes.core.hw.HwInfo.profile(ctx)
                        draft = profile.threads.toFloat()
                        benchFailed = true
                    }
                running = false
            }
        },
    ) { Text(stringResource(if (running) R.string.settings_inference_running else R.string.settings_inference_run)) }
    if (benchFailed) Text(stringResource(R.string.settings_inference_failed), style = MaterialTheme.typography.bodySmall, color = PrimeMinutesPalette.Red)
    Text(
        stringResource(R.string.settings_inference_hint),
        style = MaterialTheme.typography.labelSmall,
        color = pal.Slate400,
    )
}


/** Redesign: a group header over a raised hairline block of one-line rows. */
@Composable
private fun RowGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    Column(Modifier.fillMaxWidth()) {
        Text(title, style = studio.primeminutes.ui.theme.TypeRole.groupHeader(), color = pal.Ink3,
            modifier = Modifier.padding(start = Spacing.xs, bottom = 6.dp).semantics { heading() })
        Column(
            Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).background(pal.Slate800)
                .border(1.dp, pal.Hairline, MaterialTheme.shapes.large).padding(horizontal = Spacing.lg),
            content = content,
        )
    }
}

/** One settings row: label, its current value, a chevron; opens its detail page. */
@Composable
private fun NavRow(label: String, value: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    val pal = LocalPrimeMinutesPalette.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .semantics(mergeDescendants = true) {}
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag),
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = pal.Slate200, modifier = Modifier.weight(1f))
        if (value.isNotEmpty()) Text(value, style = MaterialTheme.typography.bodyMedium, color = pal.Slate400, maxLines = 1,
            modifier = Modifier.padding(start = Spacing.sm).widthIn(max = 130.dp), overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = pal.Ink3)
    }
}

/** The title of a Settings page, for the top bar. */
internal fun settingsPageTitle(page: String?): Int = when (page) {
    "language" -> R.string.settings_language
    "appearance" -> R.string.settings_appearance
    "reader" -> R.string.settings_reader_model
    "recording" -> R.string.settings_recording
    "alerts" -> R.string.alerts_title
    "inference" -> R.string.settings_inference
    "storage" -> R.string.settings_storage
    "background" -> R.string.settings_background
    "about" -> R.string.settings_about
    "people" -> R.string.people_title
    else -> R.string.settings_title
}
