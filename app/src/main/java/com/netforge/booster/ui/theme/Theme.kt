package com.netforge.booster.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ObsidianBackground = Color(0xFF07090D)
val ObsidianSurface = Color(0xFF0E131B)
val ObsidianSurfaceElevated = Color(0xFF141B26)
val NeonCyan = Color(0xFF00F0FF)
val NeonCyanDim = Color(0xFF0099A8)
val TextPrimary = Color(0xFFEAF6FF)
val TextSecondary = Color(0xFF8A99B0)
val BorderSubtle = Color(0xFF1E2A3A)

private val NetForgeColorScheme = darkColorScheme(
    primary = NeonCyan,
    onPrimary = ObsidianBackground,
    secondary = NeonCyanDim,
    onSecondary = ObsidianBackground,
    background = ObsidianBackground,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianSurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = BorderSubtle,
)

@Composable
fun NetForgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = NetForgeColorScheme,
        content = content,
    )
}
