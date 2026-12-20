// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import uk.jj.vigil.core.ThemeChoice

/** Colours with a fixed meaning that Material's scheme has no slot for. */
@Immutable
data class VigilExtras(
    val recording: Color,
    val warning: Color,
    val ok: Color,
    val scrim: Color,
)

val LocalVigilExtras = staticCompositionLocalOf {
    VigilExtras(Color(0xFFFF4D4F), Color(0xFFF5B94C), Color(0xFF4FD1A5), Color(0xB3000000))
}

private val DarkBase = darkColorScheme(
    primary = Color(0xFF4FD1A5),
    onPrimary = Color(0xFF00382A),
    primaryContainer = Color(0xFF0F3D30),
    onPrimaryContainer = Color(0xFFA8F0D6),
    secondary = Color(0xFF8FB8FF),
    onSecondary = Color(0xFF002E6A),
    secondaryContainer = Color(0xFF17304F),
    onSecondaryContainer = Color(0xFFD5E3FF),
    tertiary = Color(0xFFF5B94C),
    onTertiary = Color(0xFF402D00),
    tertiaryContainer = Color(0xFF4A3608),
    onTertiaryContainer = Color(0xFFFFDFA3),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF4A0008),
    errorContainer = Color(0xFF5C1217),
    onErrorContainer = Color(0xFFFFDAD9),
    background = Color(0xFF0B0D10),
    onBackground = Color(0xFFECEFF3),
    surface = Color(0xFF0B0D10),
    onSurface = Color(0xFFECEFF3),
    surfaceVariant = Color(0xFF1B2028),
    onSurfaceVariant = Color(0xFF9AA4B2),
    surfaceContainerLowest = Color(0xFF07090B),
    surfaceContainerLow = Color(0xFF111418),
    surfaceContainer = Color(0xFF151920),
    surfaceContainerHigh = Color(0xFF1B2028),
    surfaceContainerHighest = Color(0xFF222833),
    outline = Color(0xFF3A4350),
    outlineVariant = Color(0xFF232A33),
    scrim = Color(0xFF000000),
)

private val LightBase = lightColorScheme(
    primary = Color(0xFF006C51),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFBFF3DF),
    onPrimaryContainer = Color(0xFF002117),
    secondary = Color(0xFF2B5CA8),
    tertiary = Color(0xFF7A5900),
    error = Color(0xFFBA1A1A),
    background = Color(0xFFF6F8FA),
    onBackground = Color(0xFF14181D),
    surface = Color(0xFFF6F8FA),
    onSurface = Color(0xFF14181D),
    surfaceVariant = Color(0xFFE3E8EE),
    onSurfaceVariant = Color(0xFF4C5664),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFEFF2F6),
    surfaceContainerHighest = Color(0xFFE6EAF0),
    outline = Color(0xFF7A8594),
    outlineVariant = Color(0xFFD5DBE3),
)

private val VigilShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

private val Base = Typography()
private val VigilTypography = Typography(
    displaySmall = Base.displaySmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp),
    headlineLarge = Base.headlineLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    headlineMedium = Base.headlineMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
    headlineSmall = Base.headlineSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleLarge = Base.titleLarge.copy(fontWeight = FontWeight.SemiBold),
    titleMedium = Base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    titleSmall = Base.titleSmall.copy(fontWeight = FontWeight.SemiBold),
    bodyLarge = Base.bodyLarge.copy(lineHeight = 24.sp),
    bodyMedium = Base.bodyMedium.copy(lineHeight = 21.sp),
    labelLarge = Base.labelLarge.copy(fontWeight = FontWeight.SemiBold),
    labelMedium = Base.labelMedium.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp),
    labelSmall = Base.labelSmall.copy(fontWeight = FontWeight.Medium, letterSpacing = 0.4.sp),
)

/** Numbers that should not jiggle as they change (clocks, counters). */
val MonoNumbers = TextStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)

/**
 * Vigil's look: dark by default so video stands out and the screen does not dazzle at night, with
 * accent colours taken from the phone's wallpaper where Android offers them (Android 12 and later).
 */
@Composable
fun VigilTheme(choice: ThemeChoice, content: @Composable () -> Unit) {
    val dark = when (choice) {
        ThemeChoice.DARK -> true
        ThemeChoice.LIGHT -> false
        ThemeChoice.SYSTEM -> isSystemInDarkTheme()
    }
    val context = LocalContext.current
    val scheme: ColorScheme = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val wallpaper = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        val base = if (dark) DarkBase else LightBase
        // Keep Vigil's own neutral surfaces; borrow only the accents from the wallpaper.
        base.copy(
            primary = wallpaper.primary,
            onPrimary = wallpaper.onPrimary,
            primaryContainer = wallpaper.primaryContainer,
            onPrimaryContainer = wallpaper.onPrimaryContainer,
            secondary = wallpaper.secondary,
            onSecondary = wallpaper.onSecondary,
            secondaryContainer = wallpaper.secondaryContainer,
            onSecondaryContainer = wallpaper.onSecondaryContainer,
        )
    } else {
        if (dark) DarkBase else LightBase
    }
    val extras = if (dark) {
        VigilExtras(Color(0xFFFF4D4F), Color(0xFFF5B94C), Color(0xFF4FD1A5), Color(0xB3000000))
    } else {
        VigilExtras(Color(0xFFD92D2F), Color(0xFF9A6A00), Color(0xFF007A5A), Color(0x99000000))
    }
    CompositionLocalProvider(LocalVigilExtras provides extras) {
        MaterialTheme(colorScheme = scheme, typography = VigilTypography, shapes = VigilShapes, content = content)
    }
}
