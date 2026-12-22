package studio.primeminutes.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import studio.primeminutes.core.config.ThemeMode

/**
 * Theme-aware color set. Every surface / text / brand-band token that must differ between the
 * dark, light, and e-ink themes lives here and is read at the call site via [LocalPrimeMinutesPalette]
 * (the `pal` convention: `val pal = LocalPrimeMinutesPalette.current`). The three concrete instances are
 * [DarkColors], [LightColors] and [EinkColors]; [PrimeMinutesTheme] picks one per [ThemeMode] and
 * provides it down the tree.
 *
 * Member names are deliberately kept identical to the original single-palette `PrimeMinutesPalette`
 * object (Slate900, Sky, PanelSurface, …) so the meaning of each call site is unchanged — only its
 * concrete value flips with the theme. Truly theme-independent tokens (status colors, speaker
 * alphas) stay on [PrimeMinutesPalette].
 */
data class PrimeMinutesColors(
    /** Whether this palette reads as a dark theme (drives Material's base scheme + status-bar icons). */
    val isDark: Boolean,
    /** True only for the e-ink palette — UI reads it to avoid continuous animation (spinners) that
     *  ghosts on e-paper; static indicators are used instead. */
    val isEink: Boolean = false,
    /** The system's animator duration scale is 0 ("remove animations"). */
    val reducedMotion: Boolean = false,
    val Sky: Color,
    val Indigo: Color,
    val Slate900: Color,
    val Slate800: Color,
    val Slate700: Color,
    val Slate600: Color,
    val Slate400: Color,
    val Slate200: Color,
    val OnBrand: Color,
    val OnBrandMuted: Color,
    val OnBrandFaint: Color,
    val BrandGradient: Brush,
    val Slate900Grad: Brush,
    val PanelSurface: Color,
    val InsetSurface: Color,
    val Hairline: Color,
    val ActiveTint: Color,
    val ActiveBar: Color,
    /** Amber for TEXT on the panel surface (the status [PrimeMinutesPalette.Warning] is too light on white). */
    val WarningText: Color,
    /** Success ink for TEXT ([PrimeMinutesPalette.Success] is for dots and bars only). */
    val SuccessText: Color,
    /** Ink for text/glyphs drawn ON the [Sky] accent (a selected chip, the selection tick, a filled
     *  chip). Never `Color.White`: the dark theme's accent is a light blue, and white on it is ~2.6:1.
     *  [Slate900] is the app's ground, i.e. the contrasting ink of each theme (near-black ink on the
     *  dark accent, off-white on the light and e-ink accents) — the same ink [GradientButton] uses. */
    val OnSky: Color = Slate900,
    /** Tonal wash: accent-tinted container for selected chips, tonal buttons and pills. Mapped
     *  from the Sky palette per theme (not the M3 lavender default) so `secondaryContainer` and
     *  `tertiary` roles stay in the palette's hue family. */
    val AccentWash: Color,
    /** Muted accent for secondary tonal surfaces (progress tracks, inactive ticks). */
    val AccentMuted: Color,
    /** Error ink per theme: pure red reads on dark grounds but washes out on white, so the
     *  light and e-ink themes deepen it. */
    val ErrorText: Color,
    /** Hints, group headers, placeholder ink (the third ink step of the redesign). */
    val Ink3: Color = Slate400,
    /** Neutral fill: fields, the segmented control, chips that are off. */
    val Fill: Color = InsetSurface,
    /** Solid record / live red (ONLY for record, stop and live). */
    val Record: Color = Color(0xFFE5484D),
    /** Glyph ink on [Record] (delete, the record button): the dark theme's red is light, and white on it is under 3:1. */
    val OnRecord: Color = Color.White,
    /** Tint behind a warning tag ("核對") — text is [WarningText]. */
    val WarningTint: Color = Color(0xFFFBF1DF),
)

/** Wash of the playing transcript line: the text colour at low alpha, never a hue a speaker could own. */
fun PrimeMinutesColors.playingLineWash(): Color = Slate200.copy(alpha = if (isEink) 0.12f else 0.07f)

