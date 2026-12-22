package studio.primeminutes.core.audio

import studio.primeminutes.core.models.DownloadPlan

/** When launch recovery may start a run — pure, so it is unit-tested. */
object RecoveryGuard {
    /** A capture or a job of the user's own holds the screen: recovery never supersedes it. A queue
     *  drain on watch is not one (a superseded item goes back to the queue). */
    fun busy(recording: Boolean, recordingJob: Boolean, recordAsked: Boolean, running: Boolean, watchingQueue: Boolean): Boolean =
        recording || recordingJob || recordAsked || running && !watchingQueue

    /** An interrupted import carries on by itself once, and only when nothing has to be downloaded
     *  without the user's consent; else it is offered. */
    fun autoResume(
        shareAtLaunch: Boolean, alreadyTried: Boolean, busy: Boolean, pipelineActive: Boolean,
        modelsReady: Boolean, consent: DownloadPlan.Consent, unmetered: Boolean,
    ): Boolean = !shareAtLaunch && !alreadyTried && !busy && !pipelineActive &&
        (modelsReady || DownloadPlan.allows(consent, unmetered))
}
