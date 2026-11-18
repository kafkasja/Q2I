package dev.q2i.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Colour roles. One colour, one job:
 * - [action] is the only colour for buttons, links, selection and the focus ring.
 * - state colours ([stateOn], [stateSleep], [stateOff]) only describe an app's state (badges, dots, plan verbs).
 * - [caution] marks consequences and read-only notices; [danger] is only for destructive buttons.
 * Dark base on purpose: the Quest 2 LCD glares on light panels.
 */
object Q2IColors {
    val bg = Color(0xFF0E1116)
    val surface = Color(0xFF171B22)
    val surfaceRaised = Color(0xFF212733)
    val outline = Color(0xFF3A4352)
    val text = Color(0xFFF2F4F7)
    val textDim = Color(0xFFA9B2C0)

    val action = Color(0xFF8AB4FF)
    val onAction = Color(0xFF0B1A33)
    val focus = action

    val stateOn = Color(0xFF5FD4A8)
    val stateSleep = Color(0xFFB79CFF)
    val stateOff = Color(0xFFFF8A80)

    val caution = Color(0xFFFFC857)
    val danger = Color(0xFFFF6B5E)
    val onDanger = Color(0xFF2B0703)

    /** Hover layer and focus layer drawn over any surface. */
    val hoverLayer = text.copy(alpha = 0.06f)
    val focusLayer = action.copy(alpha = 0.08f)
}

/** Spacing scale (dp). Rows: [l] horizontal, [m] vertical. Panels: [xl]. Between rows/cards: [l]. */
object Space {
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
    val section = 40.dp
}

/** Corner radii: controls are smaller than the surfaces that hold them. */
object Radius {
    val chip = 10.dp
    val row = 14.dp
    val panel = 18.dp
}

private val scheme = darkColorScheme(
    primary = Q2IColors.action,
    onPrimary = Q2IColors.onAction,
    secondary = Q2IColors.action,
    onSecondary = Q2IColors.onAction,
    background = Q2IColors.bg,
    onBackground = Q2IColors.text,
    surface = Q2IColors.surface,
    onSurface = Q2IColors.text,
    surfaceVariant = Q2IColors.surfaceRaised,
    onSurfaceVariant = Q2IColors.textDim,
    surfaceContainer = Q2IColors.surface,
    surfaceContainerHigh = Q2IColors.surfaceRaised,
    surfaceContainerHighest = Q2IColors.surfaceRaised,
    secondaryContainer = Q2IColors.action.copy(alpha = 0.18f),
    onSecondaryContainer = Q2IColors.text,
    error = Q2IColors.danger,
    outline = Q2IColors.outline,
    outlineVariant = Q2IColors.outline,
)

/**
 * Type scale for a panel read at arm's length (about 14-16 px per degree on Quest 2):
 * body 18 sp, secondary 16 sp, nothing interactive below 16 sp, line height about 1.4x.
 */
private val type = Typography(
    displaySmall = TextStyle(fontSize = 36.sp, lineHeight = 44.sp, fontWeight = FontWeight.SemiBold),
    headlineMedium = TextStyle(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 18.sp, lineHeight = 26.sp),
    bodyMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp),
    labelLarge = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
)

/** Extra styles that are not Material roles. */
object Q2IType {
    /** Numbers that update in place: tabular figures so they don't jitter. */
    val number = TextStyle(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
    val numberSmall = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontFeatureSettings = "tnum")
    /** Chart axis labels and tooltips. */
    val chartAxis = TextStyle(fontSize = 16.sp, lineHeight = 20.sp, fontFeatureSettings = "tnum")
    val chartTip = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontFeatureSettings = "tnum")
    val chartLabel = TextStyle(fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
    /** Contents of text files in the Files viewer. */
    val mono = TextStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = 16.sp, lineHeight = 22.sp)
}

@Composable
fun Q2ITheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme, typography = type, content = content)
