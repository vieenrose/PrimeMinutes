package studio.primeminutes.ui

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.people.PeopleStore

/**
 * The capture screen's find bar (#54): glue between [LiveTranscriptSearch] and the live list. Its own
 * state, apart from the session screen's `searchActive` / `searchQuery`.
 */
@Stable
class CaptureSearchState {
    var isOpen by mutableStateOf(false)
        private set
    var query by mutableStateOf("")
        private set

    /** Bumped when the list must show the current match: a step or a new query, never a snapshot. */
    var jumps by mutableIntStateOf(0)
        private set

    /** Bumped when the current match changed outside a snapshot: the matches are read again. */
    internal var version by mutableIntStateOf(0)
        private set
    internal var engine: LiveTranscriptSearch? = null
        private set

    /** Where the current match is drawn (filled by the line that holds it). */
    internal val drawn = DrawnHit()
    private var script: ((String) -> String)? = null
    private var followBefore = true
    private var fromLine = Int.MAX_VALUE

    /** Opens the bar. [follow]: whether the list was following the newest words; [close] gives it back. */
    fun open(follow: Boolean) {
        if (isOpen) return
        followBefore = follow
        fromLine = Int.MAX_VALUE
        query = ""
        engine = LiveTranscriptSearch(script ?: { it })
        isOpen = true
    }

    /** Closes the bar; returns the follow state from before it opened. */
    fun close(): Boolean {
        isOpen = false
        query = ""
        engine = null
        return followBefore
    }

    /** An external jump (e.g. a keyword-alert chip) paused following while the bar was open. */
    fun keepPaused() { followBefore = false }

    /** The script fold is loaded (off the main thread, on the first open): match with it from now on. */
    internal fun useScript(f: (String) -> String) {
        if (script != null) return
        script = f
        if (!isOpen) return
        engine = LiveTranscriptSearch(f).also { if (query.isNotBlank()) it.setQuery(query, fromLine) }
        version++
        // Typed before the fold was ready: the matches changed under the query, so show the new current one.
        if (query.isNotBlank()) jumps++
    }

    /** The query typed. [fromLine]: the last line in view; the current match is picked from there up. */
    fun type(q: String, fromLine: Int) {
        this.fromLine = fromLine
        query = q
        if (engine?.setQuery(q, fromLine) == true) { version++; jumps++ }
    }

    fun next() { engine?.next(); version++; jumps++ }

    fun prev() { engine?.prev(); version++; jumps++ }
}

@Composable
fun rememberCaptureSearch(): CaptureSearchState {
    val state = remember { CaptureSearchState() }
    val app = LocalContext.current.applicationContext
    LaunchedEffect(state.isOpen) {
        if (state.isOpen) state.useScript(withContext(Dispatchers.IO) { PeopleStore.fold(app) })
    }
    return state
}

/**
 * The matches in [utterances]; read on each snapshot, only while the bar is open. Derived, so a list
 * that changes in place (a SnapshotStateList, as in the capture showcase) is read again as well.
 */
@Composable
fun CaptureSearchState.results(utterances: List<TranscriptEvent.Utterance>): LiveSearchResult {
    val e = engine
    return remember(e, utterances, query, version) {
        derivedStateOf { e?.result(LineTexts(utterances)) ?: LiveSearchResult.NONE }
    }.value
}

private class LineTexts(private val us: List<TranscriptEvent.Utterance>) : AbstractList<String>() {
    override val size: Int get() = us.size
    override fun get(index: Int): String = us[index].text
}

/** The last transcript line in view (or the newest one when nothing is laid out yet). */
fun lastLineInView(list: LazyListState, notice: Boolean, lineCount: Int): Int =
    list.layoutInfo.visibleItemsInfo.lastOrNull()?.let { LiveTranscriptSearch.lineOf(it.index, notice, lineCount) }
        ?: Int.MAX_VALUE

/** [text] (a line's displayed text) with its matches marked: [strong] on the current one, [wash] on the others. */
fun markHits(
    text: AnnotatedString.Builder,
    length: Int,
    hits: List<LiveHit>,
    current: LiveHit?,
    wash: SpanStyle,
    strong: SpanStyle,
) {
    for (h in hits) {
        val s = h.start.coerceIn(0, length)
        val e = h.end.coerceIn(s, length)
        if (e > s) text.addStyle(if (h == current) strong else wash, s, e)
    }
}

/** The text layout and position of the line holding the current match: what [revealHit] measures. */
class DrawnHit {
    internal var line = -1
    internal var layout: TextLayoutResult? = null
    internal var text: LayoutCoordinates? = null
    internal var list: LayoutCoordinates? = null

    fun onLayout(line: Int, r: TextLayoutResult) { this.line = line; layout = r }

    fun onPlaced(line: Int, c: LayoutCoordinates) { this.line = line; text = c }

    /** The current match's text lines, top and bottom, in list pixels; null when its line is not laid out. */
    internal fun span(hit: LiveHit): Pair<Float, Float>? {
        if (line != hit.line) return null
        val r = layout ?: return null
        val t = text?.takeIf { it.isAttached } ?: return null
        val l = list?.takeIf { it.isAttached } ?: return null
        val n = r.layoutInput.text.length
        if (n == 0) return null
        val first = r.getLineForOffset(hit.start.coerceIn(0, n - 1))
        val lastLine = r.getLineForOffset((hit.end - 1).coerceIn(0, n - 1))
        val top = l.localPositionOf(t, Offset(0f, r.getLineTop(first))).y
        val bottom = l.localPositionOf(t, Offset(0f, r.getLineBottom(lastLine))).y
        return top to bottom
    }

    internal val height: Float get() = list?.takeIf { it.isAttached }?.size?.height?.toFloat() ?: 0f
}

/**
 * Brings the current match into view, the way a find bar does: nothing moves when it already shows;
 * otherwise its line goes near the top (one line of what came before above it), and when that line is
 * taller than the view (a long provisional line, large text, the keyboard up) the match itself does.
 * [animate] is off on e-ink: those screens jump.
 */
suspend fun LazyListState.revealHit(
    hit: () -> LiveHit?,
    itemOf: (LiveHit) -> Int,
    drawn: DrawnHit,
    margin: Float,
    animate: Boolean,
) {
    withFrameNanos { }   // the line that now holds the current match has been laid out
    val h0 = hit() ?: return
    drawn.span(h0)?.let { (top, bottom) -> if (top >= margin / 2 && bottom <= drawn.height - margin / 2) return }
    if (animate) animateScrollToItem(itemOf(h0), -margin.toInt()) else scrollToItem(itemOf(h0), -margin.toInt())
    withFrameNanos { }
    val h = hit() ?: return
    val (top, bottom) = drawn.span(h) ?: return
    if (bottom > drawn.height - margin || top < 0f) {
        val d = top - margin
        if (animate) animateScrollBy(d) else scrollBy(d)
    }
}
