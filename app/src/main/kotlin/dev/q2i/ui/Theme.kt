package dev.q2i.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object Q2IColors {
    val background = Color(0xFF0E1116)
    val surface = Color(0xFF171B22)
    val surfaceHigh = Color(0xFF212733)
    val text = Color(0xFFF2F4F7)
    val textDim = Color(0xFFA9B2C0)
    val accent = Color(0xFF5FD4A8)
    val warning = Color(0xFFFFC857)
    val danger = Color(0xFFFF8A80)
    val info = Color(0xFF8AB4FF)
    val sleep = Color(0xFFB79CFF)
}

private val scheme = darkColorScheme(
    primary = Q2IColors.accent,
    onPrimary = Color(0xFF00281B),
    secondary = Q2IColors.info,
    background = Q2IColors.background,
    onBackground = Q2IColors.text,
    surface = Q2IColors.surface,
    onSurface = Q2IColors.text,
    surfaceVariant = Q2IColors.surfaceHigh,
    onSurfaceVariant = Q2IColors.textDim,
    surfaceContainer = Q2IColors.surface,
    surfaceContainerHigh = Q2IColors.surfaceHigh,
    surfaceContainerHighest = Q2IColors.surfaceHigh,
    secondaryContainer = Color(0xFF1F3B33),
    onSecondaryContainer = Q2IColors.text,
    error = Q2IColors.danger,
    outline = Color(0xFF3A4352),
)

// Slightly larger than phone defaults: panels are read at arm's length.
private val type = Typography(
    headlineMedium = TextStyle(fontSize = 30.sp, fontWeight = FontWeight.SemiBold, lineHeight = 36.sp),
    titleLarge = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.SemiBold, lineHeight = 30.sp),
    titleMedium = TextStyle(fontSize = 19.sp, fontWeight = FontWeight.SemiBold, lineHeight = 25.sp),
    bodyLarge = TextStyle(fontSize = 18.sp, lineHeight = 25.sp),
    bodyMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp),
    labelLarge = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun Q2ITheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme, typography = type, content = content)