/** Backing of a speaker chip: a wash of its colour, but an opaque one on the playing line, where wash on wash
 *  drops under 4.5:1. */
fun PrimeMinutesColors.speakerChipFill(speaker: Color, playing: Boolean): Color =
    if (playing) Slate800 else speaker.copy(alpha = PrimeMinutesPalette.SpeakerFillAlpha)

/** The two layers of a status pill, bottom first: opaque, so a selected row's tint does not eat into the contrast. */
fun PrimeMinutesColors.statusPillFill(color: Color): Pair<Color, Color> = Slate800 to color.copy(alpha = 0.12f)

/**
 * Theme-independent tokens. Status colors read the same on light, dark and e-ink backgrounds, and
 * the speaker alphas are pure ratios — so these never flip and stay a plain object.
 */
object PrimeMinutesPalette {
    // Semantic status colors (Prime Minutes 2.0): status never borrows the accent — done is green,
    // queue-at-work is amber, live recording is red. Tuned to read on light AND dark grounds.
    val Success = Color(0xFF2E9E63)
    val Warning = Color(0xFFE08A0B)
    val Info = Color(0xFF2F6BFF)
    val Idle = Color(0xFFEAB308)
    val Red = Color(0xFFE5484D)
    /** Neutral fallback for [statusColor] (mid-slate — legible on any background). */
    val Neutral = Color(0xFF64748B)

    // Per-speaker chip/segment alpha convention.
    const val SpeakerFillAlpha = 0.15f
    const val SpeakerBorderAlpha = 0.6f
}

/** Dark theme — Prime Minutes 2.0: deep blue-black ground, calm navy cards, one electric-blue accent.
 *  The old sky→indigo gradient is retired; "brand" fills are now the solid accent. */
val DarkColors = PrimeMinutesColors(
    isDark = true,
    // Redesign P2 (cool slate, blue accent): the recording screen's calm ground, hairlines not slabs.
    Sky = Color(0xFF7DA2FF),
    Indigo = Color(0xFF7DA2FF),
    Slate900 = Color(0xFF10151C),   // bg
    Slate800 = Color(0xFF18202B),   // raised (sheets, menus, grouped blocks)
    Slate700 = Color(0xFF2C3848),   // inactive tracks, disabled fills
    Slate600 = Color(0xFF4A5462),   // borders
    Slate400 = Color(0xFFA3ADBA),   // ink2 (meta)
    Slate200 = Color(0xFFDCE3EC),   // ink
    OnBrand = Color.White,
    OnBrandMuted = Color.White.copy(alpha = 0.70f),
    OnBrandFaint = Color.White.copy(alpha = 0.35f),
    BrandGradient = Brush.linearGradient(listOf(Color(0xFF7DA2FF), Color(0xFF7DA2FF))),
    Slate900Grad = Brush.verticalGradient(listOf(Color(0xFF10151C), Color(0xFF10151C))),
    PanelSurface = Color(0xFF18202B),
    InsetSurface = Color(0xFF212B38),
    Hairline = Color(0xFF2C3848),
    ActiveTint = Color(0xFF7DA2FF).copy(alpha = 0.14f),
    ActiveBar = Color(0xFF7DA2FF),
    WarningText = Color(0xFFE6B055),
    AccentWash = Color(0xFF1C2A47),
    AccentMuted = Color(0xFF9DB8FF),
    ErrorText = Color(0xFFFF7A7A),
    Ink3 = Color(0xFF8692A2),
    Fill = Color(0xFF212B38),
    Record = Color(0xFFFF6B6F),
    OnRecord = Color(0xFF10151C),
    WarningTint = Color(0xFF3A2E17),
    SuccessText = Color(0xFF63C78A),
)

/**
 * Light theme — tuned for LCD phones (the common case), not e-ink: soft off-white surfaces, a
 * subtle background gradient, and a slightly deepened sky so accents keep contrast on white. The
 * brand band stays the colored sky→indigo gradient with white text.
 */
