package com.camhub.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camhub.app.resources.Res
import com.camhub.app.resources.dm_sans_400
import com.camhub.app.resources.dm_sans_500
import com.camhub.app.resources.dm_sans_600
import com.camhub.app.resources.dm_sans_700
import com.camhub.app.resources.ibm_plex_sans_arabic_400
import com.camhub.app.resources.ibm_plex_sans_arabic_500
import com.camhub.app.resources.ibm_plex_sans_arabic_600
import com.camhub.app.resources.ibm_plex_sans_arabic_700
import com.camhub.app.resources.jetbrains_mono_400
import com.camhub.app.resources.jetbrains_mono_500
import com.camhub.app.resources.jetbrains_mono_700
import com.camhub.app.resources.plus_jakarta_sans_500
import com.camhub.app.resources.plus_jakarta_sans_600
import com.camhub.app.resources.plus_jakarta_sans_700
import org.jetbrains.compose.resources.Font

/** Accent palette (dark-mode values of the reference design's --hc-* tokens). */
object HomeColors {
    val Cyan = Color(0xFF4FD8EB)
    val Violet = Color(0xFF8B7CF6)
    val Amber = Color(0xFFFFB74D)
    val Mint = Color(0xFF5BE3A8)
    val Coral = Color(0xFFFF6B6B)

    val Ink = Color(0xFFE8ECF6)
    val InkMuted = Color(0xFF9AA6C2)
    val Night = Color(0xFF070B14)
    val Panel = Color(0xFF0E1422)
    val PanelRaised = Color(0xFF1A2236)
    val OnCyan = Color(0xFF00222A)
}

private val Dark = darkColorScheme(
    primary = HomeColors.Cyan,
    onPrimary = HomeColors.OnCyan,
    primaryContainer = Color(0xFF173A45),
    onPrimaryContainer = HomeColors.Cyan,
    secondary = HomeColors.Violet,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF232C3F),
    onSecondaryContainer = HomeColors.Ink,
    tertiary = HomeColors.Amber,
    onTertiary = Color(0xFF020618),
    tertiaryContainer = Color(0xFF3B2F1E),
    onTertiaryContainer = HomeColors.Amber,
    background = HomeColors.Night,
    onBackground = HomeColors.Ink,
    surface = HomeColors.Panel,
    onSurface = HomeColors.Ink,
    surfaceVariant = HomeColors.PanelRaised,
    onSurfaceVariant = HomeColors.InkMuted,
    surfaceContainerLowest = HomeColors.Night,
    surfaceContainerLow = Color(0xFF0B111D),
    surfaceContainer = HomeColors.Panel,
    surfaceContainerHigh = Color(0xFF141B2B),
    surfaceContainerHighest = HomeColors.PanelRaised,
    surfaceBright = Color(0xFF222B40),
    inverseSurface = HomeColors.Ink,
    inverseOnSurface = HomeColors.Night,
    outline = Color(0x26FFFFFF),
    outlineVariant = Color(0x14FFFFFF),
    error = HomeColors.Coral,
    onError = Color.White,
    errorContainer = Color(0xFF3D1E26),
    onErrorContainer = HomeColors.Coral,
    scrim = Color(0x99000000),
)

private val Light = lightColorScheme(
    primary = Color(0xFF006A7A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD5EEF2),
    onPrimaryContainer = Color(0xFF004E5A),
    secondary = Color(0xFF5B4CC4),
    secondaryContainer = Color(0xFFE2E8F0),
    onSecondaryContainer = Color(0xFF0F172B),
    tertiary = Color(0xFFB26A00),
    background = Color(0xFFF1F5F9),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE2E8F0),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF8FAFC),
    surfaceContainer = Color(0xFFF8FAFC),
    surfaceContainerHigh = Color(0xFFF1F5F9),
    surfaceContainerHighest = Color(0xFFE2E8F0),
    onSurface = Color(0xFF0F172B),
    onSurfaceVariant = Color(0xFF62748E),
    outline = Color(0x1F111827),
    outlineVariant = Color(0x12111827),
    error = Color(0xFFD32F2F),
)

/** rounded-lg (8) · rounded-xl (12) · rounded-2xl (16) · sheets (24). */
val HomeShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

@Immutable
data class HomeFonts(val display: FontFamily, val body: FontFamily, val mono: FontFamily)

val LocalHomeFonts = staticCompositionLocalOf { HomeFonts(FontFamily.SansSerif, FontFamily.SansSerif, FontFamily.Monospace) }

/** JetBrains Mono — numbers, metrics, IPs and versions ("4 / 8", "1.30 kW", "192.168.1.41"). */
val mono: FontFamily
    @Composable @ReadOnlyComposable get() = LocalHomeFonts.current.mono

/** Plus Jakarta Sans (IBM Plex Sans Arabic in Arabic) — headings. */
val display: FontFamily
    @Composable @ReadOnlyComposable get() = LocalHomeFonts.current.display

