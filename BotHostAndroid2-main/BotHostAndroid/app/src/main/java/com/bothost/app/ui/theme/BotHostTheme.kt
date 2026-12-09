package com.bothost.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object BotColors {
    val BgObsidian = Color(0xFF070A10)
    val BgElevatedDark = Color(0xFF0D121C)
    val SurfaceCard = Color(0xFF121824)
    val SurfaceElevated = Color(0xFF192234)
    val BorderSubtle = Color(0xFF232F44)
    val BorderGlow = Color(0xFF2E405E)
    val AccentEmerald = Color(0xFF00E5A3)
    val AccentSky = Color(0xFF38BDF8)
    val AccentViolet = Color(0xFF818CF8)
    val AccentAmber = Color(0xFFF59E0B)
    val DangerCoral = Color(0xFFF43F5E)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFFCBD5E1)
    val TextMuted = Color(0xFF8B9BB4)
    val ConsoleBg = Color(0xFF05070B)
    val LogError = Color(0xFFFB7185)
    val LogWarn = Color(0xFFFBBF24)
    val LogSystem = Color(0xFF38BDF8)
    val LogDefault = Color(0xFFD1D9E6)
}

private val DarkScheme = darkColorScheme(
    primary = BotColors.AccentEmerald,
    onPrimary = Color(0xFF031A12),
    primaryContainer = Color(0xFF0A382B),
    onPrimaryContainer = BotColors.AccentEmerald,
    secondary = BotColors.AccentSky,
    onSecondary = Color(0xFF041724),
    secondaryContainer = Color(0xFF163247),
    onSecondaryContainer = BotColors.TextPrimary,
    tertiary = BotColors.AccentViolet,
    background = BotColors.BgObsidian,
    onBackground = BotColors.TextPrimary,
    surface = BotColors.SurfaceCard,
    onSurface = BotColors.TextPrimary,
    surfaceVariant = BotColors.SurfaceElevated,
    onSurfaceVariant = BotColors.TextMuted,
    outline = BotColors.BorderSubtle,
    outlineVariant = BotColors.BorderSubtle,
    error = BotColors.DangerCoral
)

private val AppTypography = Typography(
    headlineSmall = TextStyle(
        fontWeight = FontWeight.ExtraBold,
        fontSize = 22.sp,
        letterSpacing = (-0.4).sp
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 16.sp,
        letterSpacing = (-0.2).sp
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        letterSpacing = 0.2.sp
    )
)

@Composable
fun BotHostTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        typography = AppTypography,
        content = content
    )
}
