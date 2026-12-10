package dev.nickolaj.pocketnix.coreui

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

// The key bar's icons, drawn in a square canvas so they need no icon library.

private fun DrawScope.line(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** ↵: a hook down from the top right, ending in an arrowhead at the left. */
internal fun DrawScope.enterGlyph(color: Color) {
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

/** A pencil pointing down to the left. */
internal fun DrawScope.pencilGlyph(color: Color) = rotate(45f) {
    val w = size.width
    val style = line(w * 0.08f)
    val (l, r) = w * 0.4f to w * 0.6f
    drawPath(
        Path().apply {
            moveTo(l, w * 0.08f)
            lineTo(r, w * 0.08f)
            lineTo(r, w * 0.72f)
            lineTo(w * 0.5f, w * 0.92f)
            lineTo(l, w * 0.72f)
            close()
        },
        color,
        style = style
    )
    drawLine(color, Offset(l, w * 0.22f), Offset(r, w * 0.22f), w * 0.08f)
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
internal fun DrawScope.chevronGlyph(color: Color, degrees: Float) = rotate(degrees) {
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
