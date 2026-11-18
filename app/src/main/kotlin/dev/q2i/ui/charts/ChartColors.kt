package dev.q2i.ui.charts

import androidx.compose.ui.graphics.Color
import dev.q2i.ui.Q2IColors

/**
 * Chart colours, validated against Q2I's dark surface #171B22 (worst adjacent CVD ΔE 8.4, normal-vision ΔE 19.3,
 * every slot ≥ 3:1 contrast). Categorical slots are used in this fixed order and never cycled; a sixth category
 * folds into "Other". State and action colours (Q2IColors.stateOn/caution/danger/action) are never series colours.
 */
object ChartColors {
    val series1 = Color(0xFF3987E5)
    val categorical = listOf(
        Color(0xFF3987E5), // blue
        Color(0xFFD95926), // orange
        Color(0xFF199E70), // aqua
        Color(0xFFC98500), // yellow
        Color(0xFFD55181), // magenta
    )
    val neutral = Color(0xFF3A4352)
    val grid = Color(0xFF3A4352).copy(alpha = 0.4f)
    val pluggedBand = Q2IColors.surfaceRaised
    val crosshair = Q2IColors.textDim.copy(alpha = 0.6f)
}
