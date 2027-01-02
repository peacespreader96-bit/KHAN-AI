package com.akhm.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object KhanColors {
    val BgOled = Color(0xFF060908)
    val UserBubble = Color(0xFF161A18)
    val SurfaceSheet = Color(0xFF0E1311)
    val SurfaceElevated = Color(0xFF141B18)
    val BorderSubtle = Color(0xFF232C28)
    val Accent = Color(0xFF4ADE80)
    val AccentMuted = Color(0xFF1E3A2B)
    val TextPrimary = Color(0xFFECEFED)
    val TextSecondary = Color(0xFF94A39C)
    val TextFaint = Color(0xFF607068)
    val Error = Color(0xFFF87171)
}

private val KhanDarkColorScheme = darkColorScheme(
    primary = KhanColors.Accent,
    onPrimary = KhanColors.BgOled,
    secondary = KhanColors.TextSecondary,
    onSecondary = KhanColors.BgOled,
    background = KhanColors.BgOled,
    onBackground = KhanColors.TextPrimary,
    surface = KhanColors.SurfaceSheet,
    onSurface = KhanColors.TextPrimary,
    surfaceVariant = KhanColors.UserBubble,
    onSurfaceVariant = KhanColors.TextSecondary,
    outline = KhanColors.BorderSubtle,
    error = KhanColors.Error,
    onError = KhanColors.BgOled
)

private val KhanTypography = Typography(
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.5.sp,
        lineHeight = 23.sp,
        color = KhanColors.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = KhanColors.TextPrimary
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        color = KhanColors.TextFaint
    )
)

@Composable
fun KhanTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = KhanDarkColorScheme,
        typography = KhanTypography,
        content = content
    )
}
