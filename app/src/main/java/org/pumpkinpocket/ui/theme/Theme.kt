package org.pumpkinpocket.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val PumpkinOrange = Color(0xFFFF7A22)
val PumpkinAmber = Color(0xFFFFA756)
val SurfaceDark = Color(0xFF121318)
val CardDark = Color(0xFF1B1D26)
val TextPrimary = Color(0xFFEEF0F6)
val TextSecondary = Color(0xFF9AA3B2)
val StatusGreen = Color(0xFF34D399)
val StatusRed = Color(0xFFEF4444)

private val DarkScheme = darkColorScheme(
    primary = PumpkinOrange,
    onPrimary = Color.White,
    secondary = PumpkinAmber,
    background = SurfaceDark,
    surface = CardDark,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    surfaceVariant = Color(0xFF242733),
    onSurfaceVariant = TextSecondary
)

@Composable
fun PumpkinPocketTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        content = content
    )
}
