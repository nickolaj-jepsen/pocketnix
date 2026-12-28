package dev.nickolaj.pocketnix.coreui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp

/** The button on a full-screen window's bar. */
const val EXIT_FULL_SCREEN = "Exit full screen"

/** An icon in the colour of what it stands on. */
@Composable
fun Glyph(draw: DrawScope.(Color) -> Unit) {
    val color = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) { draw(color) }
}

// The key bar's and the shell's icons, drawn in a square canvas so they need no icon library.

private fun DrawScope.line(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** ↵: a hook down from the top right, ending in an arrowhead at the left. */
fun DrawScope.enterGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.1f)
    drawPath(
        Path().apply {
            moveTo(w * 0.85f, w * 0.25f)
            lineTo(w * 0.85f, w * 0.58f)
            lineTo(w * 0.15f, w * 0.58f)
        },
        color,
        style = style
    )
    drawPath(
        Path().apply {
            moveTo(w * 0.36f, w * 0.37f)
            lineTo(w * 0.15f, w * 0.58f)
            lineTo(w * 0.36f, w * 0.79f)
        },
        color,
        style = style
    )
}

/** A filled keyboard with its keys cut out in [hole]. */
internal fun DrawScope.keyboardGlyph(color: Color, hole: Color) {
    val w = size.width
    drawRoundRect(color, Offset(w * 0.04f, w * 0.2f), Size(w * 0.92f, w * 0.6f), CornerRadius(w * 0.08f))
    val key = w * 0.1f
    for (row in 0..1) {
        for (col in 0..4) drawRect(hole, Offset(w * (0.16f + col * 0.15f), w * (0.3f + row * 0.15f)), Size(key, key))
    }
    drawRect(hole, Offset(w * 0.3f, w * 0.62f), Size(w * 0.4f, w * 0.08f))
}

/** ✥: a cross with an arrowhead at each end. */
internal fun DrawScope.arrowsGlyph(color: Color) {
    val c = center
    val r = size.minDimension / 2
    val stroke = r * 0.16f
    drawLine(color, Offset(c.x - r * 0.6f, c.y), Offset(c.x + r * 0.6f, c.y), stroke)
    drawLine(color, Offset(c.x, c.y - r * 0.6f), Offset(c.x, c.y + r * 0.6f), stroke)
    for (degrees in listOf(0f, 90f, 180f, 270f)) {
        rotate(degrees) {
            drawPath(
                Path().apply {
                    moveTo(c.x, c.y - r)
                    lineTo(c.x - r * 0.38f, c.y - r * 0.55f)
                    lineTo(c.x + r * 0.38f, c.y - r * 0.55f)
                    close()
                },
                color
            )
        }
    }
}

/** A chevron pointing up, turned clockwise by [degrees]. */
fun DrawScope.chevronGlyph(color: Color, degrees: Float) = rotate(degrees) {
    val w = size.width
    drawPath(
        Path().apply {
            moveTo(w * 0.28f, w * 0.62f)
            lineTo(w * 0.5f, w * 0.4f)
            lineTo(w * 0.72f, w * 0.62f)
        },
        color,
        style = line(w * 0.09f)
    )
}

/** A card with an edge of a neighbour on each side. */
fun DrawScope.overviewGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.075f)
    drawRoundRect(color, Offset(w / 3, w * 0.21f), Size(w / 3, w * 0.58f), CornerRadius(w * 0.08f), style)
    for (x in listOf(w / 6, w * 5 / 6)) drawLine(color, Offset(x, w / 3), Offset(x, w * 2 / 3), style.width, StrokeCap.Round)
}

/** ×: away with it. */
fun DrawScope.closeGlyph(color: Color) {
    val w = size.width
    for (x in listOf(0.28f, 0.72f)) drawLine(color, Offset(w * x, w * 0.28f), Offset(w * (1 - x), w * 0.72f), w * 0.075f, StrokeCap.Round)
}

/** ⇄: to the other one, and back the next time. */
fun DrawScope.swapGlyph(color: Color) {
    val w = size.width
    for (half in 0..1) {
        rotate(180f * half) {
            drawPath(
                Path().apply {
                    moveTo(w * 0.17f, w * 0.35f)
                    lineTo(w * 0.83f, w * 0.35f)
                    moveTo(w * 0.67f, w * 0.19f)
                    lineTo(w * 0.83f, w * 0.35f)
                    lineTo(w * 0.67f, w * 0.51f)
                },
                color,
                style = line(w * 0.075f)
            )
        }
    }
}

/** Four corners that point at the middle: out of the full screen. */
fun DrawScope.exitFullscreenGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.075f)
    for (quarter in 0..3) {
        rotate(90f * quarter) {
            drawPath(
                Path().apply {
                    moveTo(w * 0.15f, w * 0.35f)
                    lineTo(w * 0.35f, w * 0.35f)
                    lineTo(w * 0.35f, w * 0.15f)
                },
                color,
                style = style
            )
        }
    }
}

/** ⋮: three dots over each other. */
fun DrawScope.menuGlyph(color: Color) {
    val w = size.width
    for (y in listOf(0.23f, 0.5f, 0.77f)) drawCircle(color, w * 0.08f, Offset(w / 2, w * y))
}

