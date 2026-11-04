package dev.nickolaj.pocketnix.terminal.ghostty

import java.nio.ByteBuffer
import kotlin.math.abs

/** A cell's look, from `ghostty_shim.h`'s `PN_CELL_*`. */
internal object CellAttr {
    const val BOLD = 1
    const val ITALIC = 2
    const val FAINT = 4
    const val INVERSE = 8
    const val INVISIBLE = 16
    const val STRIKE = 32
    const val UNDERLINE = 64
}

/** A selection's cells in reading order; rows count from the active area's first, scrollback's being negative. */
internal data class SelectedCells(val startRow: Int, val startColumn: Int, val endRow: Int, val endColumn: Int)

/**
 * What the screen shows, kept up to date from the native frames: only the rows
 * that changed cross per frame, and a draw reads all of them from here.
 * `ghostty_shim.h`'s `pn_render` is the other side of the format.
 */
internal class GhosttyGrid {
    var columns = 0
        private set
    var rows = 0
        private set
    var lines: Array<GhosttyLine> = emptyArray()
        private set

    /** Its column, -1 off screen. */
    var cursorColumn = -1
        private set
    var cursorRow = -1
        private set
    var cursorVisible = false
        private set

    /** Whether the cursor blinks: by default, until the program's DECSCUSR or mode 12 says not. [CursorBlink] keeps the time. */
    var cursorBlinking = false
        private set

    /** 0 bar, 1 block, 2 underline, 3 hollow. */
    var cursorStyle = 1
        private set
    var foreground = 0
        private set
    var background = 0
        private set
    var cursorColor = 0
        private set
    var reverseVideo = false
        private set
    var selection: SelectedCells? = null
        private set

    /** The scrollable area's rows, the viewport's first of them and how many it shows. */
    var scrollTotal = 0
        private set
    var scrollOffset = 0
        private set
    var scrollLength = 0
        private set

    /** The viewport's first row, counted as [SelectedCells]' are. */
    val topRow: Int get() = scrollOffset + scrollLength - scrollTotal

    /** Takes in a frame of little-endian [frame], to its limit; true if more rows wait for the next. */
    fun apply(frame: ByteBuffer): Boolean {
        val newColumns = frame.getShort().toInt() and 0xffff
        val newRows = frame.getShort().toInt() and 0xffff
        val flags = frame.get().toInt()
        cursorStyle = frame.get().toInt()
        val packed = frame.getShort().toInt() and 0xffff
        cursorColumn = frame.getInt()
        cursorRow = frame.getInt()
        foreground = frame.getInt()
        background = frame.getInt()
        cursorColor = frame.getInt()
        scrollTotal = frame.getInt()
        scrollOffset = frame.getInt()
        scrollLength = frame.getInt()
        val startRow = frame.getInt()
        val startColumn = frame.getInt()
        val endRow = frame.getInt()
        val endColumn = frame.getInt()
        cursorVisible = flags and FLAG_CURSOR_VISIBLE != 0
        cursorBlinking = flags and FLAG_CURSOR_BLINKING != 0
        reverseVideo = flags and FLAG_REVERSE != 0
        selection = if (flags and FLAG_SELECTION != 0) SelectedCells(startRow, startColumn, endRow, endColumn) else null
        if (newColumns != columns || newRows != rows) {
            columns = newColumns
            rows = newRows
            lines = Array(rows) { GhosttyLine(columns) }
        }
        repeat(packed) { readRow(frame) }
        return flags and FLAG_MORE != 0
    }

    private fun readRow(frame: ByteBuffer) {
        val y = frame.getShort().toInt() and 0xffff
        val cells = frame.getShort().toInt() and 0xffff
        val first = frame.getShort().toInt() and 0xffff
        val last = frame.getShort().toInt() and 0xffff
        val line = lines[y]
        line.selectedFrom = if (first == NOT_SELECTED) -1 else first
        line.selectedTo = if (last == NOT_SELECTED) -1 else last
        line.read(frame, cells)
    }

    private companion object {
        // ghostty_shim.h's PN_FRAME_*.
        const val FLAG_MORE = 1
        const val FLAG_CURSOR_VISIBLE = 2
        const val FLAG_CURSOR_BLINKING = 4
        const val FLAG_REVERSE = 8
        const val FLAG_SELECTION = 16
        const val NOT_SELECTED = 0xffff
    }
}

/** The rows a finger's drag of [distance] pixels scrolls: desktop Ghostty's precision scrolling at its default multiplier of 1. */
internal fun dragRows(distance: Float, lineSpacing: Int): Int = (distance / lineSpacing).toInt()

