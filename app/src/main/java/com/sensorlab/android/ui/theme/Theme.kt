package com.sensorlab.android.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * UI V2 extended palette ("Aurora").
 *
 * Kept separate from MaterialTheme.colorScheme so data-visualisation colours stay stable
 * across light/dark switching. New V2 fields (canvas / card gradients / aurora glows) are
 * additive; all V1 fields remain for source compatibility.
 */
data class LabColors(
    val chart: List<Color>,
    val grid: Color,
    val axis: Color,
    val ok: Color,
    val warn: Color,
    val bad: Color,
    val idle: Color,
    val accent: Color,
    val info: Color,
    val violet: Color,
    val surfaceAlt: Color,
    val surfaceHigh: Color,
    val hairline: Color,
    val monoText: Color,
    val heroStart: Color,
    val heroEnd: Color,
    val scrim: Color,
    // ---- V2 additions ----
    val canvasTop: Color,
    val canvasBottom: Color,
    val auroraMint: Color,
    val auroraIndigo: Color,
    val auroraRose: Color,
    val cardTop: Color,
    val cardBottom: Color,
    val glassBorder: Color,
    val heroGlow: Color,
    val navSurface: Color,
    val textTertiary: Color,
    val primaryGradientStart: Color,
    val primaryGradientEnd: Color,
    val shimmer: Color,
) {
    /** Backward compatible alias used by the V1.0 charts written before the redesign. */
    val chartSeries: List<Color> get() = chart
}

/** Old palette type name kept as an alias so pre-redesign screens keep compiling. */
typealias LabExtraColors = LabColors

private val darkLab = LabColors(
    chart = listOf(
        Color(0xFF5FF3C8), // mint
        Color(0xFF57C7FF), // cyan
        Color(0xFFB49CFF), // violet
        Color(0xFFFFC670), // amber
        Color(0xFFFF7A8A), // rose
    ),
    grid = Color(0xFF1B2838),
    axis = Color(0xFF6F8199),
    ok = Color(0xFF5FF3C8),
    warn = Color(0xFFFFC670),
    bad = Color(0xFFFF7A8A),
    idle = Color(0xFF7D8CA6),
    accent = Color(0xFF57C7FF),
    info = Color(0xFF57C7FF),
    violet = Color(0xFFB49CFF),
    surfaceAlt = Color(0xFF121A24),
    surfaceHigh = Color(0xFF16202C),
    hairline = Color(0xFF223043),
    monoText = Color(0xFFE6EEFB),
    heroStart = Color(0xFF12352C),
    heroEnd = Color(0xFF0C1218),
    scrim = Color(0xCC05080D),
    canvasTop = Color(0xFF05070B),
    canvasBottom = Color(0xFF0A0E13),
    auroraMint = Color(0xFF5FF3C8),
    auroraIndigo = Color(0xFF6D7CFF),
    auroraRose = Color(0xFFFF7AC6),
    cardTop = Color(0xFF101720),
    cardBottom = Color(0xFF0C121A),
    glassBorder = Color(0xFF2A3A50),
    heroGlow = Color(0xFF5FF3C8),
    navSurface = Color(0xFF0D141D),
    textTertiary = Color(0xFF5D6E85),
    primaryGradientStart = Color(0xFFABC1FF),
    primaryGradientEnd = Color(0xFFABC1FF),
    shimmer = Color(0xFF1A2533),
)

private val lightLab = LabColors(
    chart = listOf(
        Color(0xFF0E8F6B),
        Color(0xFF1673C9),
        Color(0xFF6A4CF5),
        Color(0xFFB26A00),
        Color(0xFFC43D4F),
    ),
    grid = Color(0xFFE1E8F1),
    axis = Color(0xFF8496AB),
    ok = Color(0xFF0E8F6B),
    warn = Color(0xFFB26A00),
    bad = Color(0xFFC43D4F),
    idle = Color(0xFF6B7A8F),
    accent = Color(0xFF1673C9),
    info = Color(0xFF1673C9),
    violet = Color(0xFF6A4CF5),
    surfaceAlt = Color(0xFFF1F5FA),
    surfaceHigh = Color(0xFFFFFFFF),
    hairline = Color(0xFFE3E9F2),
    monoText = Color(0xFF0E1722),
    heroStart = Color(0xFFE8FFF7),
    heroEnd = Color(0xFFEAF2FF),
    scrim = Color(0xB3FFFFFF),
    canvasTop = Color(0xFFF4F6F9),
    canvasBottom = Color(0xFFEDF2F8),
    auroraMint = Color(0xFF34D3A6),
    auroraIndigo = Color(0xFF7D8CFF),
    auroraRose = Color(0xFFFF9AD1),
    cardTop = Color(0xFFFFFFFF),
    cardBottom = Color(0xFFFAFCFF),
    glassBorder = Color(0xFFE0E7F1),
    heroGlow = Color(0xFF34D3A6),
    navSurface = Color(0xFFFBFDFF),
    textTertiary = Color(0xFF8A98AC),
    primaryGradientStart = Color(0xFF3155B5),
    primaryGradientEnd = Color(0xFF3155B5),
    shimmer = Color(0xFFEDF1F7),
)

