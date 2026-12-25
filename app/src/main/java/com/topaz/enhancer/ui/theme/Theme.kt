package com.topaz.enhancer.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object TopazColors {
    val ObsidianBg = Color(0xFF090B10)
    val CardSurface = Color(0xFF131722)
    val CardElevated = Color(0xFF181E2C)
    val CardBorder = Color(0xFF232A3B)
    val CyanAccent = Color(0xFF38BDF8)
    val IndigoAccent = Color(0xFF6366F1)
    val IndigoSoft = Color(0xFF818CF8)
    val EmeraldOk = Color(0xFF34D399)
    val AmberWarn = Color(0xFFFBBF24)
    val ErrorRed = Color(0xFFF87171)
    val TextPrimary = Color(0xFFF1F5F9)
    val TextMuted = Color(0xFF94A3B8)
}

private val TopazDarkColorScheme = darkColorScheme(
    primary = TopazColors.CyanAccent,
    onPrimary = Color(0xFF04131E),
    primaryContainer = Color(0xFF0E2940),
    onPrimaryContainer = Color(0xFFE0F2FE),
    secondary = TopazColors.IndigoAccent,
    onSecondary = Color(0xFFF8FAFC),
    secondaryContainer = Color(0xFF1E2242),
    onSecondaryContainer = Color(0xFFE0E7FF),
    tertiary = TopazColors.AmberWarn,
    onTertiary = Color(0xFF1E1403),
    background = TopazColors.ObsidianBg,
    onBackground = TopazColors.TextPrimary,
    surface = TopazColors.CardSurface,
    onSurface = TopazColors.TextPrimary,
    surfaceVariant = TopazColors.CardElevated,
    onSurfaceVariant = TopazColors.TextMuted,
    outline = TopazColors.CardBorder,
    outlineVariant = Color(0xFF1C2232),
    error = TopazColors.ErrorRed,
    onError = Color(0xFF1F0909)
)

private val TopazTypography = Typography(
    headlineSmall = TextStyle(
        fontSize = 21.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.sp
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold
    ),
    labelLarge = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium
    ),
    bodyMedium = TextStyle(
        fontSize = 13.5.sp,
        lineHeight = 19.sp
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 17.sp
    )
)

@Composable
fun TopazEnhancerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TopazDarkColorScheme,
        typography = TopazTypography,
        content = content
    )
}