val LightColors = PrimeMinutesColors(
    isDark = false,
    // Redesign P2 (cool slate, blue accent): ink #16202E on #F8FAFC (16:1), accent #2952C8 (6.7:1 on white).
    Sky = Color(0xFF2952C8),        // the ONE action colour
    Indigo = Color(0xFF2952C8),
    Slate900 = Color(0xFFF8FAFC),   // bg
    Slate800 = Color(0xFFFFFFFF),   // raised (sheets, grouped blocks)
    Slate700 = Color(0xFFDCE2EA),   // inactive tracks / disabled fills
    Slate600 = Color(0xFFB8C0CB),   // borders
    Slate400 = Color(0xFF525D6B),   // ink2 (meta) — 6:1
    Slate200 = Color(0xFF16202E),   // ink
    OnBrand = Color.White,
    OnBrandMuted = Color.White.copy(alpha = 0.80f),
    OnBrandFaint = Color.White.copy(alpha = 0.45f),
    BrandGradient = Brush.linearGradient(listOf(Color(0xFF2952C8), Color(0xFF2952C8))),
    Slate900Grad = Brush.verticalGradient(listOf(Color(0xFFF8FAFC), Color(0xFFF8FAFC))),
    PanelSurface = Color(0xFFFFFFFF),
    InsetSurface = Color(0xFFEEF2F6),
    Hairline = Color(0xFFDCE2EA),
    ActiveTint = Color(0xFF2952C8).copy(alpha = 0.10f),
    ActiveBar = Color(0xFF2952C8),
    WarningText = Color(0xFF945D0A),
    AccentWash = Color(0xFFE8EEFB),
    AccentMuted = Color(0xFF2952C8),
    ErrorText = Color(0xFFB3261E),
    Ink3 = Color(0xFF647080),
    Fill = Color(0xFFEEF2F6),
    Record = Color(0xFFC9353B),
    WarningTint = Color(0xFFFBF1DF),
    OnSky = Color.White,
    SuccessText = Color(0xFF1E7A46),
)

/**
 * E-ink theme — a manual choice for e-paper devices (e.g. Boox). Flat pure white, black ink,
 * crisp black hairlines instead of subtle alpha borders, and the brand band flattened to white
 * (black content) so there is no gradient banding or large ink-heavy block to ghost. Accents use
 * a deep blue that stays legible on a color e-ink (Kaleido) panel.
 */
val EinkColors = PrimeMinutesColors(
    isDark = false,
    isEink = true,
    Sky = Color(0xFF0B5CAD),
    Indigo = Color(0xFF3730A3),
    Slate900 = Color(0xFFFFFFFF),
    Slate800 = Color(0xFFFFFFFF),
    Slate700 = Color(0xFFD4D4D4),
    Slate600 = Color(0xFF000000),
    Slate400 = Color(0xFF333333),
    Slate200 = Color(0xFF000000),
    // Brand band / filled CTAs stay a solid dark blue (flat: a gradient bands on e-paper) so white ink on them reads
    // (BrandGradient also fills the play button and the selected-card border). Content ink here is
    // Slate900 = white, so this MUST stay dark enough for white to contrast.
    OnBrand = Color(0xFFFFFFFF),
    OnBrandMuted = Color(0xFFFFFFFF).copy(alpha = 0.78f),
    OnBrandFaint = Color(0xFFFFFFFF).copy(alpha = 0.50f),
    BrandGradient = Brush.linearGradient(listOf(Color(0xFF0B5CAD), Color(0xFF0B5CAD))),
    Slate900Grad = Brush.verticalGradient(listOf(Color(0xFFFFFFFF), Color(0xFFFFFFFF))),
    PanelSurface = Color(0xFFFFFFFF),
    InsetSurface = Color(0xFFF2F2F2),
    Hairline = Color(0xFF000000).copy(alpha = 0.38f),
    ActiveTint = Color(0xFF0B5CAD).copy(alpha = 0.12f),
    ActiveBar = Color(0xFF0B5CAD),
    WarningText = Color(0xFF000000),
    AccentWash = Color(0xFF0B5CAD).copy(alpha = 0.12f),
    AccentMuted = Color(0xFF3730A3),
    ErrorText = Color(0xFF8B0000),
    Fill = Color(0xFFF2F2F2),
    Record = Color(0xFFB00020),
    WarningTint = Color(0xFFFFFFFF),
    SuccessText = Color(0xFF000000),
)

