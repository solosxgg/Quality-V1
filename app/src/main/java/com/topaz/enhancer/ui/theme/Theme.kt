package com.topaz.enhancer.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val TopazDarkColorScheme = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF06131E),
    primaryContainer = Color(0xFF0C4A6E),
    onPrimaryContainer = Color(0xFFE0F2FE),
    secondary = Color(0xFF818CF8),
    onSecondary = Color(0xFF111827),
    background = Color(0xFF0D0F14),
    onBackground = Color(0xFFF1F5F9),
    surface = Color(0xFF151922),
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF1E2430),
    onSurfaceVariant = Color(0xFF94A3B8),
    error = Color(0xFFF87171),
    onError = Color(0xFF1F0909)
)

@Composable
fun TopazEnhancerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TopazDarkColorScheme,
        content = content
    )
}
