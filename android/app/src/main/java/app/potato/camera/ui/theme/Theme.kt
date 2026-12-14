package app.potato.camera.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

enum class ThemeMode(val label: String) {
    DARK("Dark"),
    LIGHT("Light"),
    SYSTEM("System");

    companion object {
        fun fromRaw(raw: String?): ThemeMode =
            entries.firstOrNull { it.name == raw } ?: DARK
    }
}

@Immutable
data class PotatoColors(
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
    val elevatedSurface: Color,
    val sheetControlSurface: Color,
    val onBackground: Color,
    val muted: Color,
    val accent: Color,
    val accentFill: Color,
    val onAccentFill: Color,
    val danger: Color,
    val shutterDisc: Color,
    val overlayScrim: Color,
    val overlayBorder: Color,
    val viewfinderGrid: Color,
    val viewfinderReticle: Color,
)

val DarkPotatoColors = PotatoColors(
    isDark = true,
    background = Color(0xFF0E0D0C),
    surface = Color(0xFF181614),
    elevatedSurface = Color(0xFF181614),
    sheetControlSurface = Color(0xFF0E0D0C),
    onBackground = Color(0xFFEDE6DA),
    muted = Color(0xFF8F877B),
    accent = Color(0xFFE8A33D),
    accentFill = Color(0xFFE8A33D),
    onAccentFill = Color(0xFF0E0D0C),
    danger = Color(0xFFD9534F),
    shutterDisc = Color(0xFFEDE6DA),
    overlayScrim = Color(0xFF0E0D0C).copy(alpha = 0.80f),
    overlayBorder = Color.Transparent,
    viewfinderGrid = Color(0xFFEDE6DA).copy(alpha = 0.28f),
    viewfinderReticle = Color(0xFFE8A33D),
)

val LightPotatoColors = PotatoColors(
    isDark = false,
    background = Color(0xFFFAFAFA),
    surface = Color(0xFFF0F0F2),
    elevatedSurface = Color(0xFFFFFFFF),
    sheetControlSurface = Color(0xFFF0F0F2),
    onBackground = Color(0xFF171717),
    muted = Color(0xFF737373),
    accent = Color(0xFFC47D16),
    accentFill = Color(0xFFE8A33D),
    onAccentFill = Color(0xFF171717),
    danger = Color(0xFFD32F2F),
    shutterDisc = Color(0xFFFFFFFF),
    overlayScrim = Color(0xFFFFFFFF).copy(alpha = 0.88f),
    overlayBorder = Color(0xFF171717).copy(alpha = 0.10f),
    viewfinderGrid = Color(0xFFFFFFFF).copy(alpha = 0.38f),
    viewfinderReticle = Color(0xFFE8A33D),
)

val LocalPotatoColors = staticCompositionLocalOf { DarkPotatoColors }

private val DarkMaterialScheme = darkColorScheme(
    primary = DarkPotatoColors.accent,
    onPrimary = DarkPotatoColors.onAccentFill,
    background = DarkPotatoColors.background,
    onBackground = DarkPotatoColors.onBackground,
    surface = DarkPotatoColors.surface,
    onSurface = DarkPotatoColors.onBackground,
    surfaceVariant = Color(0xFF23201D),
    onSurfaceVariant = DarkPotatoColors.muted,
    error = DarkPotatoColors.danger,
)

private val LightMaterialScheme = lightColorScheme(
    primary = LightPotatoColors.accent,
    onPrimary = Color.White,
    background = LightPotatoColors.background,
    onBackground = LightPotatoColors.onBackground,
    surface = LightPotatoColors.elevatedSurface,
    onSurface = LightPotatoColors.onBackground,
    surfaceVariant = LightPotatoColors.surface,
    onSurfaceVariant = LightPotatoColors.muted,
    error = LightPotatoColors.danger,
)

object PotatoTheme {
    val colors: PotatoColors
        @Composable
        @ReadOnlyComposable
        get() = LocalPotatoColors.current
}

@Composable
fun PotatoTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    content: @Composable () -> Unit,
) {
    val isDark = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    val colors = if (isDark) DarkPotatoColors else LightPotatoColors
    val materialScheme = if (isDark) DarkMaterialScheme else LightMaterialScheme

    CompositionLocalProvider(LocalPotatoColors provides colors) {
        MaterialTheme(
            colorScheme = materialScheme,
            content = content,
        )
    }
}