/** Ambient palette. Defaults to dark so previews / stray reads outside [PrimeMinutesTheme] still resolve. */
val LocalPrimeMinutesPalette = staticCompositionLocalOf { DarkColors }

/** Lets deep UI (Settings) read the current theme and switch it. Provided by MainActivity. */
data class ThemeController(val mode: ThemeMode, val setMode: (ThemeMode) -> Unit)

/** The interface language ([studio.primeminutes.core.config.AppLanguage] code) and how to change it live. */
data class LanguageController(val code: String, val set: (String) -> Unit)

val LocalLanguageController = staticCompositionLocalOf { LanguageController("auto") {} }

val LocalThemeController = staticCompositionLocalOf { ThemeController(ThemeMode.AUTO) {} }

/** The optional wallpaper-colour palette (Material You) and how to switch it. */
data class DynamicColorController(val on: Boolean, val set: (Boolean) -> Unit)

val LocalDynamicColorController = staticCompositionLocalOf { DynamicColorController(false) {} }

/** Whether this device can offer wallpaper colours (Android 12+). */
val dynamicColorSupported: Boolean get() = android.os.Build.VERSION.SDK_INT >= 31

/** System high contrast (Android 14+ contrast slider above zero): the brand palette is kept then. */
private fun systemHighContrast(context: android.content.Context): Boolean =
    android.os.Build.VERSION.SDK_INT >= 34 &&
        (context.getSystemService(android.content.Context.UI_MODE_SERVICE) as? android.app.UiModeManager)?.contrast?.let { it > 0f } == true

/**
 * The brand palette re-tinted from the wallpaper (Material You). Every app token maps to an M3
 * role of the dynamic scheme, so the hand-drawn surfaces (cards, timeline, chips) follow along with
 * the Material components. Status colours and speaker hues are theme-independent and unchanged.
 */
@androidx.annotation.RequiresApi(31)
private fun dynamicPalette(context: android.content.Context, dark: Boolean): PrimeMinutesColors {
    val d = if (dark) androidx.compose.material3.dynamicDarkColorScheme(context)
        else androidx.compose.material3.dynamicLightColorScheme(context)
    val base = if (dark) DarkColors else LightColors
    return base.copy(
        Sky = d.primary,
        Indigo = d.primary,
        Slate900 = d.background,
        Slate800 = d.surfaceContainer,
        Slate700 = d.outlineVariant,
        Slate600 = d.outline,
        Slate400 = d.onSurfaceVariant,
        Slate200 = d.onSurface,
        OnBrand = d.onPrimary,
        OnBrandMuted = d.onPrimary.copy(alpha = 0.78f),
        OnBrandFaint = d.onPrimary.copy(alpha = 0.50f),
        BrandGradient = Brush.linearGradient(listOf(d.primary, d.primary)),
        Slate900Grad = Brush.verticalGradient(listOf(d.background, d.background)),
        PanelSurface = d.surfaceContainerLow,
        InsetSurface = d.surfaceContainerHigh,
        Hairline = d.outlineVariant,
        ActiveTint = d.primary.copy(alpha = 0.12f),
        ActiveBar = d.primary,
        OnSky = d.onPrimary,
        AccentWash = d.primary.copy(alpha = 0.12f),
        AccentMuted = d.tertiary,
        ErrorText = d.error,
    )
}

/** The app-wide text scale (over the system font size) and how to change it live. */
data class FontScaleController(val scale: Float, val set: (Float) -> Unit)

val LocalFontScaleController = staticCompositionLocalOf { FontScaleController(1f) {} }

/**
 * Semantic color for the pipeline status pill, from TYPED state — not by matching English keywords
 * in the localized status text (that left every pill Neutral in fr/zh-rTW). Red on error, Info while
 * a run is in flight, Success once a transcript exists and the run is idle, Neutral otherwise.
 */
fun statusColor(running: Boolean, transcriptReady: Boolean, isError: Boolean): Color = when {
    isError -> PrimeMinutesPalette.Red
    running -> PrimeMinutesPalette.Info
    transcriptReady -> PrimeMinutesPalette.Success
    else -> PrimeMinutesPalette.Neutral
}

