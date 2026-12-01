package com.netforge.booster.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ObsidianBackground = Color(0xFF07090D)
val ObsidianSurface = Color(0xFF0E131B)
val ObsidianCard = Color(0xFF121722)
val ObsidianSurfaceElevated = Color(0xFF161D2B)
val ObsidianCardBorder = Color(0xFF1F2937)
val BorderSubtle = ObsidianCardBorder

val NeonCyan = Color(0xFF00F0FF)
val NeonCyanDim = Color(0xFF0099A8)
val NeonEmerald = Color(0xFF00FF88)
val NeonAmber = Color(0xFFFFB020)
val NeonCrimson = Color(0xFFFF3B5C)

val TextPrimary = Color(0xFFEAF6FF)
val TextSecondary = Color(0xFF8A99B0)
val TextMuted = Color(0xFF5D6B82)

private val NetForgeColorScheme = darkColorScheme(
    primary = NeonCyan,
    onPrimary = ObsidianBackground,
    secondary = NeonEmerald,
    onSecondary = ObsidianBackground,
    tertiary = NeonAmber,
    onTertiary = ObsidianBackground,
    error = NeonCrimson,
    onError = Color.White,
    background = ObsidianBackground,
    onBackground = TextPrimary,
    surface = ObsidianCard,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianSurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = ObsidianCardBorder,
)

@Composable
fun NetForgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NetForgeColorScheme,
        content = content,
    )
}
