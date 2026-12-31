package org.pumpkinpocket.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// Minimal dark palette: one warm accent, calm neutrals, no busy gradients.
val PumpkinOrange = Color(0xFFFF8A3D)
val PumpkinAmber = Color(0xFFFFB86B)
val SurfaceDark = Color(0xFF0A0C11)
val CardDark = Color(0xFF121620)
val CardRaised = Color(0xFF1A202C)
val TextPrimary = Color(0xFFEEF2F8)
val TextSecondary = Color(0xFF8B96A8)
val StatusGreen = Color(0xFF4ADE80)
val StatusRed = Color(0xFFF87171)
val StatusTeal = Color(0xFF5EEAD4)

private val DarkScheme = darkColorScheme(
    primary = PumpkinOrange,
    onPrimary = Color(0xFF1B0E04),
    primaryContainer = Color(0xFF3A2412),
    onPrimaryContainer = PumpkinAmber,
    secondary = PumpkinAmber,
    onSecondary = Color(0xFF1B1206),
    tertiary = StatusTeal,
    background = SurfaceDark,
    onBackground = TextPrimary,
    surface = CardDark,
    onSurface = TextPrimary,
    surfaceVariant = CardRaised,
    onSurfaceVariant = TextSecondary,
    surfaceContainer = CardDark,
    surfaceContainerHigh = CardRaised,
    outline = Color(0xFF2A3240),
    outlineVariant = Color(0xFF1E2530),
    error = StatusRed,
    onError = Color(0xFF1B0505)
)

private val PocketShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun PumpkinPocketTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        shapes = PocketShapes,
        content = content
    )
}