private fun schemeFor(pal: PrimeMinutesColors): ColorScheme {
    val base = if (pal.isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = pal.Indigo,
        onPrimary = pal.Slate900,
        secondary = pal.Sky,
        onSecondary = pal.Slate900,
        background = pal.Slate900,
        onBackground = pal.Slate200,
        surface = pal.Slate800,
        onSurface = pal.Slate200,
        // Dialogs, menus and sheets read these (M3 default is a lavender tint that clashes with the palette).
        surfaceContainerLowest = pal.Slate800,
        surfaceContainerLow = pal.Slate800,
        surfaceContainer = pal.Slate800,
        surfaceContainerHigh = pal.Slate800,
        surfaceContainerHighest = pal.Slate800,
        inverseSurface = pal.Slate200,
        inverseOnSurface = pal.Slate900,
        inversePrimary = if (pal.isDark) pal.Sky else androidx.compose.ui.graphics.Color(0xFF9CC2FF),   // snackbar action: light on the dark bar
        surfaceTint = androidx.compose.ui.graphics.Color.Transparent,
        surfaceVariant = pal.Slate700,
        onSurfaceVariant = pal.Slate400,
        // Tonal roles follow the Sky palette per theme — never the M3 lavender default, which
        // clashes with the deep-blue / white / paper grounds. On-tonal ink is the theme's
        // primary text (Slate200, ~13:1 on the wash in every theme).
        secondaryContainer = pal.AccentWash,
        onSecondaryContainer = pal.Slate200,
        tertiary = pal.AccentMuted,
        onTertiary = pal.Slate900,
        tertiaryContainer = pal.AccentWash,
        onTertiaryContainer = pal.Slate200,
        error = pal.ErrorText,
        onError = pal.Slate900,
        outline = pal.Slate600,
    )
}

/**
 * Spacing scale — the 8pt grid the whole app composes from. All layout paddings, gaps
 * (`spacedBy`), `Spacer` ticks and `contentPadding` use these; raw dp literals in layout
 * position are rhythm drift. Sizing roles (touch targets, icon sizes, dividers, fixed widths,
 * offsets, elevation) keep plain dp — they are geometry, not rhythm.
 *
 * Values stay fixed dp (Compose `dp` already scales with screen density; only fonts follow the
 * user's font scale, which [PrimeMinutesTheme] applies via typography).
 */
object Spacing {
    val xxs = 2.dp
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
}

/**
 * Radius tokens — every radius in the app maps onto the existing M3 shape scale in
 * [PrimeMinutesShapes], so one edit changes the whole shape language:
 *
 * Call sites keep reading `MaterialTheme.shapes.*` (a composable-free lookup); these
 * aliases exist so the shape language has pronounceable names in code review:
 *
 * | Alias      | Shape slot    | Radius | Use                                     |
 * |------------|---------------|--------|-----------------------------------------|
 * | Chip       | `extraSmall`  | 8.dp   | chips, tags, thumbnails, rails          |
 * | Card       | `small`       | 10.dp  | inset cards, input containers           |
 * | Dialog     | `medium`      | 12.dp  | dialogs, buttons, tiles                 |
 * | Sheet      | `large`       | 16.dp  | sheets, panels, banners                 |
 * | Pill       | `CircleShape` | —      | pills, dots, avatars, toggle thumbs     |
 *
 * `extraLarge` keeps the M3 default 28.dp: nothing in the app used a hardcoded 28.dp, and
 * drifting from the spec default would break M3 shape monotonicity for zero gain.
 * Hairline 1–3.dp radii (progress rails, dividers' end caps) are geometry, not shape language,
 * and stay raw dp at the call site.
 *
 * NOTE: `MaterialTheme.shapes.*` is @Composable, so it cannot back a top-level `val`. Keep
 * these as plain dp and construct shapes at the call site via `MaterialTheme.shapes.*`.
 */
