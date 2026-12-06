package studio.primeminutes.core.reader

/** What the summarizer is doing, for the reading-state line ([studio.primeminutes.ui.AgentPanel]). */
enum class AgentState { STARTING, LISTENING, READING, SUMMARIZING, DONE }

/** The one-pass lane's progress events ([OnePassLane]). */
sealed interface AgentEvent {
    /** [window]: the part being read (1-based); [ctxTokens] / [ctxMax]: how full the context is. */
    data class State(val state: AgentState, val window: Int = 0, val ctxTokens: Int = 0, val ctxMax: Int = 0) : AgentEvent
    /** A prefill: [what] = head / segment / tail. */
    data class Fed(val window: Int, val what: String, val tokens: Int, val ms: Long, val ctxTokens: Int) : AgentEvent
}
