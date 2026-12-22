package studio.primeminutes.data

import android.net.Uri
import studio.primeminutes.core.events.TranscriptEvent

/**
 * In-memory session — the Android equivalent of the single global `state` object in
 * frontend/app.js. Holds the current audio source, decoded utterances, diarization
 * result, and summary. Loading a new audio source resets it (same rule as the web app).
 */
data class Session(
    val audioUri: Uri? = null,
    val title: String? = null,
    val utterances: List<TranscriptEvent.Utterance> = emptyList(),
    val speakerCount: Int? = null,
    val summary: String? = null,
    val asrModelId: String? = null,
    val llmModelId: String? = null,
)

/**
 * Speaker-name override — keyed by speaker id, kept separate from the per-utterance `speaker`
 * field (mirrors the web app's `state.speakerNames`). Survives the Complete re-render and is
 * the single source for display labels. confidence: "user" (edited) | "high"/"medium" (LLM).
 */
data class SpeakerName(
    val name: String,
    val confidence: String = "user",
    val reason: String = "User edited",
    /** The person of the people directory this speaker is linked to (docs/design/speaker-tags.md). */
    val person: String? = null,
)

typealias SpeakerNames = Map<Int, SpeakerName>

/** The one label resolver used by transcript rows, timeline, and stats. */
fun speakerLabel(speakerId: Int?, names: SpeakerNames): String? =
    speakerId?.let { names[it]?.name ?: "Speaker ${it + 1}" }

/**
 * Speaker colours as (light, dark) pairs: one table, so a speaker keeps its hue when the theme flips.
 * No red (red means record). Each reads at >= 4.5:1 on its own 15 % wash over the ground and raised
 * surfaces (WcagContrastTest). Speakers past eight wrap around.
 */
internal val SPEAKER_PAIRS: List<Pair<Long, Long>> = listOf(
    0xFF1D56B8 to 0xFF6E9CF0, // blue
    0xFFA84616 to 0xFFF2996B, // burnt orange
    0xFF1D7342 to 0xFF63C78A, // forest green
    0xFF6E42B5 to 0xFFB896F2, // violet
    0xFF8A5708 to 0xFFE6B055, // ochre
    0xFF992B75 to 0xFFE884C4, // plum
    0xFF0E6E73 to 0xFF5AC8C8, // teal
    0xFF3F4BC2 to 0xFF95A0F5, // indigo
)

/** The colour of [speaker] for the theme in use; e-ink takes the light (darker) one. */
fun speakerColorOn(speaker: Int?, darkTheme: Boolean): Long {
    if (speaker == null) return 0xFF607D8B
    val (light, dark) = SPEAKER_PAIRS[Math.floorMod(speaker, SPEAKER_PAIRS.size)]
    return if (darkTheme) dark else light
}