val LocalLabColors = staticCompositionLocalOf { darkLab }

private val darkScheme = darkColorScheme(
    primary = Color(0xFFABC1FF),
    onPrimary = Color(0xFF132855),
    primaryContainer = Color(0xFF25375D),
    onPrimaryContainer = Color(0xFFE0E9FF),
    secondary = Color(0xFF57C7FF),
    onSecondary = Color(0xFF03121A),
    secondaryContainer = Color(0xFF122E3C),
    onSecondaryContainer = Color(0xFFBDE7FB),
    tertiary = Color(0xFFB49CFF),
    background = Color(0xFF05070B),
    onBackground = Color(0xFFF2F6FF),
    surface = Color(0xFF0D131B),
    onSurface = Color(0xFFF2F6FF),
    surfaceVariant = Color(0xFF121A24),
    onSurfaceVariant = Color(0xFF8FA1B8),
    surfaceContainer = Color(0xFF0D131B),
    surfaceContainerHigh = Color(0xFF121A24),
    surfaceContainerHighest = Color(0xFF16202C),
    error = Color(0xFFFF7A8A),
    onError = Color(0xFF1A0505),
    outline = Color(0xFF2A3A50),
    outlineVariant = Color(0xFF1F2C3C),
)

private val lightScheme = lightColorScheme(
    primary = Color(0xFF3155B5),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDEE7FF),
    onPrimaryContainer = Color(0xFF142951),
    secondary = Color(0xFF1673C9),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCEBFB),
    onSecondaryContainer = Color(0xFF00243F),
    tertiary = Color(0xFF6A4CF5),
    background = Color(0xFFF4F6F9),
    onBackground = Color(0xFF0E1722),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0E1722),
    surfaceVariant = Color(0xFFF1F5FA),
    onSurfaceVariant = Color(0xFF607089),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFF7FAFD),
    surfaceContainerHighest = Color(0xFFEFF4FA),
    error = Color(0xFFC43D4F),
    onError = Color.White,
    outline = Color(0xFFCBD8E6),
    outlineVariant = Color(0xFFE2E9F2),
)

private val labTypography = Typography().let { base ->
    base.copy(
        displayLarge = TextStyle(fontSize = 52.sp, lineHeight = 56.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-1.8).sp),
        displayMedium = TextStyle(fontSize = 42.sp, lineHeight = 46.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-1.2).sp),
        displaySmall = TextStyle(fontSize = 34.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.8).sp),
        headlineLarge = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
        headlineMedium = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
        headlineSmall = TextStyle(fontSize = 19.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold),
        titleLarge = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
        titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
        titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold),
        bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
        bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
        bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 18.sp),
        labelLarge = TextStyle(fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp),
        labelMedium = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp),
        labelSmall = TextStyle(fontSize = 10.5.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp),
    )
}

/** Monospace styles for numerical readouts: digits must not jitter while updating. */
object LabType {
    val hero = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 46.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-1.5).sp)
    val monoDisplay = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.8).sp)
    val monoLarge = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 24.sp, fontWeight = FontWeight.Medium, letterSpacing = (-0.5).sp)
    val monoBig = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 20.sp, fontWeight = FontWeight.Medium)
    val mono = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    val monoSmall = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp)
    val monoMicro = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 9.5.sp)
    val monoLabel = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 10.sp, letterSpacing = 0.8.sp)
    /** Uppercase tracking label for field names ("eyebrow"). */
    val eyebrow = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp)
}

@Composable
fun AndroidSensorLabTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val lab = if (darkTheme) darkLab else lightLab
    CompositionLocalProvider(LocalLabColors provides lab) {
        MaterialTheme(
            colorScheme = if (darkTheme) darkScheme else lightScheme,
            typography = labTypography,
            content = content,
        )
    }
}

enum class AppAppearance(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
}

data class AppearanceSettings(val selected: AppAppearance, val select: (AppAppearance) -> Unit)

val LocalAppearanceSettings = staticCompositionLocalOf {
    AppearanceSettings(AppAppearance.SYSTEM) {}
}

/** Convenience accessor used across screens. */
@Composable
fun labColors(): LabColors = LocalLabColors.current

/** Primary button / selected-tab gradient. */
@Composable
fun labPrimaryBrush(): Brush {
    val c = LocalLabColors.current
    return Brush.linearGradient(listOf(c.primaryGradientStart, c.primaryGradientEnd))
}

/** Card surface gradient (subtle vertical depth). */
@Composable
fun labCardBrush(): Brush {
    val c = LocalLabColors.current
    return Brush.verticalGradient(listOf(c.cardTop, c.cardBottom))
}

/** Hero surface gradient with a mint glow anchor. */
@Composable
fun labHeroBrush(): Brush {
    val c = LocalLabColors.current
    return Brush.linearGradient(listOf(c.heroStart, c.heroEnd))
}
