package com.akhm.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object KhanColors {
    val OledBlack = Color(0xFF060908)
    val ElevatedSheet = Color(0xFF111413)
    val CardSurface = Color(0xFF161A18)
    val CardSurfaceHigh = Color(0xFF1C2220)
    val HairlineBorder = Color(0xFF232926)
    val AccentEmerald = Color(0xFF10B981)
    val AccentEmeraldBright = Color(0xFF16C784)
    val AccentEmeraldGlow = Color(0x2810B981)
    val StatusAmber = Color(0xFFF59E0B)
    val StatusError = Color(0xFFEF4444)
    val TextPrimary = Color(0xFFEEF2F0)
    val TextMuted = Color(0xFF8A9490)
    val TextDim = Color(0xFF5C6662)
    val DotGridColor = Color(0xFF1B2320)

    // Preserved legacy aliases for compatibility
    val VisionBadgeBg = Color(0xFF15803D)
    val VisionBadgeFg = Color.White
}

private val KhanDarkColorScheme = darkColorScheme(
    primary = KhanColors.AccentEmerald,
    onPrimary = Color(0xFF03140E),
    primaryContainer = Color(0xFF0A2E23),
    onPrimaryContainer = Color(0xFF6EE7B7),
    secondary = Color(0xFF38BDF8),
    onSecondary = Color(0xFF00263A),
    secondaryContainer = Color(0xFF0C2A3B),
    onSecondaryContainer = Color(0xFFBAE6FD),
    tertiary = KhanColors.StatusAmber,
    onTertiary = Color(0xFF2D1900),
    background = KhanColors.OledBlack,
    onBackground = KhanColors.TextPrimary,
    surface = KhanColors.ElevatedSheet,
    onSurface = KhanColors.TextPrimary,
    surfaceVariant = KhanColors.CardSurface,
    onSurfaceVariant = KhanColors.TextMuted,
    outline = Color(0xFF2E3834),
    outlineVariant = KhanColors.HairlineBorder,
    error = KhanColors.StatusError,
    onError = Color.White
)

@Composable
fun KhanTheme(
    @Suppress("UNUSED_PARAMETER") dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = KhanDarkColorScheme,
        content = content
    )
}

/**
 * 60fps OLED dot-matrix grid + soft top-left emerald radial glow.
 * Pre-allocates geometry inside drawWithCache so scrolling and token streaming allocate zero objects.
 */
fun Modifier.oledDotGridBackground(
    baseColor: Color = KhanColors.OledBlack,
    dotColor: Color = KhanColors.DotGridColor,
    glowColor: Color = KhanColors.AccentEmeraldGlow,
    spacingDp: Dp = 22.dp,
    dotDiameterDp: Dp = 2.2.dp
): Modifier = this.drawWithCache {
    val spacingPx = spacingDp.toPx().coerceAtLeast(12f)
    val strokePx = dotDiameterDp.toPx().coerceAtLeast(1.5f)
    val glowRadius = size.maxDimension * 0.62f
    val radialBrush = Brush.radialGradient(
        colors = listOf(glowColor, Color.Transparent),
        center = Offset(size.width * 0.10f, size.height * 0.06f),
        radius = glowRadius.coerceAtLeast(1f)
    )
    val cols = (size.width / spacingPx).toInt() + 1
    val rows = (size.height / spacingPx).toInt() + 1
    val points = ArrayList<Offset>(cols * rows)
    for (r in 0..rows) {
        val y = r * spacingPx
        for (c in 0..cols) {
            points.add(Offset(c * spacingPx, y))
        }
    }
    onDrawBehind {
        drawRect(color = baseColor)
        drawRect(brush = radialBrush)
        drawPoints(
            points = points,
            pointMode = PointMode.Points,
            color = dotColor,
            strokeWidth = strokePx,
            cap = StrokeCap.Round
        )
    }
}
