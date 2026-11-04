package dev.nickolaj.pocketnix.terminal.ghostty

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.util.SparseIntArray
import kotlin.math.abs
import kotlin.math.ceil

/** Draws a [GhosttyGrid] in one font, as Termux's renderer draws its emulator: the metrics match, so a screen fits the same rows on either. */
internal class GhosttyRenderer(val textSize: Int, val typeface: Typeface) {
    private val paint = Paint().apply {
        setTypeface(this@GhosttyRenderer.typeface)
        isAntiAlias = true
        textSize = this@GhosttyRenderer.textSize.toFloat()
        // Programming fonts' ligatures, which a run's text shapes into by itself.
        fontFeatureSettings = "'liga' on, 'calt' on"
    }

    val lineSpacing = ceil(paint.fontSpacing).toInt()
    private val ascent = ceil(paint.ascent()).toInt()

    /** What a row's top is below the view's, and its baseline above its bottom. */
    val lineSpacingAndAscent = lineSpacing + ascent
    val fontWidth = paint.measureText("X")

    // Widths as first measured: box drawing and prompt glyphs otherwise cost a measure per cell per frame.
    private val measures = SparseIntArray()

    fun measure(chars: CharArray, start: Int, count: Int): Float {
        if (count > 2) return paint.measureText(chars, start, count)
        val key = if (count == 2) Character.toCodePoint(chars[start], chars[start + 1]) else chars[start].code
        val i = measures.indexOfKey(key)
        if (i >= 0) return Float.fromBits(measures.valueAt(i))
        val width = paint.measureText(chars, start, count)
        if (measures.size() >= MAX_MEASURES) measures.clear()
        measures.put(key, width.toRawBits())
        return width
    }

    /** Draws [grid], leaving out its cursor unless [cursorOn], a blink's other half. */
    fun draw(canvas: Canvas, grid: GhosttyGrid, cursorOn: Boolean) {
        canvas.drawColor(if (grid.reverseVideo) grid.foreground else grid.background, PorterDuff.Mode.SRC)
        var bottom = lineSpacingAndAscent.toFloat()
        for ((y, line) in grid.lines.withIndex()) {
            bottom += lineSpacing
            val cursorColumn = if (cursorOn && grid.cursorVisible && y == grid.cursorRow) grid.cursorColumn else -1
            line.forEachRun(cursorColumn, fontWidth, ::measure) { column, columns, start, count, measured, cursor, selected ->
                drawRun(canvas, grid, line, bottom, column, columns, start, count, measured, cursor, selected)
            }
        }
    }

    private fun drawRun(canvas: Canvas, grid: GhosttyGrid, line: GhosttyLine, bottom: Float, column: Int, columns: Int, start: Int, count: Int, measured: Float, cursor: Boolean, selected: Boolean) {
        val attributes = line.attributes[column].toInt()
        var fore = line.foreground[column].takeIf { it != 0 } ?: grid.foreground
        var back = line.background[column].takeIf { it != 0 } ?: grid.background
        val bar = grid.cursorStyle == CURSOR_BAR
        val underline = grid.cursorStyle == CURSOR_UNDERLINE
        val swapCursor = cursor && !bar && !underline
        val inverse = attributes and CellAttr.INVERSE != 0
        if ((grid.reverseVideo || swapCursor || selected) != inverse) {
            val swap = fore
            fore = back
            back = swap
        }

        var left = column * fontWidth
        var right = left + columns * fontWidth
        // A cell whose text doesn't fill its columns is drawn scaled to them.
        val measuredColumns = measured / fontWidth
        val scaled = measuredColumns > 0f && abs(measuredColumns - columns) > GhosttyLine.WIDTH_TOLERANCE
        if (scaled) {
            canvas.save()
            canvas.scale(columns / measuredColumns, 1f)
            left *= measuredColumns / columns
            right *= measuredColumns / columns
        }
        if (back != grid.background) {
            paint.color = back
            canvas.drawRect(left, bottom - lineSpacingAndAscent + ascent, right, bottom, paint)
        }
        if (cursor) {
            paint.color = grid.cursorColor
            var height = (lineSpacingAndAscent - ascent).toFloat()
            var cursorRight = right
            if (underline) {
                height /= 4f
            } else if (bar) {
                cursorRight -= (right - left) * 3 / 4
            }
            canvas.drawRect(left, bottom - height, cursorRight, bottom, paint)
        }
        if (attributes and CellAttr.INVISIBLE == 0) {
            paint.isFakeBoldText = attributes and CellAttr.BOLD != 0
            paint.isUnderlineText = attributes and CellAttr.UNDERLINE != 0
            paint.textSkewX = if (attributes and CellAttr.ITALIC != 0) ITALIC_SKEW else 0f
            paint.isStrikeThruText = attributes and CellAttr.STRIKE != 0
            paint.color = if (attributes and CellAttr.FAINT != 0) dim(fore) else fore
            canvas.drawTextRun(line.chars, start, count, start, count, left, bottom - lineSpacingAndAscent, false, paint)
        }
        if (scaled) canvas.restore()
    }

    // xterm's dim, by way of libvte: what Termux's renderer does too.
    private fun dim(color: Int): Int {
        val r = (color shr 16 and 0xff) * 2 / 3
        val g = (color shr 8 and 0xff) * 2 / 3
        val b = (color and 0xff) * 2 / 3
        return (0xff shl 24) or (r shl 16) or (g shl 8) or b
    }

    private companion object {
        const val CURSOR_BAR = 0
        const val CURSOR_UNDERLINE = 2
        const val MAX_MEASURES = 4096
        const val ITALIC_SKEW = -0.35f
    }
}
