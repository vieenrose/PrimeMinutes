package studio.primeminutes.service

/** One pipeline run, carried down its coroutine tree: the service lets only its current run change the
 *  foreground type and notification, not one superseded or cut short that is still unwinding. */
internal class PipelineRun : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<PipelineRun>
}