@Composable
private fun rememberHomeFonts(arabic: Boolean): HomeFonts {
    val jakarta = FontFamily(
        Font(Res.font.plus_jakarta_sans_500, FontWeight.Medium),
        Font(Res.font.plus_jakarta_sans_600, FontWeight.SemiBold),
        Font(Res.font.plus_jakarta_sans_700, FontWeight.Bold),
        Font(Res.font.plus_jakarta_sans_700, FontWeight.ExtraBold),
    )
    val dmSans = FontFamily(
        Font(Res.font.dm_sans_400, FontWeight.Normal),
        Font(Res.font.dm_sans_500, FontWeight.Medium),
        Font(Res.font.dm_sans_600, FontWeight.SemiBold),
        Font(Res.font.dm_sans_700, FontWeight.Bold),
        Font(Res.font.dm_sans_700, FontWeight.ExtraBold),
    )
    val plexArabic = FontFamily(
        Font(Res.font.ibm_plex_sans_arabic_400, FontWeight.Light),
        Font(Res.font.ibm_plex_sans_arabic_400, FontWeight.Normal),
        Font(Res.font.ibm_plex_sans_arabic_500, FontWeight.Medium),
        Font(Res.font.ibm_plex_sans_arabic_600, FontWeight.SemiBold),
        Font(Res.font.ibm_plex_sans_arabic_700, FontWeight.Bold),
    )
    val jetbrains = FontFamily(
        Font(Res.font.jetbrains_mono_400, FontWeight.Normal),
        Font(Res.font.jetbrains_mono_500, FontWeight.Medium),
        Font(Res.font.jetbrains_mono_700, FontWeight.SemiBold),
        Font(Res.font.jetbrains_mono_700, FontWeight.Bold),
    )
    return remember(arabic, jakarta, dmSans, plexArabic, jetbrains) {
        if (arabic) HomeFonts(plexArabic, plexArabic, jetbrains) else HomeFonts(jakarta, dmSans, jetbrains)
    }
}

private fun homeTypography(f: HomeFonts): Typography {
    val base = Typography()
    fun TextStyle.d(size: Int, line: Int, w: FontWeight, track: Double = -0.2) =
        copy(fontFamily = f.display, fontSize = size.sp, lineHeight = line.sp, fontWeight = w, letterSpacing = track.sp)
    fun TextStyle.b(size: Int, line: Int, w: FontWeight, track: Double = 0.0) =
        copy(fontFamily = f.body, fontSize = size.sp, lineHeight = line.sp, fontWeight = w, letterSpacing = track.sp)
    return Typography(
        displayLarge = base.displayLarge.d(52, 60, FontWeight.Bold, -1.0),
        displayMedium = base.displayMedium.d(42, 50, FontWeight.Bold, -0.8),
        displaySmall = base.displaySmall.d(34, 42, FontWeight.Bold, -0.6),
        headlineLarge = base.headlineLarge.d(30, 38, FontWeight.Bold, -0.6),
        headlineMedium = base.headlineMedium.d(26, 34, FontWeight.Bold, -0.5),
        headlineSmall = base.headlineSmall.d(24, 32, FontWeight.Bold, -0.4),
        titleLarge = base.titleLarge.d(20, 28, FontWeight.SemiBold, -0.3),
        titleMedium = base.titleMedium.d(16, 24, FontWeight.SemiBold, -0.2),
        titleSmall = base.titleSmall.d(15, 22, FontWeight.SemiBold, -0.2),
        bodyLarge = base.bodyLarge.b(15, 22, FontWeight.Normal),
        bodyMedium = base.bodyMedium.b(14, 20, FontWeight.Normal),
        bodySmall = base.bodySmall.b(12, 17, FontWeight.Normal),
        labelLarge = base.labelLarge.b(13, 18, FontWeight.Medium),
        labelMedium = base.labelMedium.b(12, 16, FontWeight.Medium),
        labelSmall = base.labelSmall.b(11, 15, FontWeight.Medium),
    )
}

@Immutable
data class GlassStyle(
    val fill: Color,
    val fillStrong: Color,
    val border: Color,
    val borderStrong: Color,
    /** Hairline used for dividers inside cards (border-white/8). */
    val divider: Color,
    /** Segmented-control / input wells (bg-white/6). */
    val well: Color,
    /** Selected segment (bg-[#1A2236]). */
    val wellSelected: Color,
    val background: Brush,
)

val LocalGlass = staticCompositionLocalOf {
    GlassStyle(Color.Transparent, Color.Transparent, Color.Transparent, Color.Transparent, Color.Transparent, Color.Transparent, Color.Transparent,
        Brush.verticalGradient(listOf(Color.Black, Color.Black)))
}

fun glassStyle(dark: Boolean) = if (dark) GlassStyle(
    fill = Color(0xAD0E1422),
    fillStrong = Color(0xE00E1422),
    border = Color.White.copy(alpha = 0.10f),
    borderStrong = Color.White.copy(alpha = 0.12f),
    divider = Color.White.copy(alpha = 0.08f),
    well = Color.White.copy(alpha = 0.06f),
    wellSelected = HomeColors.PanelRaised,
    background = Brush.linearGradient(listOf(Color(0xFF232A3A), Color(0xFF1E2433), Color(0xFF28243E))),
) else GlassStyle(
    fill = Color(0xB8FFFFFF),
    fillStrong = Color(0xE6FFFFFF),
    border = Color(0x12111827),
    borderStrong = Color(0x1A111827),
    divider = Color(0x1A111827),
    well = Color(0xB3E2E8F0),
    wellSelected = Color.White,
    background = Brush.linearGradient(listOf(Color(0xFFE6F3FF), Color(0xFFF1F5F9), Color(0xFFEFF0FB))),
)

@Composable
fun CamHubTheme(dark: Boolean, arabic: Boolean = false, content: @Composable () -> Unit) {
    val fonts = rememberHomeFonts(arabic)
    val typography = remember(fonts) { homeTypography(fonts) }
    CompositionLocalProvider(LocalHomeFonts provides fonts) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, typography = typography, shapes = HomeShapes, content = content)
    }
}
