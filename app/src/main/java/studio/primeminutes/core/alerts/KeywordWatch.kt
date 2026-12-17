package studio.primeminutes.core.alerts

import studio.primeminutes.core.events.TranscriptEvent

/**
 * What a recording's name and keyword watch needs from the app, and where its alerts go (#53). The
 * app's is [KeywordAlerts.Sink] (the capture screen, else a notification); tests record.
 */
interface KeywordAlertSink {
    /** The words to watch for now, the name first; empty = alerts off. Read with every snapshot (a
     *  Settings edit applies mid-recording), so keep it cheap. */
    fun words(): List<String>
    /** 繁/简 → one script for comparing (PeopleStore.fold in the app). */
    fun fold(text: String): String = text
    /** Recording [run] started. */
    fun begin(run: Long) {}
    fun alert(run: Long, hit: KeywordAlertMatcher.Hit)
    /** Recording [run] is over (stopped, cancelled or failed). */
    fun end(run: Long) {}
    /** The watch hit an error and stopped for this recording (the recording itself goes on). */
    fun failed(t: Throwable) {}
}

/**
 * One live recording's name and keyword watch (#53), fed by RecordingPipeline with every snapshot, so
 * it works without the screen and without the reader. It never throws into the pipeline: an alert must
 * not cost a recording. [run] identifies the recording (its start time) in the alerts it raises.
 */
class KeywordWatch(private val sink: KeywordAlertSink, private val run: Long) : AutoCloseable {
    private val matcher = KeywordAlertMatcher(sink::fold)
    private var broken = false

    init {
        // Words set now, at the start of the recording: the 繁/简 fold loads here, while the speech
        // engine loads, rather than on the first snapshot.
        guard { matcher.setKeywords(sink.words()); sink.begin(run) }
    }

    /**
     * A snapshot of the live transcript. [captureOver]: the capture has ended, so this snapshot (and any
     * later one) is the engine draining or its final re-attribution — they raise nothing.
     */
    fun onSnapshot(snap: TranscriptEvent.UtteranceSnapshot, captureOver: Boolean) = guard {
        if (captureOver) {
            matcher.end()
        } else {
            matcher.setKeywords(sink.words())
            for (hit in matcher.scan(snap.utterances, snap.stable)) sink.alert(run, hit)
        }
    }

    /** The recording is over, however it ended. */
    override fun close() {
        matcher.end()
        runCatching { sink.end(run) }
    }

    private inline fun guard(block: () -> Unit) {
        if (broken) return
        try {
            block()
        } catch (t: Throwable) {
            broken = true
            runCatching { sink.failed(t) }
        }
    }
}
