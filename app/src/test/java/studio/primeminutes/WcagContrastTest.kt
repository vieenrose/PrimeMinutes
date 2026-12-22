package studio.primeminutes

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.data.SPEAKER_PAIRS
import studio.primeminutes.data.speakerColorOn
import studio.primeminutes.ui.theme.DarkColors
import studio.primeminutes.ui.theme.LightColors
import studio.primeminutes.ui.theme.PrimeMinutesColors
import studio.primeminutes.ui.theme.PrimeMinutesPalette
import studio.primeminutes.ui.theme.playingLineWash
import studio.primeminutes.ui.theme.speakerChipFill
import studio.primeminutes.ui.theme.statusPillFill

/** WCAG 2.2 AA (4.5:1 for text) over the text/surface pairs the app draws, light and dark. */
class WcagContrastTest {
    private val themes = listOf("light" to LightColors, "dark" to DarkColors)

    private fun ratio(a: Color, b: Color): Float {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05f) / (lo + 0.05f)
    }

    private fun check(failures: MutableList<String>, what: String, fg: Color, bg: Color) {
        val r = ratio(fg, bg)
        if (r < 4.5f) failures += "$what = ${"%.2f".format(r)}"
    }

    private fun PrimeMinutesColors.ground() = listOf("bg" to Slate900, "raised" to Slate800)

    @Test
    fun textReadsOnItsSurfaces() {
        val failures = mutableListOf<String>()
        for ((theme, p) in themes) {
            val everywhere = p.ground() + ("fill" to p.Fill) + ("wash" to p.AccentWash)
            for ((bgName, bg) in everywhere) {
                listOf("ink" to p.Slate200, "ink2" to p.Slate400, "accent" to p.Sky,
                    "success" to p.SuccessText, "warning" to p.WarningText)
                    .forEach { (n, fg) -> check(failures, "$theme $n on $bgName", fg, bg) }
            }
            // Hints and record/live text sit on the ground and on raised blocks only.
            for ((bgName, bg) in p.ground()) {
                check(failures, "$theme ink3 on $bgName", p.Ink3, bg)
                check(failures, "$theme record on $bgName", p.Record, bg)
                check(failures, "$theme error on $bgName", p.ErrorText, bg)
            }
            check(failures, "$theme onAccent", p.OnSky, p.Sky)
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun runningStepSegmentStandsOutFromTheTrack() {
        for ((theme, p) in themes) assertTrue("$theme running step", ratio(p.Sky, p.Slate700) >= 3f)
    }

    @Test
    fun speakerNamesReadOnTheirOwnWash() {
        val failures = mutableListOf<String>()
        for ((theme, p) in themes) for (speaker in SPEAKER_PAIRS.indices) {
            val c = Color(speakerColorOn(speaker, p.isDark))
            for ((bgName, bg) in p.ground()) {
                val wash = c.copy(alpha = PrimeMinutesPalette.SpeakerFillAlpha).compositeOver(bg)
                check(failures, "$theme speaker ${speaker + 1} on wash over $bgName", c, wash)
                check(failures, "$theme speaker ${speaker + 1} on $bgName", c, bg)
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /** The player's speaker chips: a selected chip sits on the accent wash. */
    @Test
    fun speakerNamesReadOnASelectedChip() {
        val failures = mutableListOf<String>()
        for ((theme, p) in themes) for (speaker in SPEAKER_PAIRS.indices) {
            val c = Color(speakerColorOn(speaker, p.isDark))
            check(failures, "$theme speaker ${speaker + 1} on a selected chip", c, p.AccentWash)
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun speakerTagsReadOnThePlayingLine() {
        val failures = mutableListOf<String>()
        for ((theme, p) in themes) for (speaker in SPEAKER_PAIRS.indices) {
            val c = Color(speakerColorOn(speaker, p.isDark))
            for ((bgName, bg) in p.ground()) {
                val row = p.playingLineWash().compositeOver(bg)
                val chip = p.speakerChipFill(c, playing = true).compositeOver(row)
                check(failures, "$theme speaker ${speaker + 1} tag on the playing line over $bgName", c, chip)
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun statusPillsReadOnPlainAndSelectedRows() {
        val failures = mutableListOf<String>()
        for ((theme, p) in themes) {
            val rows = listOf("bg" to p.Slate900, "selected row" to p.ActiveTint.compositeOver(p.Slate900))
            val inks = listOf("ink2" to p.Slate400, "accent" to p.Sky, "success" to p.SuccessText,
                "warning" to p.WarningText, "error" to p.ErrorText)
            for ((rowName, row) in rows) for ((n, fg) in inks) {
                val (backing, tint) = p.statusPillFill(fg)
                check(failures, "$theme $n pill on $rowName", fg, tint.compositeOver(backing.compositeOver(row)))
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /** Glyphs, not text: WCAG 1.4.11 asks 3:1. */
    @Test
    fun iconsReadOnRecordRed() {
        for ((theme, p) in themes) assertTrue("$theme icon on record = ${ratio(p.OnRecord, p.Record)}", ratio(p.OnRecord, p.Record) >= 3f)
    }
}
