package studio.primeminutes.ui.components

import android.view.View
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView

/**
 * True when the window is wider than tall. Read from the view's real size: LocalConfiguration is
 * wrapped for the in-app language switch and must not be the source of truth for layout.
 */
@Composable
fun rememberIsLandscape(): Boolean {
    val view = LocalView.current
    var landscape by remember(view) { mutableStateOf(view.width > view.height) }
    DisposableEffect(view) {
        val listener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val l = v.width > v.height
            if (l != landscape) landscape = l
        }
        view.addOnLayoutChangeListener(listener)
        landscape = view.width > view.height
        onDispose { view.removeOnLayoutChangeListener(listener) }
    }
    return landscape
}

/** The window's width in dp, from the view's real size (same reason as above). Follows fold / unfold. */
@Composable
fun rememberWindowWidthDp(): Int {
    val view = LocalView.current
    val density = LocalDensity.current.density
    var width by remember(view) { mutableIntStateOf(view.width) }
    DisposableEffect(view) {
        val listener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> if (v.width != width) width = v.width }
        view.addOnLayoutChangeListener(listener)
        width = view.width
        onDispose { view.removeOnLayoutChangeListener(listener) }
    }
    return (width / density).toInt()
}

/** Centred, at most [WidthClass.READING_MAX_DP] wide; a no-op on a narrower window. */
fun Modifier.readingColumn(): Modifier =
    wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = WidthClass.READING_MAX_DP.dp).fillMaxWidth()
