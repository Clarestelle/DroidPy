package org.droidpy.next.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import org.droidpy.next.ui.DroidPyTypography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import org.droidpy.next.ThemePreset
import androidx.compose.ui.unit.dp

@Immutable
data class DroidPyDimensions(
    val compact: androidx.compose.ui.unit.Dp = 4.dp,
    val small: androidx.compose.ui.unit.Dp = 8.dp,
    val medium: androidx.compose.ui.unit.Dp = 12.dp,
    val standard: androidx.compose.ui.unit.Dp = 16.dp,
    val roomy: androidx.compose.ui.unit.Dp = 20.dp,
    val large: androidx.compose.ui.unit.Dp = 24.dp,
    val extraLarge: androidx.compose.ui.unit.Dp = 32.dp,
    val touchTarget: androidx.compose.ui.unit.Dp = 48.dp,
    val comfortableTouchTarget: androidx.compose.ui.unit.Dp = 52.dp,
)

@Immutable
data class DroidPyMotion(
    val shortMillis: Int = 120,
    val standardMillis: Int = 220,
    val longMillis: Int = 320,
)

val DroidPySpace = DroidPyDimensions()
val DroidPyMotionTokens = DroidPyMotion()

/** Shared alpha mapping for native workspace paper surfaces. */
fun workspaceSurfaceColor(
    surface: Color,
    workspaceTransparency: Int,
    enable3dBg: Boolean,
): Color = surface.copy(
    alpha = if (enable3dBg) 1f - workspaceTransparency.coerceIn(0, 100) / 100f else 1f
)



// WCAG 2.1 contrast helpers shared by every native surface and text role.
// Callers drawing over translucent/3D surfaces should pass the *composited*
// visible background, not the uncomposited glass tint.
private fun linearChannel(value: Float): Float =
    if (value <= 0.04045f) value / 12.92f else Math.pow(((value + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()

private fun relativeLuminance(color: Color): Float =
    0.2126f * linearChannel(color.red) +
        0.7152f * linearChannel(color.green) +
        0.0722f * linearChannel(color.blue)

fun droidPyContrastRatio(foreground: Color, background: Color): Float {
    val a = relativeLuminance(foreground)
    val b = relativeLuminance(background)
    val lighter = maxOf(a, b)
    val darker = minOf(a, b)
    return (lighter + 0.05f) / (darker + 0.05f)
}

/** Returns an opaque foreground meeting the requested contrast where possible. */
fun droidPyReadableTextColor(
    background: Color,
    preferred: Color,
    minimumContrast: Float = 4.5f,
): Color {
    val bg = background.copy(alpha = 1f)
    val candidate = preferred.copy(alpha = 1f)
    if (droidPyContrastRatio(candidate, bg) >= minimumContrast) return candidate

    val black = Color.Black
    val white = Color.White
    val target = if (droidPyContrastRatio(black, bg) >= droidPyContrastRatio(white, bg)) black else white
    var low = 0f
    var high = 1f
    repeat(18) {
        val amount = (low + high) * 0.5f
        val mixed = Color(
            red = candidate.red + (target.red - candidate.red) * amount,
            green = candidate.green + (target.green - candidate.green) * amount,
            blue = candidate.blue + (target.blue - candidate.blue) * amount,
            alpha = 1f,
        )
        if (droidPyContrastRatio(mixed, bg) >= minimumContrast) high = amount else low = amount
    }
    return Color(
        red = candidate.red + (target.red - candidate.red) * high,
        green = candidate.green + (target.green - candidate.green) * high,
        blue = candidate.blue + (target.blue - candidate.blue) * high,
        alpha = 1f,
    )
}

private fun bestOnColor(background: Color): Color =
    if (droidPyContrastRatio(Color.Black, background) >= droidPyContrastRatio(Color.White, background)) {
        Color.Black
    } else {
        Color.White
    }
private val DroidPyShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

private data class ThemePalette(
    val primary: Color,
    val secondary: Color,
    val background: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val onBackground: Color,
    val onSurface: Color,
    val onSurfaceVariant: Color,
    val outline: Color,
    val dark: Boolean = false,
)

private val palettes: Map<String, ThemePalette> = ThemePreset.entries.associate { preset ->
    preset.name.lowercase() to ThemePalette(
        primary = preset.primary,
        secondary = preset.secondary,
        background = preset.background,
        surface = preset.surface,
        surfaceVariant = preset.surfaceVariant,
        onBackground = preset.onBackground,
        onSurface = preset.onSurface,
        onSurfaceVariant = preset.onSurfaceVariant,
        outline = preset.outline,
        dark = !preset.light,
    )
}

private fun paletteFor(themeId: String, systemDark: Boolean): ThemePalette =
    palettes[themeId] ?: palettes.values.first()

/** Returns whether Android system-bar icons should use a light foreground. */
fun isDroidPyDarkPalette(themeId: String): Boolean =
    palettes[themeId]?.dark ?: (themeId == "dark")

@Composable
fun DroidPyTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    themeId: String? = null,
    content: @Composable () -> Unit,
) {
    val palette = if (themeId == null) {
        paletteFor(if (darkTheme) "dark" else "light", darkTheme)
    } else {
        paletteFor(themeId, darkTheme)
    }
    // Resolve all semantic text/accent tokens centrally. This keeps every
    // Compose component readable across the complete theme catalogue.
    val primary = droidPyReadableTextColor(palette.background, palette.primary)
    val secondary = droidPyReadableTextColor(palette.background, palette.secondary)
    val backgroundText = droidPyReadableTextColor(palette.background, palette.onBackground)
    val surfaceText = droidPyReadableTextColor(palette.surface, palette.onSurface)
    val variantText = droidPyReadableTextColor(palette.surfaceVariant, palette.onSurfaceVariant)
    val colors = if (palette.dark) {
        darkColorScheme(
            primary = primary,
            onPrimary = bestOnColor(primary),
            secondary = secondary,
            onSecondary = bestOnColor(secondary),
            background = palette.background,
            onBackground = backgroundText,
            surface = palette.surface,
            onSurface = surfaceText,
            surfaceVariant = palette.surfaceVariant,
            onSurfaceVariant = droidPyReadableTextColor(palette.surfaceVariant, variantText),
            outline = palette.outline,
            outlineVariant = palette.outline.copy(alpha = 0.65f),
            secondaryContainer = palette.surfaceVariant,
            onSecondaryContainer = variantText,
        )
    } else {
        lightColorScheme(
            primary = primary,
            onPrimary = bestOnColor(primary),
            secondary = secondary,
            onSecondary = bestOnColor(secondary),
            background = palette.background,
            onBackground = backgroundText,
            surface = palette.surface,
            onSurface = surfaceText,
            surfaceVariant = palette.surfaceVariant,
            onSurfaceVariant = droidPyReadableTextColor(palette.surfaceVariant, variantText),
            outline = palette.outline,
            outlineVariant = palette.outline.copy(alpha = 0.75f),
            secondaryContainer = palette.surfaceVariant,
            onSecondaryContainer = variantText,
        )
    }
    MaterialTheme(
        colorScheme = colors,
        typography = DroidPyTypography.ui,
        shapes = DroidPyShapes,
        content = content,
    )
}
