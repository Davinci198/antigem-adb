package ai.antigem.ui.teams

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp

/** Teams' signature accent color across the sidebar, picker, and group chats (warm amber-gold). */
val TeamsAccent = Color(0xFFF59E0B)

/**
 * Clean geometric Teams emblem: a crisp central figure flanked by two companion figures in a balanced
 * collaborative arc, designed to sit beside [ai.antigem.ui.components.AgentLogo] and JarvisBotIcon.
 */
@Composable
fun TeamsEmblemIcon(
    size: Dp,
    color: Color = TeamsAccent,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val sideColor = color.copy(alpha = 0.62f)
        val strokeW = (w * 0.085f).coerceAtLeast(1.4f)

        // Subtle connecting halo arc behind the three members
        val arcPath = Path().apply {
            moveTo(w * 0.18f, h * 0.42f)
            quadraticTo(w * 0.50f, h * 0.14f, w * 0.82f, h * 0.42f)
        }
        drawPath(
            path = arcPath,
            color = color.copy(alpha = 0.28f),
            style = Stroke(width = strokeW * 0.85f, cap = StrokeCap.Round)
        )

        // Left companion head + shoulder
        drawCircle(
            color = sideColor,
            radius = w * 0.115f,
            center = Offset(w * 0.21f, h * 0.40f)
        )
        val leftBody = Path().apply {
            moveTo(w * 0.07f, h * 0.76f)
            quadraticTo(w * 0.08f, h * 0.57f, w * 0.22f, h * 0.57f)
            quadraticTo(w * 0.30f, h * 0.57f, w * 0.34f, h * 0.64f)
            lineTo(w * 0.31f, h * 0.76f)
            close()
        }
        drawPath(leftBody, color = sideColor)

        // Right companion head + shoulder
        drawCircle(
            color = sideColor,
            radius = w * 0.115f,
            center = Offset(w * 0.79f, h * 0.40f)
        )
        val rightBody = Path().apply {
            moveTo(w * 0.93f, h * 0.76f)
            quadraticTo(w * 0.92f, h * 0.57f, w * 0.78f, h * 0.57f)
            quadraticTo(w * 0.70f, h * 0.57f, w * 0.66f, h * 0.64f)
            lineTo(w * 0.69f, h * 0.76f)
            close()
        }
        drawPath(rightBody, color = sideColor)

        // Center lead head (foreground, crisp)
        drawCircle(
            color = color,
            radius = w * 0.155f,
            center = Offset(w * 0.50f, h * 0.33f)
        )
        // Center lead shoulders
        val centerBody = Path().apply {
            moveTo(w * 0.24f, h * 0.82f)
            quadraticTo(w * 0.26f, h * 0.55f, w * 0.50f, h * 0.55f)
            quadraticTo(w * 0.74f, h * 0.55f, w * 0.76f, h * 0.82f)
            close()
        }
        drawPath(centerBody, color = color)
        drawPath(
            path = centerBody,
            color = color,
            style = Stroke(width = strokeW * 0.5f, join = StrokeJoin.Round, cap = StrokeCap.Round)
        )
    }
}