/** Five tiers: 4 / 6 / 12 / 16 / 24 (plus pills). */
object Radius {
    /** Speaker / note-type tag. */
    val Tag = 4.dp
    val Chip = 6.dp
    val Card = 12.dp
    val Dialog = 16.dp
    /** Grouped block: the queue bar, a settings group. */
    val Group = 16.dp
    val Sheet = 16.dp
    /** Bottom sheet top corners. */
    val BottomSheet = 24.dp
}

private val PrimeMinutesShapes = Shapes(
    extraSmall = RoundedCornerShape(Radius.Chip),
    small = RoundedCornerShape(Radius.Card),
    medium = RoundedCornerShape(Radius.Dialog),
    large = RoundedCornerShape(Radius.Group),
    // M3 bottom sheets and dialogs read extraLarge: 24 dp per the redesign.
    extraLarge = RoundedCornerShape(Radius.BottomSheet),
)

@Composable
private fun rememberReducedMotion(): Boolean {
    val resolver = LocalView.current.context.contentResolver
    fun read() = android.provider.Settings.Global.getFloat(resolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    val reduced = androidx.compose.runtime.produceState(read(), resolver) {
        val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { value = read() }
        }
        resolver.registerContentObserver(android.provider.Settings.Global.getUriFor(android.provider.Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        awaitDispose { resolver.unregisterContentObserver(observer) }
    }
    return reduced.value
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun PrimeMinutesTheme(themeMode: ThemeMode = ThemeMode.AUTO, fontScale: Float = 1f, dynamicColor: Boolean = false,
                      /** BCP-47 tag of the Han script of generated text: picks the CJK glyph forms even under an English UI. */
                      hanLang: String = "zh-Hant-TW", content: @Composable () -> Unit) {
    val dark = when (themeMode) {
        ThemeMode.AUTO -> isSystemInDarkTheme()
        ThemeMode.DARK -> true
        else -> false
    }
    val view = LocalView.current
    val context = view.context
    // Wallpaper colours: opt-in, Android 12+, never on e-ink (flat black ink is the point) nor under
    // the system high-contrast setting (the brand palette is the tuned-contrast one).
    val useDynamic = dynamicColor && dynamicColorSupported && themeMode != ThemeMode.EINK &&
        !view.isInEditMode && !systemHighContrast(context)
    val pal = remember(themeMode, dark, useDynamic, androidx.compose.ui.platform.LocalConfiguration.current) {
        when {
            themeMode == ThemeMode.EINK -> EinkColors
            useDynamic && android.os.Build.VERSION.SDK_INT >= 31 -> dynamicPalette(context, dark)
            dark -> DarkColors
            else -> LightColors
        }
    }
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            // Edge to edge (MainActivity.enableEdgeToEdge): the bars are transparent and show the
            // screen behind them, so only the icon colour follows the palette. No contrast scrim on
            // the 3-button bar: it is a grey veil on e-ink and on the high-contrast palettes.
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                window.isNavigationBarContrastEnforced = false
                window.isStatusBarContrastEnforced = false
            }
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !pal.isDark
                isAppearanceLightNavigationBars = !pal.isDark
            }
        }
    }
    val reducedMotion = rememberReducedMotion()
    val motionPal = remember(pal, reducedMotion) { if (reducedMotion) pal.copy(reducedMotion = true) else pal }
    CompositionLocalProvider(LocalPrimeMinutesPalette provides motionPal) {
        // Ripples fade over several frames and leave grey ghost smears on e-ink — kill them there
        // (taps then register instantly, no ghosting). Other themes keep the normal ripple.
        // One call site for every theme: branching here moved the whole app to another place in the
        // composition, so entering or leaving e-ink reset all screen state (the open settings sheet
        // closed, an open session went back to the library).
        // The text-size setting scales the typography, not LocalDensity: dialogs and sheets open in their
        // own windows, which re-provide the window's density but inherit the MaterialTheme.
        val base = androidx.compose.material3.Typography()
        val typography = remember(fontScale, hanLang) {
            (if (fontScale == 1f) base else base.scaled(fontScale)).localized(androidx.compose.ui.text.intl.LocaleList(hanLang))
        }
        MaterialTheme(colorScheme = schemeFor(pal), shapes = PrimeMinutesShapes, typography = typography) {
            val ripple = androidx.compose.material3.LocalRippleConfiguration.current
            CompositionLocalProvider(
                androidx.compose.material3.LocalRippleConfiguration provides (if (themeMode == ThemeMode.EINK) null else ripple),
                content = content,
            )
        }
    }
}

