package com.aliflix.tv.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Aliflix "Cinematic Intelligence" Obsidian & Violet palette tuned for 10-foot TV displays. */
object TvPalette {
    val Background = Color(0xFF07080C)
    val BackgroundImmersive = Color(0xFF090B12)
    val SurfacePrimary = Color(0xFF10131A)
    val SurfaceSecondary = Color(0xFF171B24)
    val SurfaceElevated = Color(0xFF1E2430)
    val AccentPrimary = Color(0xFF6E59D9)
    val AccentContainer = Color(0xFF251D45)
    val AccentFocus = Color(0xFFC5B9FF)
    val ContentPrimary = Color(0xFFF7F5FF)
    val ContentSecondary = Color(0xFFB8BAC7)
    val ContentTertiary = Color(0xFF858A99)
    val Gold = Color(0xFFF5C518)
    val Success = Color(0xFF63D69A)
    val Warning = Color(0xFFF1B967)
    val Error = Color(0xFFFF7184)
    val SafeMargin = 48.dp
    val TopSafeMargin = 32.dp
}

private val TvDarkColors = darkColorScheme(
    primary = TvPalette.AccentPrimary,
    onPrimary = Color.White,
    primaryContainer = TvPalette.AccentContainer,
    onPrimaryContainer = TvPalette.AccentFocus,
    secondary = TvPalette.AccentFocus,
    onSecondary = TvPalette.Background,
    background = TvPalette.Background,
    onBackground = TvPalette.ContentPrimary,
    surface = TvPalette.SurfacePrimary,
    onSurface = TvPalette.ContentPrimary,
    surfaceVariant = TvPalette.SurfaceSecondary,
    onSurfaceVariant = TvPalette.ContentSecondary,
    error = TvPalette.Error,
    outline = Color.White.copy(alpha = 0.14f),
)

@Composable
fun AliflixTvTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = TvDarkColors, content = content)
}
