package com.tdh3.sdr.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object SdrColors {
    val Background = Color(0xFF0B1018)
    val Surface = Color(0xFF131B28)
    val SurfaceElevated = Color(0xFF1A2536)
    val Border = Color(0xFF26354B)
    val Cyan = Color(0xFF00E5FF)
    val Green = Color(0xFF00E676)
    val Amber = Color(0xFFFFB300)
    val Red = Color(0xFFFF5252)
    val TextPrimary = Color(0xFFE8F0FA)
    val TextSecondary = Color(0xFF8FA3BD)
}

private val DarkScheme = darkColorScheme(
    primary = SdrColors.Cyan,
    onPrimary = Color(0xFF001F26),
    secondary = SdrColors.Amber,
    onSecondary = Color(0xFF261900),
    background = SdrColors.Background,
    onBackground = SdrColors.TextPrimary,
    surface = SdrColors.Surface,
    onSurface = SdrColors.TextPrimary,
    surfaceVariant = SdrColors.SurfaceElevated,
    onSurfaceVariant = SdrColors.TextSecondary,
    error = SdrColors.Red
)

@Composable
fun TdH3SdrTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        content = content
    )
}
