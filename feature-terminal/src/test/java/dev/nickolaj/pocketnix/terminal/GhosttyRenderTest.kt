package dev.nickolaj.pocketnix.terminal

import android.view.KeyEvent
import dev.nickolaj.pocketnix.terminal.ghostty.CellAttr
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyEngine
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyGrid
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyLine
import dev.nickolaj.pocketnix.terminal.ghostty.GhosttyModel
import dev.nickolaj.pocketnix.terminal.ghostty.SelectedCells
import dev.nickolaj.pocketnix.terminal.ghostty.dragRows
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** The ghostty surface's way from the native terminal to what it draws; Views are stubs here, so the device has the rest. */
class GhosttyRenderTest {
    private class Backend : TerminalBackend {
        var sink: TerminalBackend.Sink? = null
        val typed = java.io.ByteArrayOutputStream()

        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
            this.sink = sink
        }

        override fun write(data: ByteArray, offset: Int, count: Int) = synchronized(typed) { typed.write(data, offset, count) }

        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
        override fun close() = Unit
    }

    private val backend = Backend()
    private lateinit var model: GhosttyModel
    private val grid = GhosttyGrid()
    private var changes = 0

    @Before
    fun start() {
        assumeTrue("no native library", GhosttyEngine.available)
        model = GhosttyEngine.model(backend, 200, "test") as GhosttyModel
        model.listener = object : TerminalModel.Listener {
            override fun screenChanged() {
                changes++
            }

            override fun titleChanged() = Unit
            override fun finished() = Unit
            override fun bell() = Unit
            override fun notify(title: String?, body: String) = Unit
            override fun copy(text: String) = Unit
            override fun colorsChanged() = Unit
        }
        model.resize(COLUMNS, ROWS, CELL_WIDTH, CELL_HEIGHT)
    }

    private fun feed(text: String) {
        val bytes = text.toByteArray()
        assertTrue(backend.sink!!.onOutput(bytes, 0, bytes.size))
        model.drainOutput()
    }

    /** Renders until the frame has it all, into [capacity] bytes each; answers the frames' row counts. */
    private fun render(full: Boolean = false, capacity: Int = 1 shl 18): List<Int> {
        val buffer = ByteBuffer.allocateDirect(capacity).order(ByteOrder.LITTLE_ENDIAN)
        val rows = ArrayList<Int>()
        var wantFull = full
        do {
            buffer.clear()
            val n = model.render(buffer, wantFull)
            wantFull = false
            buffer.limit(n)
            rows.add(buffer.getShort(6).toInt() and 0xffff)
            val more = grid.apply(buffer)
            assertFalse("the frame holds only what it says", buffer.hasRemaining())
        } while (more)
        return rows
    }

    private fun GhosttyLine.shown() = text().trimEnd()

    private fun typed() = synchronized(backend.typed) { backend.typed.toString() }

    @Test
    fun aFrameHoldsTheScreensTextAndCursor() {
        feed("one\r\ntwo")
        render()
        assertEquals(COLUMNS, grid.columns)
        assertEquals(ROWS, grid.rows)
        assertEquals("one", grid.lines[0].shown())
        assertEquals("two", grid.lines[1].shown())
        assertEquals(3, grid.cursorColumn)
        assertEquals(1, grid.cursorRow)
        assertTrue(grid.cursorVisible)
    }

    @Test
    fun onlyTheRowsThatChangedCross() {
        feed("one\r\ntwo\r\nthree")
        render()
        feed("\u001b[2;1Hsecond")
        // The cursor's old row counts too.
        assertTrue(render().sum() < ROWS)
        assertEquals("second", grid.lines[1].shown())
        assertEquals("one", grid.lines[0].shown())
        assertEquals(listOf(0), render())
    }

    @Test
    fun aFullFrameCrossesEveryRow() {
        feed("one")
        render()
        assertEquals(ROWS, render(full = true).sum())
    }

    @Test
    fun rowsThatDontFitComeInTheNextFrames() {
        for (i in 1..ROWS) feed("\u001b[$i;1Hrow $i")
        val rowBytes = 8 + COLUMNS * 15
        val frames = render(full = true, capacity = 56 + rowBytes * 2)
        assertTrue("$frames", frames.size > 1)
        assertEquals(ROWS, frames.sum())
        for (i in 1..ROWS) assertEquals("row $i", grid.lines[i - 1].shown())
    }

    @Test
    fun aRowWiderThanTheBufferIsCutShortAndTheRestBlank() {
        feed("x".repeat(COLUMNS))
        render(full = true, capacity = 56 + 8 + 15 * 3)
        assertEquals("xxx", grid.lines[0].shown())
    }

    @Test
    fun aBufferWithoutRoomForARowPacksNone() {
        feed("x")
        assertEquals(listOf(0), render(full = true, capacity = 56))
        assertEquals(COLUMNS, grid.columns)
    }

    @Test
    fun aBufferWithoutRoomForTheHeaderIsLeftAlone() {
        val buffer = ByteBuffer.allocateDirect(55).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, model.render(buffer, true))
    }

    @Test
    fun colorsAreResolvedAndTheDefaultStaysZero() {
        feed("\u001b[38;2;1;2;3;48;2;4;5;6mA\u001b[0mB")
        render()
        val line = grid.lines[0]
        assertEquals(0xff010203.toInt(), line.foreground[0])
        assertEquals(0xff040506.toInt(), line.background[0])
        assertEquals(0, line.foreground[1])
        assertEquals(0, line.background[1])
    }

    @Test
    fun boldLeavesAColourAsItIsAsDesktopsDefaultDoes() {
        model.setTheme(THEME)
        feed("\u001b[1;31mA\u001b[0;31mB\u001b[0;91mC")
        render()
        val line = grid.lines[0]
        assertEquals(line.foreground[1], line.foreground[0])
        assertNotEquals(line.foreground[2], line.foreground[0])
        assertTrue(line.attributes[0].toInt() and CellAttr.BOLD != 0)
    }

    @Test
    fun textAsDarkAsItsBackgroundStaysSoAtAMinimumContrastOfOne() {
        feed("\u001b[38;2;1;2;3;48;2;1;2;3mA")
        render()
        assertEquals(0xff010203.toInt(), grid.lines[0].foreground[0])
        assertEquals(0xff010203.toInt(), grid.lines[0].background[0])
    }

    @Test
    fun theCursorBlinksByDefaultAndAProgramCanSayOtherwise() {
        render()
        assertTrue("by default", grid.cursorBlinking)
        assertEquals("a block", 1, grid.cursorStyle)
        for ((sequence, blinking) in listOf("\u001b[2 q" to false, "\u001b[1 q" to true, "\u001b[4 q" to false, "\u001b[5 q" to true, "\u001b[?12l" to false, "\u001b[?12h" to true, "\u001b[6 q" to false, "\u001b[0 q" to true)) {
            feed(sequence)
            render()
            assertEquals(sequence, blinking, grid.cursorBlinking)
        }
        assertEquals("the default again is a block", 1, grid.cursorStyle)
    }

    @Test
    fun aResetBringsTheBlinkBack() {
        feed("\u001b[2 q")
        model.reset()
        render()
        assertTrue(grid.cursorBlinking)
    }

    @Test
    fun aResetClearsTheTextAsDesktopsDoes() {
        feed("gone")
        model.reset()
        render()
        assertEquals("", grid.lines[0].shown())
        assertEquals("", model.transcript(TerminalModel.Screen.ACTIVE))
    }

    @Test
    fun aProgramCantReadTheTitleBack() {
        feed("\u001b]2;secret\u0007\u001b[21t\u001b[5n")
        awaitTyped("\u001b[0n")
    }

    @Test
    fun aUsersCopyTrimsLineEndsButKeepsSpacesInside() {
        feed("two  words   \r\nnext")
        assertTrue(model.select(0, 0, 1, 3))
        assertEquals("two  words\nnext", model.selectionText())
    }

    @Test
    fun selectingCopiesNothingByItself() {
        val copied = ArrayList<String>()
        val listening = model.listener!!
        model.listener = object : TerminalModel.Listener by listening {
            override fun copy(text: String) {
                copied.add(text)
            }
        }
        feed("word")
        assertTrue(model.selectWord(0, 1))
        render()
        assertEquals(emptyList<String>(), copied)
        feed("\u001b]52;c;aGk=\u0007")
        assertEquals("a program's clipboard write is let through", listOf("hi"), copied)
    }

    @Test
    fun aFingersLineHeightScrollsOneRow() {
        assertEquals(1, dragRows(30f, 30))
        assertEquals(0, dragRows(29f, 30))
        assertEquals(-3, dragRows(-90f, 30))
    }

    @Test
    fun aCellsLookCrosses() {
        feed("\u001b[3;4;7;9;8;2mA\u001b[0m\u001b]8;;https://example.org\u0007L\u001b]8;;\u0007")
        render()
        val attributes = grid.lines[0].attributes[0].toInt()
        for (bit in listOf(CellAttr.ITALIC, CellAttr.UNDERLINE, CellAttr.INVERSE, CellAttr.STRIKE, CellAttr.INVISIBLE, CellAttr.FAINT)) {
            assertTrue("$bit", attributes and bit != 0)
        }
        assertTrue("a link draws underlined", grid.lines[0].attributes[1].toInt() and CellAttr.UNDERLINE != 0)
    }

    @Test
    fun aWideCellTakesTwoColumnsAndTheSecondHasNoText() {
        feed("世x")
        render()
        val line = grid.lines[0]
        assertEquals("世", line.text(0))
        assertEquals(2, line.cellColumns(0))
        assertEquals("", line.text(1))
        assertEquals("x", line.text(2))
    }

    @Test
    fun aWideCellThatWontFitLeavesABlankAtTheRowsEnd() {
        feed("x".repeat(COLUMNS - 1) + "\u4e16")
        render()
        assertEquals(" ", grid.lines[0].text(COLUMNS - 1))
        assertEquals("\u4e16", grid.lines[1].text(0))
    }

    @Test
    fun aGraphemeKeepsItsCombiningMarksAndAnOverlongOneIsCut() {
        feed("é")
        feed("\r\nz" + "́".repeat(100))
        render()
        assertEquals("é", grid.lines[0].text(0))
        assertTrue(grid.lines[1].text(0).length <= 32)
    }

    @Test
    fun aHiddenCursorAndABlinkingOneShowInTheFrame() {
        feed("\u001b[?25l")
        render()
        assertFalse(grid.cursorVisible)
        feed("\u001b[?25h\u001b[?12h")
        render()
        assertTrue(grid.cursorVisible)
        assertTrue(grid.cursorBlinking)
        feed("\u001b[?12l")
        render()
        assertFalse(grid.cursorBlinking)
    }

    @Test
    fun aCursorStyleCrosses() {
        feed("\u001b[6 q")
        render()
        assertEquals(0, grid.cursorStyle)
        feed("\u001b[4 q")
        render()
        assertEquals(2, grid.cursorStyle)
    }

    @Test
    fun reverseVideoCrossesAndTheDefaultsStayTheThemes() {
        model.setTheme(THEME)
        feed("x")
        render()
        val foreground = grid.foreground
        val background = grid.background
        feed("\u001b[?5h")
        render()
        assertTrue(grid.reverseVideo)
        assertEquals(foreground, grid.foreground)
        assertEquals(background, grid.background)
    }

    @Test
    fun aThemeAndAProgramsColoursReachTheFrame() {
        model.setTheme(THEME)
        render()
        assertEquals(THEME.background, grid.background)
        assertEquals(THEME.foreground, grid.foreground)
        assertEquals(THEME.cursor, grid.cursorColor)
        feed("\u001b]11;#102030\u0007")
        render()
        assertEquals(0xff102030.toInt(), grid.background)
    }

    @Test
    fun scrollingMovesTheViewportOverTheScrollbackAndBack() {
        for (i in 1..ROWS * 2) feed("line $i\r\n")
        render()
        assertEquals(0, grid.topRow)
        val bottom = grid.lines[0].shown()
        model.scroll(-3)
        render()
        assertEquals(-3, grid.topRow)
        assertNotEquals(bottom, grid.lines[0].shown())
        model.scrollToBottom()
        render()
        assertEquals(0, grid.topRow)
        assertEquals(bottom, grid.lines[0].shown())
    }

    /** Prints two screens of numbered lines and scrolls back three rows; the first row then shown. */
    private fun scrolledBack(): String {
        for (i in 1..ROWS * 2) feed("line $i\r\n")
        model.scroll(-3)
        render()
        assertEquals(-3, grid.topRow)
        return grid.lines[0].shown()
    }

    @Test
    fun aScrolledBackViewKeepsItsRowsAsTheKeyboardShrinksIt() {
        val first = scrolledBack()
        model.resize(COLUMNS, ROWS - 1, CELL_WIDTH, CELL_HEIGHT)
        feed("more\r\n")
        render()
        assertEquals(first, grid.lines[0].shown())
    }

    @Test
    fun aScrollSentAsKeysIsNoTyping() {
        scrolledBack()
        assertTrue(model.scrollKey(KeyEvent.KEYCODE_DPAD_UP))
        render()
        assertEquals(-3, grid.topRow)
    }

    @Test
    fun aResetGoesToTheBottom() {
        for (reset in listOf({ feed("\u001bc") }, { model.reset() })) {
            scrolledBack()
            reset()
            render()
            assertEquals(0, grid.topRow)
        }
    }

    @Test
    fun aPromptJumpedToStaysAtTheTopAsOutputArrives() {
        feed("\u001b]133;A\u0007prompt\r\n")
        for (i in 1..ROWS * 2) feed("line $i\r\n")
        model.scrollToPrompt(-1)
        for (i in 1..ROWS) feed("more $i\r\n")
        render()
        assertEquals("prompt", grid.lines[0].shown())
    }

    @Test
    fun aSelectionsCellsAndTextCross() {
        feed("hello world")
        assertTrue(model.select(0, 0, 0, 4))
        assertEquals("hello", model.selectionText())
        render()
        assertEquals(0, grid.lines[0].selectedFrom)
        assertEquals(4, grid.lines[0].selectedTo)
        assertEquals(-1, grid.lines[1].selectedFrom)
        val cells = grid.selection!!
        assertEquals(0, cells.startRow)
        assertEquals(0, cells.startColumn)
        assertEquals(0, cells.endRow)
        assertEquals(4, cells.endColumn)
        model.clearSelection()
        render()
        assertNull(grid.selection)
        assertEquals(-1, grid.lines[0].selectedFrom)
        assertNull(model.selectionText())
    }

    @Test
    fun aSelectionReadsInOrderWhicheverEndCameFirst() {
        feed("hello\r\nworld")
        assertTrue(model.select(1, 2, 0, 3))
        render()
        val cells = grid.selection!!
        assertEquals(0, cells.startRow)
        assertEquals(3, cells.startColumn)
        assertEquals(1, cells.endRow)
        assertEquals(2, cells.endColumn)
        assertEquals("lo\nwor", model.selectionText())
    }

    @Test
    fun aSelectionFollowsItsTextAsItScrolls() {
        feed("target\r\n")
        assertTrue(model.select(0, 0, 0, 5))
        for (i in 1..ROWS) feed("line $i\r\n")
        render()
        assertTrue(grid.selection!!.startRow < 0)
        assertEquals("target", model.selectionText())
    }

    @Test
    fun aSelectionReachesIntoTheScrollback() {
        for (i in 1..ROWS * 2) feed("line $i\r\n")
        val first = -model.scrollbackRows(TerminalModel.Screen.ACTIVE)
        assertTrue(model.select(first, 0, first, 5))
        assertEquals("line 1", model.selectionText())
    }

    @Test
    fun aRowThatIsntThereSelectsNothingAndAColumnPastTheEndIsClamped() {
        feed("hello")
        assertFalse(model.select(-1, 0, 0, 1))
        assertFalse(model.select(0, 0, ROWS, 1))
        assertNull(model.selectionText())
        assertTrue(model.select(0, -5, 0, COLUMNS * 2))
        assertEquals("hello", model.selectionText())
    }

    @Test
    fun aLongPressSelectsAWhitespaceBoundedWord() {
        feed("one key:value(x)/to-file.txt three")
        assertTrue(model.selectWord(0, 10))
        assertEquals("key:value(x)/to-file.txt", model.selectionText())
    }

    @Test
    fun aLongPressOnABlankSelectsItsCell() {
        feed("one two")
        assertTrue(model.selectWord(0, 3))
        render()
        assertEquals(3, grid.selection!!.startColumn)
        assertEquals(3, grid.selection!!.endColumn)
    }

    @Test
    fun aLongPressOnAnEmptyRowSelectsItsCell() {
        assertTrue(model.selectWord(ROWS - 1, 5))
        render()
        assertEquals(SelectedCells(ROWS - 1, 5, ROWS - 1, 5), grid.selection)
    }

    @Test
    fun aLongPressOffTheGridSelectsNothing() {
        assertFalse(model.selectWord(ROWS, 0))
        assertFalse(model.selectWord(-1, 0))
    }

    @Test
    fun aTapFindsTheLinkUnderItInTheViewport() {
        feed("\u001b]8;;https://example.org\u0007link\u001b]8;;\u0007 plain")
        assertEquals("https://example.org", model.hyperlinkAt(0, 2))
        assertNull(model.hyperlinkAt(0, 6))
        assertNull(model.hyperlinkAt(ROWS, 0))
    }

    @Test
    fun aMouseEventIsEncodedByTheProgramsModes() {
        model.mouse(MOUSE_PRESS, MOUSE_LEFT, 0f, 0f, 0)
        assertEquals("no program asked", "", typed())
        feed("\u001b[?1000h\u001b[?1006h")
        val x = 2.5f * CELL_WIDTH
        val y = 1.5f * CELL_HEIGHT
        model.mouse(MOUSE_PRESS, MOUSE_LEFT, x, y, 0)
        model.mouse(MOUSE_RELEASE, MOUSE_LEFT, x, y, 0)
        model.mouse(MOUSE_PRESS, MOUSE_WHEEL_UP, x, y, 0)
        model.mouse(MOUSE_PRESS, MOUSE_WHEEL_DOWN, x, y, 0)
        awaitTyped("\u001b[<0;3;2M\u001b[<0;3;2m\u001b[<64;3;2M\u001b[<65;3;2M")
    }

    @Test
    fun aHeldButtonsMotionReportsAsDragging() {
        feed("\u001b[?1002h\u001b[?1006h")
        model.mouse(MOUSE_MOTION, MOUSE_LEFT, 8.5f * CELL_WIDTH, 0.5f * CELL_HEIGHT, 0)
        awaitTyped("\u001b[<32;9;1M")
    }

    private fun awaitTyped(expected: String) {
        val deadline = System.currentTimeMillis() + 5000
        while (typed() != expected && System.currentTimeMillis() < deadline) Thread.yield()
        assertEquals(expected, typed())
    }

    @Test
    fun aHoldKeepsTheFrameTheProgramLeftUntilItEnds() {
        feed("before")
        render()
        changes = 0
        feed("\u001b[?2026h\r\nhalf")
        assertEquals(0, changes)
        render()
        assertEquals("before", grid.lines[0].shown())
        assertEquals("", grid.lines[1].shown())
        feed(" done\u001b[?2026l")
        assertTrue(changes > 0)
        render()
        assertEquals("half done", grid.lines[1].shown())
    }

    @Test
    fun aHoldTakesTheFrameFinishedBeforeItInTheSameBatch() {
        feed("\u001b[?2026hA\u001b[?2026l\u001b[?2026hB")
        assertTrue("the finished frame is drawn though another began", changes > 0)
        render()
        assertEquals("A", grid.lines[0].shown())
    }

    @Test
    fun aProgramThatHoldsTooLongIsLetGoOf() {
        feed("\u001b[?2026hstuck")
        render()
        assertEquals("", grid.lines[0].shown())
        changes = 0
        model.endHeldFrame()
        assertTrue(changes > 0)
        render()
        assertEquals("stuck", grid.lines[0].shown())
        changes = 0
        feed(" and on")
        assertTrue("its output shows again", changes > 0)
        render()
        assertEquals("stuck and on", grid.lines[0].shown())
    }

    @Test
    fun aResetEmptiesTheFrameAndEndsAHold() {
        feed("text\u001b[?2026h")
        model.reset()
        render()
        assertEquals("", grid.lines[0].shown())
        feed("after")
        render()
        assertEquals("after", grid.lines[0].shown())
    }

    @Test
    fun aResizeSendsEveryRowAtTheNewSize() {
        feed("text")
        render()
        model.resize(COLUMNS / 2, ROWS - 2, CELL_WIDTH, CELL_HEIGHT)
        render()
        assertEquals(COLUMNS / 2, grid.columns)
        assertEquals(ROWS - 2, grid.rows)
        assertEquals("text", grid.lines[0].shown())
    }

    @Test
    fun aRunBreaksAtACursorASelectionALookAndAMismeasuredCell() {
        feed("aa\u001b[31mbb\u001b[0mcc世dd\u001b[32mee\u001b[0m")
        render()
        val line = grid.lines[0]
        line.selectedFrom = 4
        line.selectedTo = 4
        val runs = ArrayList<List<Any>>()
        // Each char is a column wide, but for the wide one, which is drawn as measured: one column's worth, to be scaled.
        line.forEachRun(cursorColumn = 1, fontWidth = 10f, measure = { _, _, count -> count * 10f }) { column, columns, _, count, measured, cursor, selected ->
            runs.add(listOf(column, columns, count, measured, cursor, selected))
        }
        assertEquals(
            listOf(
                listOf(0, 1, 1, 10f, false, false),
                listOf(1, 1, 1, 10f, true, false),
                listOf(2, 2, 2, 20f, false, false),
                listOf(4, 1, 1, 10f, false, true),
                listOf(5, 1, 1, 10f, false, false),
                listOf(6, 2, 1, 10f, false, false),
                listOf(8, 2, 2, 20f, false, false),
                listOf(10, 2, 2, 20f, false, false),
                listOf(12, COLUMNS - 12, COLUMNS - 12, (COLUMNS - 12) * 10f, false, false)
            ),
            runs
        )
    }

    @Test
    fun aRunTakesAWideCellWhoseCursorIsOnItsSecondHalf() {
        feed("世")
        render()
        val runs = ArrayList<Pair<Int, Boolean>>()
        grid.lines[0].forEachRun(cursorColumn = 1, fontWidth = 10f, measure = { _, _, count -> count * 20f }) { column, _, _, _, _, cursor, _ ->
            runs.add(column to cursor)
        }
        assertEquals(0 to true, runs[0])
    }

    private companion object {
        val THEME = TerminalPalette(IntArray(256) { 0xff000000.toInt() or it }, 0xffa0b0c0.toInt(), 0xff010203.toInt(), 0xfff0e0d0.toInt())
        const val COLUMNS = 40
        const val ROWS = 10
        const val CELL_WIDTH = 8
        const val CELL_HEIGHT = 16

        // ghostty_shim.h's pn_mouse, whose buttons are GhosttyMouseButton's.
        const val MOUSE_PRESS = 0
        const val MOUSE_RELEASE = 1
        const val MOUSE_MOTION = 2
        const val MOUSE_LEFT = 1
        const val MOUSE_WHEEL_UP = 4
        const val MOUSE_WHEEL_DOWN = 5
    }
}
