package studio.primeminutes.core.config

import android.content.Context

/**
 * Persists [TranscriptionConfig] across app restarts via SharedPreferences, so the user's
 * chosen ASR backend / LLM / language / diarization / prompt sticks instead of resetting to
 * defaults each launch. Field-by-field (the config is all primitives) — no extra dependency.
 */
object ConfigStore {
    private const val PREFS = "primeminutes_config"

    /** ActivityManager totalMem, 0 when unknown (JVM tests): then no RAM-based model mapping applies. */
    fun totalMem(context: Context): Long = runCatching {
        val mi = android.app.ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mi)
        mi.totalMem
    }.getOrDefault(0L)

    fun load(context: Context): TranscriptionConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val d = TranscriptionConfig()
        // Han script for Chinese output. A NEW key: the old "summaryLanguage" / "traditionalChinese"
        // values chose an output LANGUAGE, and that feature is gone (see [SummaryScript]), so they are
        // deliberately not migrated — reading them would carry a translation preference into a build
        // that cannot honour it. A fresh read falls back to the device locale.
        val summaryScript = p.getString("summaryScript", null)
            ?: SummaryScript.defaultFor(AppLanguage.systemLocale()).id
        return TranscriptionConfig(
            asrBackend = p.getString("asrBackend", d.asrBackend) ?: d.asrBackend,
            speakerDelaySec = p.getInt("speakerDelaySec", d.speakerDelaySec)
                .coerceIn(TranscriptionConfig.SPEAKER_DELAY_MIN, TranscriptionConfig.SPEAKER_DELAY_MAX),
            asrLatencyMs = studio.primeminutes.core.models.AsrRegistry.byLatency(p.getInt("asrLatencyMs", d.asrLatencyMs)).latencyMs,
            // Provenance of new sessions: the chosen recognizer (a stand-in may run until it is installed).
            asrModelId = studio.primeminutes.core.models.AsrRegistry.byLatency(p.getInt("asrLatencyMs", d.asrLatencyMs)).modelId,
            // Every earlier summarizer choice resolves to the active one (Prime6 v2 RC2).
            llmModelId = studio.primeminutes.core.models.LlmRegistry.readerChoice(
                p.getString("llmModelId", null), totalMem(context)),
            summaryScript = summaryScript,
            // A new key: "askEnabled" was saved false by every settings change while Ask was an
            // off-by-default experiment, so it says nothing about what the user wants now.
            askEnabled = p.getBoolean("askOn", d.askEnabled),
        )
    }

    fun save(context: Context, c: TranscriptionConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putString("asrBackend", c.asrBackend)
            remove("asrModelId")   // provenance constant since the LiteRT backend; a stored GGUF name would win
            putInt("speakerDelaySec", c.speakerDelaySec)
            putInt("asrLatencyMs", c.asrLatencyMs)
            putString("llmModelId", c.llmModelId)
            putString("summaryScript", c.summaryScript)
            putBoolean("askOn", c.askEnabled)
            // Settings of retired engines (hotwords, VAD, speaker-count hint, precise diarization, ASR
            // hardware, askOnV6) — nothing reads them any more.
            RETIRED_KEYS.forEach(::remove)
            apply()
        }
    }

    private val RETIRED_KEYS = listOf(
        "asrContext", "vadThreshold", "numSpeakers", "preciseDiarization", "asrHardware",
        "summaryStyle", "summaryPrompt", "askEnabled", "askOnV6",
    )
}
