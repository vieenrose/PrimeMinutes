package studio.primeminutes.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * What can cut a live capture short: a call taking the audio (warned about while it lasts; the capture
 * carries on by itself afterwards) and a full disk (the recording is stopped while it can still be saved).
 */
object CaptureGuard {
    /** Below this free space the recording stops, leaving room to finish its `.m4a`. */
    const val STOP_FREE_BYTES = 80L * 1024 * 1024

    /** A negative count means "unknown": never stop on it. */
    fun lowDisk(freeBytes: Long): Boolean = freeBytes in 0 until STOP_FREE_BYTES

    /** A call or assistant holds the audio focus right now. */
    @Volatile var focusLost = false
        private set

    /** Only a transient loss counts: media the user plays to be recorded takes the focus for good. */
    fun onFocusChange(change: Int) {
        focusLost = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
    }

    /** Takes the audio focus for a capture; the returned function gives it back. [onLost] hears each
     *  change of [focusLost]. */
    fun takeFocus(context: Context, onLost: (Boolean) -> Unit = {}): () -> Unit {
        focusLost = false
        val request = runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener { change ->
                    val was = focusLost
                    onFocusChange(change)
                    if (focusLost != was) onLost(focusLost)
                }
                .build()
            am.requestAudioFocus(r)
            am to r
        }.getOrNull()
        return {
            focusLost = false
            request?.let { (am, r) -> runCatching { am.abandonAudioFocusRequest(r) } }
        }
    }
}