/** An outlined keyboard: three keys over a space bar. [keyboardGlyph] is the filled one. */
fun DrawScope.keyboardOutlineGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.075f)
    drawRoundRect(color, Offset(w / 8, w / 4), Size(w * 3 / 4, w / 2), CornerRadius(w * 0.08f), style)
    for (x in listOf(0.29f, 0.46f, 0.63f)) drawCircle(color, style.width / 2, Offset(w * x, w * 0.42f))
    drawLine(color, Offset(w / 3, w * 0.58f), Offset(w * 2 / 3, w * 0.58f), style.width, StrokeCap.Round)
}

/** An outlined keyboard over a chevron that points down: away with it. */
fun DrawScope.hideKeyboardGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.075f)
    drawRoundRect(color, Offset(w / 8, w * 0.15f), Size(w * 3 / 4, w * 0.46f), CornerRadius(w * 0.08f), style)
    for (x in listOf(0.29f, 0.46f, 0.63f)) drawCircle(color, style.width / 2, Offset(w * x, w * 0.3f))
    drawLine(color, Offset(w / 3, w * 0.46f), Offset(w * 2 / 3, w * 0.46f), style.width, StrokeCap.Round)
    drawPath(
        Path().apply {
            moveTo(w * 0.38f, w * 0.75f)
            lineTo(w * 0.5f, w * 0.87f)
            lineTo(w * 0.62f, w * 0.75f)
        },
        color,
        style = style
    )
}

/** A screen on its stand: the window is on a monitor. */
fun DrawScope.monitorGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.075f)
    drawRoundRect(color, Offset(w / 8, w / 6), Size(w * 3 / 4, w / 2), CornerRadius(w * 0.08f), style)
    drawLine(color, Offset(w / 2, w * 2 / 3), Offset(w / 2, w * 5 / 6), style.width)
    drawLine(color, Offset(w / 3, w * 5 / 6), Offset(w * 2 / 3, w * 5 / 6), style.width, StrokeCap.Round)
}

/** A prompt: a chevron and a cursor. */
fun DrawScope.terminalGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.075f)
    drawPath(
        Path().apply {
            moveTo(w * 5 / 24, w / 3)
            lineTo(w * 9 / 24, w / 2)
            lineTo(w * 5 / 24, w * 2 / 3)
        },
        color,
        style = style
    )
    drawLine(color, Offset(w / 2, w * 2 / 3), Offset(w * 3 / 4, w * 2 / 3), style.width, StrokeCap.Round)
}

/** +: something new, or one more. */
fun DrawScope.plusGlyph(color: Color) {
    val w = size.width
    drawLine(color, Offset(w / 2, w * 5 / 24), Offset(w / 2, w * 19 / 24), w * 0.075f, StrokeCap.Round)
    drawLine(color, Offset(w * 5 / 24, w / 2), Offset(w * 19 / 24, w / 2), w * 0.075f, StrokeCap.Round)
}

/** Three lines, each after a dot: a list. */
fun DrawScope.listGlyph(color: Color) {
    val w = size.width
    for (y in listOf(0.27f, 0.5f, 0.73f)) {
        drawCircle(color, w * 0.055f, Offset(w * 0.2f, w * y))
        drawLine(color, Offset(w * 0.36f, w * y), Offset(w * 0.82f, w * y), w * 0.075f, StrokeCap.Round)
    }
}

/** −: one less. */
fun DrawScope.minusGlyph(color: Color) {
    val w = size.width
    drawLine(color, Offset(w * 5 / 24, w / 2), Offset(w * 19 / 24, w / 2), w * 0.075f, StrokeCap.Round)
}

/** A magnifying glass. */
fun DrawScope.searchGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.075f)
    drawCircle(color, w / 4, Offset(w * 11 / 24, w * 11 / 24), style = style)
    drawLine(color, Offset(w * 15.5f / 24, w * 15.5f / 24), Offset(w * 20 / 24, w * 20 / 24), style.width, StrokeCap.Round)
}

/** ⏻: a ring open at the top, with a line in the gap. */
fun DrawScope.powerGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.075f)
    drawLine(color, Offset(w / 2, w / 6), Offset(w / 2, w / 2), style.width, StrokeCap.Round)
    val r = w * 7 / 24
    drawArc(color, startAngle = -50f, sweepAngle = 280f, useCenter = false, topLeft = Offset(w / 2 - r, w * 0.515f - r), size = Size(2 * r, 2 * r), style = style)
}

/** A cogwheel: what there is to set. */
fun DrawScope.gearGlyph(color: Color) {
    val w = size.width
    val style = line(w * 0.075f)
    drawCircle(color, w * 0.23f, style = style)
    drawCircle(color, w * 0.07f)
    for (tooth in 0..7) rotate(45f * tooth) { drawLine(color, Offset(w / 2, w * 0.2f), Offset(w / 2, w * 0.15f), w * 0.11f, StrokeCap.Round) }
}

/** Nine dots: the apps. */
fun DrawScope.gridGlyph(color: Color) {
    val w = size.width
    for (x in 1..3) for (y in 1..3) drawCircle(color, w * 0.058f, Offset(w * x / 4, w * y / 4))
}

/** A check mark: selected or done. */
fun DrawScope.checkGlyph(color: Color) {
    val w = size.width
    drawPath(
        Path().apply {
            moveTo(w * 0.2f, w * 0.52f)
            lineTo(w * 0.42f, w * 0.74f)
            lineTo(w * 0.8f, w * 0.3f)
        },
        color,
        style = line(w * 0.085f)
    )
}
