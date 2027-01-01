package io.mhrv.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

val ObsidianBg = Color(0xFF0B0E14)
val ObsidianCard = Color(0xFF141923)
val ObsidianElevated = Color(0xFF1B2230)
val ObsidianBorder = Color(0xFF232C3D)
val AccentEmerald = Color(0xFF10B981)
val AccentCyan = Color(0xFF06B6D4)
val StatusAmber = Color(0xFFF59E0B)
val StatusCrimson = Color(0xFFEF4444)
val TextPrimary = Color(0xFFF1F5F9)
val TextMuted = Color(0xFF8B99AF)

val MhrvCardShape = RoundedCornerShape(16.dp)

private val MhrvDarkScheme = darkColorScheme(
    primary = AccentEmerald,
    onPrimary = Color(0xFF032219),
    secondary = AccentCyan,
    onSecondary = Color(0xFF04232B),
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = ObsidianCard,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianElevated,
    onSurfaceVariant = TextMuted,
    outline = ObsidianBorder,
    error = StatusCrimson
)

private val MhrvShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp)
)

@Composable
fun MhrvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MhrvDarkScheme,
        shapes = MhrvShapes,
        content = content
    )
}
