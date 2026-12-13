package com.tftoverlay.assistant.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val TftDarkColorScheme = darkColorScheme(
    primary = Color(0xFF2563EB),
    onPrimary = Color(0xFFFFFFFF),
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF07101E),
    background = Color(0xFF070D19),
    onBackground = Color(0xFFEEF4FA),
    surface = Color(0xFF0E1A2C),
    onSurface = Color(0xFFEEF4FA),
    surfaceVariant = Color(0xFF16263F),
    onSurfaceVariant = Color(0xFF9CB0C9),
    outline = Color(0xFF223756),
    error = Color(0xFFDC2626)
)

@Composable
fun TftOverlayTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TftDarkColorScheme,
        content = content
    )
}