/** One row of [GhosttyGrid]. Every cell has text, a blank's being a space, but the second half of a wide one. */
internal class GhosttyLine(val columns: Int) {
    val foreground = IntArray(columns)
    val background = IntArray(columns)
    val attributes = ByteArray(columns)
    private val width = ByteArray(columns)
    private val charStart = IntArray(columns + 1)
    var chars = CharArray(columns)
        private set

    /** Selected columns, inclusive; -1 for none. */
    var selectedFrom = -1
    var selectedTo = -1

    init {
        clear(0, 0)
    }

    // Cells the row was cut short of read as blanks.
    private fun clear(from: Int, charsFrom: Int) {
        ensureChars(charsFrom + columns - from)
        var at = charsFrom
        for (column in from until columns) {
            foreground[column] = 0
            background[column] = 0
            attributes[column] = 0
            width[column] = WIDTH_ONE
            charStart[column] = at
            chars[at++] = ' '
        }
        charStart[columns] = at
    }

    private fun ensureChars(size: Int) {
        if (size > chars.size) chars = chars.copyOf(maxOf(size, chars.size * 2))
    }

    fun read(frame: ByteBuffer, cells: Int) {
        var at = 0
        for (column in 0 until cells) {
            foreground[column] = frame.getInt()
            background[column] = frame.getInt()
            attributes[column] = frame.get()
            var cellWidth = frame.get()
            val codePoints = frame.get().toInt()
            charStart[column] = at
            ensureChars(at + maxOf(1, codePoints) * 2 + columns - column)
            // A wide cell that wouldn't fit leaves a spacer at the row's end, which no wide cell precedes.
            if (cellWidth == WIDTH_SPACER && (column == 0 || width[column - 1] != WIDTH_TWO)) cellWidth = WIDTH_ONE
            width[column] = cellWidth
            if (codePoints == 0) {
                if (cellWidth != WIDTH_SPACER) chars[at++] = ' '
            } else {
                repeat(codePoints) { at += Character.toChars(frame.getInt(), chars, at) }
            }
        }
        clear(cells, at)
    }

    /** The cell's text as a string, wide cells' second halves empty. */
    fun text(column: Int): String = String(chars, charStart[column], charStart[column + 1] - charStart[column])

    /** The row's text, one string per cell joined. */
    fun text(): String = String(chars, 0, charStart[columns])

    /**
     * Splits the row into runs to draw alike, left to right: cells of one look, in
     * or out of the cursor and the selection together, with a cell whose [measure]d
     * text doesn't fill its columns of [fontWidth] alone, to be scaled to them.
     *
     * [run] gets the first column, its columns, the first char and how many, the
     * measured width and whether it's the cursor's and the selection's.
     */
    inline fun forEachRun(cursorColumn: Int, fontWidth: Float, measure: (CharArray, Int, Int) -> Float, run: (Int, Int, Int, Int, Float, Boolean, Boolean) -> Unit) {
        var start = 0
        var measured = 0f
        var runCursor = false
        var runSelected = false
        var runOff = false
        var column = 0
        while (column < columns) {
            val cells = cellColumns(column)
            val first = charStartOf(column)
            val count = charStartOf(column + cells) - first
            val width = measure(chars, first, count)
            val cursor = cursorColumn == column || (cells == 2 && cursorColumn == column + 1)
            val selected = column in selectedFrom..selectedTo
            val off = abs(width / fontWidth - cells) > WIDTH_TOLERANCE
            if (column > start && (cursor != runCursor || selected != runSelected || off || runOff || !sameLook(start, column))) {
                run(start, column - start, charStartOf(start), first - charStartOf(start), measured, runCursor, runSelected)
                start = column
                measured = 0f
            }
            if (column == start) {
                runCursor = cursor
                runSelected = selected
                runOff = off
            }
            measured += width
            column += cells
        }
        if (columns > 0) run(start, columns - start, charStartOf(start), charStartOf(columns) - charStartOf(start), measured, runCursor, runSelected)
    }

    /** The columns the cell at [column] takes, 1 or 2. */
    fun cellColumns(column: Int): Int = if (width[column] == WIDTH_TWO && column + 1 < columns) 2 else 1

    fun charStartOf(column: Int): Int = charStart[column]

    fun sameLook(a: Int, b: Int): Boolean = foreground[a] == foreground[b] && background[a] == background[b] && attributes[a] == attributes[b]

    companion object {
        // ghostty_shim.h's width byte.
        private const val WIDTH_ONE: Byte = 0
        private const val WIDTH_TWO: Byte = 1
        private const val WIDTH_SPACER: Byte = 2

        const val WIDTH_TOLERANCE = 0.01f
    }
}
