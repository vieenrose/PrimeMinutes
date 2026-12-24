package studio.primeminutes.core.events

/**
 * On-device equivalent of Prime Minutes's NDJSON streaming contract.
 *
 * The Python server emits typed JSON lines (ready / status / utterance / progress /
 * complete for transcription; title / partial / complete for summarization) over a
 * StreamingResponse. Here there is no HTTP — the pipeline runs in a foreground service
 * and emits these as a Kotlin Flow that Compose collects, rendering utterances
 * incrementally exactly like frontend/app.js::handleTranscriptionEvent.
 */
sealed interface TranscriptEvent {
    /** Models loaded, pipeline ready (mirrors "ready"). */
    data object Ready : TranscriptEvent

    /** Human-readable stage label (mirrors "status"). */
    data class Status(val message: String) : TranscriptEvent

    /** One newly decoded utterance — appended, never a full rebuild (mirrors "utterance"). */
    data class Utterance(
        val index: Int,
        val text: String,
        val startSec: Double,
        val endSec: Double,
        val speaker: Int? = null,   // filled by diarization pass
        // Per-token text + timestamps (seconds, relative to startSec) from the ASR result.
        // Used by diarization to split an utterance that bundles two speakers at the token
        // whose time crosses the speaker-change boundary. Null when the backend omits them.
        val tokens: List<String>? = null,
        val tokenTimes: List<Double>? = null,
    ) : TranscriptEvent

    /**
     * Replace-all transcript snapshot from the streaming engine. The first [stable] utterances will
     * not change again until the final snapshot (which re-attributes everything and has
     * stable == size); the rest are provisional and settle after the configured speaker delay
     * (TranscriptionConfig.speakerDelaySec).
     */
    data class UtteranceSnapshot(val utterances: List<Utterance>, val stable: Int = 0) : TranscriptEvent

    /** 0.0..1.0 progress over the audio (mirrors "progress"). */
    data class Progress(val fraction: Float, val reset: Boolean = false) : TranscriptEvent

    /** Mic input level while recording, 0..1 in five steps — visible proof the mic hears
     *  something. Quantized at the SOURCE (emitted only on bucket change), so e-ink UIs
     *  repaint rarely. */
    data class MicLevel(val level: Float) : TranscriptEvent

    /** 0.0..1.0 progress of a model download (ASR / speaker / LLM), with a ready-to-show label.
     *  Drives the same UI progress bar so a multi-hundred-MB download isn't a frozen bar. */
    data class DownloadProgress(val fraction: Float, val label: String) : TranscriptEvent

    /** Terminal transcription event: all utterances + optional diarization stats. */
    data class Complete(
        val utterances: List<Utterance>,
        val speakerCount: Int? = null,
        /** False when the recording was saved without the speech models: empty then means
         *  "not read yet" (it waits in the queue), not "no speech". */
        val transcribed: Boolean = true,
        /** Only when not [transcribed]: the recording was kept and waits for the speech models. False for
         *  a capture too short to keep, or cut by a microphone error (whose message stays). */
        val awaitingModels: Boolean = true,
    ) : TranscriptEvent

    // --- summarization side of the contract ---
    data class Title(val title: String) : TranscriptEvent
    /** Streamed summary text. [reset]=true starts a fresh buffer (a new LLM call —
     *  map chunk, reduce round, or final pass — whose text supersedes the display). */
    data class Partial(val chunk: String, val reset: Boolean = false) : TranscriptEvent
    data class SummaryComplete(
        val summary: String,
        val elapsedMs: Long = 0L,
        val partsCount: Int = 1,
        val modelLabel: String = "",
    ) : TranscriptEvent

    /** Structured summarization phase transition. */
    data class PhaseChanged(
        val phase: SummaryPhase,
        val partIndex: Int = 1,
        val totalPartsEst: Int = 1,
        val readerDeferred: Boolean = false,
        val prefilledChars: Int = 0,
        val totalChars: Int = 0,
        val prefillTokens: Int = 0,
    ) : TranscriptEvent

    /** Early (Prime8) or late (Prime6) generated session title. */
    data class TitleReady(val title: String) : TranscriptEvent

    /** A completed part in a single- or multi-part summary, already cleaned by OnePass.cleanPart. */
    data class PartCompleted(
        val partIndex: Int,
        val totalPartsEst: Int,
        val cleanMarkdown: String,
    ) : TranscriptEvent

    /** Stabilized streaming blocks + throttled active tail for the current part. */
    data class PartialBlock(
        val partIndex: Int,
        val settledBlocks: List<String>,
        val activeTail: String,
    ) : TranscriptEvent

    /** What the summarizer is doing right now (state, prefills) — drives the reading-state panel. */
    data class Agent(val event: studio.primeminutes.core.reader.AgentEvent) : TranscriptEvent

    /** Live recording finished and the captured WAV was written — the UI loads it for playback. */
    data class RecordingSaved(val uri: String) : TranscriptEvent

    /** The finished session was auto-saved into the app library (audio + transcript + summary
     *  embedded) — the home screen's recents list should refresh. */
    data class LibrarySaved(val uri: String, val title: String?) : TranscriptEvent

    /**
     * A session export (run in the foreground service so it survives the app closing) finished.
     * [share] = built for sharing ([sharePath] set) vs saved to a SAF target; [outcome] is
     * FULL / PARTIAL / FAILED (matches SaveOutcome).
     */
    /** [reason]: the failure's message when [outcome] is FAILED, shown after the generic text so
     *  a full disk and a revoked folder grant no longer read the same. */
    data class ExportDone(val share: Boolean, val outcome: String, val sharePath: String = "", val reason: String = "") : TranscriptEvent

    data class Failed(val error: String) : TranscriptEvent
}