/**
 * Semantic type roles — the three places the audit found hardcoded sizes. Each derives from
 * an M3 type slot (so the user's font scale, applied to the whole [androidx.compose.material3.Typography]
 * in [PrimeMinutesTheme], flows through automatically) with a size floor so the role's intent
 * survives even if the M3 default drifts:
 *
 * | Role            | Base slot      | Intent                                        |
 * |-----------------|----------------|-----------------------------------------------|
 * | `timer`         | `displayLarge` | capture timer digits: tabular, across-a-table |
 * | `transcriptBody`| `bodyLarge`    | boundary-tap transcript: generous line height |
 * | `sectionTitle`  | `titleMedium`  | section headers over grouped content          |
 */
object TypeRole {
    /** Large title (library 「會議」): 30/700. */
    @androidx.compose.runtime.Composable
    fun largeTitle(): androidx.compose.ui.text.TextStyle = scaledFixed(30f, 36f, androidx.compose.ui.text.font.FontWeight.Bold)

    /** Meeting title: 21/700. */
    @androidx.compose.runtime.Composable
    fun meetingTitle(): androidx.compose.ui.text.TextStyle = scaledFixed(21f, 28f, androidx.compose.ui.text.font.FontWeight.Bold)

    /** Row title: 15.5/600 (max 2 lines at the call site). */
    @androidx.compose.runtime.Composable
    fun rowTitle(): androidx.compose.ui.text.TextStyle = scaledFixed(15.5f, 22f, androidx.compose.ui.text.font.FontWeight.SemiBold)

    /** Reading body: 15.5/400, line height 1.8. */
    @androidx.compose.runtime.Composable
    fun readingBody(): androidx.compose.ui.text.TextStyle = scaledFixed(15.5f, 27.9f, androidx.compose.ui.text.font.FontWeight.Normal)

    /** Meta line: 12.5/400. */
    @androidx.compose.runtime.Composable
    fun meta(): androidx.compose.ui.text.TextStyle = scaledFixed(12.5f, 17f, androidx.compose.ui.text.font.FontWeight.Normal)

    /** Group header (date groups, settings groups): 12.5/600, tracking .6. */
    @androidx.compose.runtime.Composable
    fun groupHeader(): androidx.compose.ui.text.TextStyle = scaledFixed(12.5f, 17f, androidx.compose.ui.text.font.FontWeight.SemiBold)
        .copy(letterSpacing = androidx.compose.ui.unit.TextUnit(0.6f, androidx.compose.ui.unit.TextUnitType.Sp))

    /** Sizes follow the in-app text scale: it is folded into bodyLarge (16 sp at 1×). */
    @androidx.compose.runtime.Composable
    private fun scaledFixed(size: Float, line: Float, w: androidx.compose.ui.text.font.FontWeight): androidx.compose.ui.text.TextStyle {
        val k = androidx.compose.material3.MaterialTheme.typography.bodyLarge.fontSize.value / 16f
        return androidx.compose.material3.MaterialTheme.typography.bodyLarge.copy(
            fontSize = androidx.compose.ui.unit.TextUnit(size * k, androidx.compose.ui.unit.TextUnitType.Sp),
            lineHeight = androidx.compose.ui.unit.TextUnit(line * k, androidx.compose.ui.unit.TextUnitType.Sp),
            fontWeight = w,
        )
    }

    /** Capture timer — tabular monospace digits sized to the display slot. */
    @androidx.compose.runtime.Composable
    fun timer(): androidx.compose.ui.text.TextStyle =
        androidx.compose.material3.MaterialTheme.typography.displayLarge.copy(
            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
        )

    /** Boundary-editor transcript body — body slot with a roomy line height for tap targeting. */
    @androidx.compose.runtime.Composable
    fun transcriptBody(): androidx.compose.ui.text.TextStyle =
        androidx.compose.material3.MaterialTheme.typography.bodyLarge.copy(
            lineHeight = androidx.compose.material3.MaterialTheme.typography.bodyLarge.lineHeight * 2.5f,
        )

