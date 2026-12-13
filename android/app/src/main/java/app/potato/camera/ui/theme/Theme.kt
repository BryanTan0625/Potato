package app.potato.camera.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val PotatoBlack = Color(0xFF0E0D0C)
val PotatoSurface = Color(0xFF181614)
val PotatoCream = Color(0xFFEDE6DA)
val PotatoMuted = Color(0xFF8F877B)
val PotatoAmber = Color(0xFFE8A33D)
val PotatoDanger = Color(0xFFD9534F)

private val ColorScheme = darkColorScheme(
    primary = PotatoAmber,
    onPrimary = PotatoBlack,
    background = PotatoBlack,
    onBackground = PotatoCream,
    surface = PotatoSurface,
    onSurface = PotatoCream,
    surfaceVariant = Color(0xFF23201D),
    onSurfaceVariant = PotatoMuted,
)

@Composable
fun PotatoTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ColorScheme,
        content = content,
    )
}
