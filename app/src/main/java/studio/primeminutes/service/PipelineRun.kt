package studio.primeminutes.service

/** One pipeline run, carried down its coroutine tree: the service lets only its current run change the
 *  foreground type and notification, not one superseded or cut short that is still unwinding. */
internal class PipelineRun : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    /** A newer start took over from this run (not a Stop, nor a timeout): what it leaves unfinished goes to the
     *  queue, by its own hand and so once, however many starts follow. */
    @Volatile var superseded = false
    /** Its import reached the recognition: from there on the import saves its own audio (more than a second of it). */
    @Volatile var sourceTaken = false
    companion object Key : kotlin.coroutines.CoroutineContext.Key<PipelineRun>
}