    /** Section title — title slot for headers over grouped content. */
    @androidx.compose.runtime.Composable
    fun sectionTitle(): androidx.compose.ui.text.TextStyle =
        androidx.compose.material3.MaterialTheme.typography.titleMedium.copy(
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
        )
}

/**
 * Central e-ink derivations — every per-screen `if (pal.isEink)` branch that picks a fill or
 * decides motion should read one of these, so the e-paper policy lives in one place:
 * solid fills (no translucent wash that bands on e-paper), static indicators (no animation
 * that ghosts), full-strength ink for status glyphs.
 */
object EinkPolicy {
    /** Fill for a selected segment / chip: solid accent on e-ink, the translucent wash elsewhere. */
    @androidx.compose.runtime.Composable
    fun selectedFill(pal: PrimeMinutesColors): androidx.compose.ui.graphics.Color =
        if (pal.isEink) pal.Sky else pal.AccentWash

    /** Ink drawn on [selectedFill]: white on the solid e-ink accent, the accent itself on the wash. */
    @androidx.compose.runtime.Composable
    fun selectedInk(pal: PrimeMinutesColors): androidx.compose.ui.graphics.Color =
        if (pal.isEink) androidx.compose.ui.graphics.Color.White else pal.Sky

    /** Whether continuous motion (pulses, spinners, fades) is allowed — never on e-ink nor with animations removed. */
    fun motionAllowed(pal: PrimeMinutesColors): Boolean = !pal.isEink && !pal.reducedMotion
}

/**
 * Motion tokens — the M3 duration ladder at one source of truth (durations in ms). Pair with
 * M3 easing (`short*` → FastOutSlowIn, `medium*` → Emphasized); call sites gate on
 * [EinkPolicy.motionAllowed], which covers e-ink and `ANIMATOR_DURATION_SCALE == 0` (read once, by the theme).
 */
object Motion {
    const val short1 = 50
    const val short2 = 100
    const val short3 = 150
    const val short4 = 200
    const val medium1 = 250
    const val medium2 = 300
    const val medium3 = 350
    const val medium4 = 400
}

private fun androidx.compose.ui.text.TextStyle.scaled(f: Float) = copy(
    fontSize = fontSize * f,
    lineHeight = lineHeight * f,
)

private fun androidx.compose.material3.Typography.scaled(f: Float) = copy(
    displayLarge = displayLarge.scaled(f), displayMedium = displayMedium.scaled(f), displaySmall = displaySmall.scaled(f),
    headlineLarge = headlineLarge.scaled(f), headlineMedium = headlineMedium.scaled(f), headlineSmall = headlineSmall.scaled(f),
    titleLarge = titleLarge.scaled(f), titleMedium = titleMedium.scaled(f), titleSmall = titleSmall.scaled(f),
    bodyLarge = bodyLarge.scaled(f), bodyMedium = bodyMedium.scaled(f), bodySmall = bodySmall.scaled(f),
    labelLarge = labelLarge.scaled(f), labelMedium = labelMedium.scaled(f), labelSmall = labelSmall.scaled(f),
)

private fun androidx.compose.material3.Typography.localized(l: androidx.compose.ui.text.intl.LocaleList): androidx.compose.material3.Typography {
    fun androidx.compose.ui.text.TextStyle.l() = copy(localeList = l)
    return copy(
        displayLarge = displayLarge.l(), displayMedium = displayMedium.l(), displaySmall = displaySmall.l(),
        headlineLarge = headlineLarge.l(), headlineMedium = headlineMedium.l(), headlineSmall = headlineSmall.l(),
        titleLarge = titleLarge.l(), titleMedium = titleMedium.l(), titleSmall = titleSmall.l(),
        bodyLarge = bodyLarge.l(), bodyMedium = bodyMedium.l(), bodySmall = bodySmall.l(),
        labelLarge = labelLarge.l(), labelMedium = labelMedium.l(), labelSmall = labelSmall.l(),
    )
}
