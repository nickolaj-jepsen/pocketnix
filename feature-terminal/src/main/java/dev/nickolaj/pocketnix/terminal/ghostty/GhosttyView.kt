package dev.nickolaj.pocketnix.terminal.ghostty

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Typeface
import android.os.SystemClock
import android.text.InputType
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.Scroller
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.Modifier
import dev.nickolaj.pocketnix.terminal.PointerEvent
import dev.nickolaj.pocketnix.terminal.TerminalKeyboard
import dev.nickolaj.pocketnix.terminal.TerminalMouse
import dev.nickolaj.pocketnix.terminal.TerminalSurface
import dev.nickolaj.pocketnix.terminal.TypedInto
import dev.nickolaj.pocketnix.terminal.isModifier
import dev.nickolaj.pocketnix.terminal.plainAccent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Draws a [GhosttyModel] on a Canvas and takes its input, much as the Termux view
 * does for its own: this is what a tab with the other engine has to
 * feel like. Its one clock is the cursor's blink, which runs only while it's on
 * screen and focused, so detached or hidden it does nothing.
 */
@SuppressLint("ViewConstructor")
internal class GhosttyView(context: Context, private val client: TerminalSurface.Client) : View(context) {
    var model: GhosttyModel? = null
        private set

    val grid = GhosttyGrid()
    val selection = GhosttySelection(this, client)

    private var renderer = GhosttyRenderer(DEFAULT_TEXT_PX, Typeface.MONOSPACE)
    private val frame = ByteBuffer.allocateDirect(FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    private var wantFullFrame = true
    private var sized = false
    private var sizedColumns = 0
    private var sizedRows = 0
    private var sizedCellWidth = 0
    private var sizedCellHeight = 0
    private val scroller = Scroller(context)
    private var fling: Fling? = null
    private val touch = TerminalTouch(ViewConfiguration.getDoubleTapTimeout().toLong())
    private var scaleFactor = 1f

    private val keyboard = TerminalKeyboard(
        this,
        object : TypedInto {
            override val attached get() = model != null
            override fun type(text: String) = typeText(text)
            override fun key(keyCode: Int) = keyDown(keyCode, KeyEvent(KeyEvent.ACTION_DOWN, keyCode)).let {}
            override fun paste(text: String) = model?.paste(text, submit = false).let {}
            override fun write(text: String) = model?.write(text).let {}
        },
        client::pasteRequested
    )

    private val mouse = TerminalMouse(
        context,
        object : TerminalMouse.Target {
            override val selecting get() = selection.active
            override val programGetsMouse get() = model?.let(::programGetsMouse) == true

            override fun send(what: TerminalMouse.Button, at: PointerEvent) {
                val action = when (what) {
                    TerminalMouse.Button.PRESS -> MOUSE_PRESS
                    TerminalMouse.Button.MOTION -> MOUSE_MOTION
                    TerminalMouse.Button.RELEASE -> MOUSE_RELEASE
                }
                sendMouse(cellAt(at.x, at.y, at.metaState), action, MOUSE_LEFT)
            }

            override fun onTap(x: Float, y: Float) {
                requestFocus()
                client.onTap(x, y)
            }

            override fun onContextMenu(x: Float, y: Float) = client.onContextMenu(x, y)

            override fun onPaste() {
                requestFocus()
                client.pasteRequested()
            }
        }
    )

    /** Where the program is told of the mouse: a cell on screen, and the modifiers held there. */
    private class MouseCell(val column: Int, val row: Int, val metaState: Int)

    // The wheel events of a drag, and of its fling, stay at the cell it began to scroll on.
    private var dragCell: MouseCell? = null

    val fontWidth: Float get() = renderer.fontWidth

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean = onDrag(e2, dy)

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean = onFlung(e2, velocityY)

            override fun onSingleTapUp(e: MotionEvent): Boolean = onTapped(e)

            override fun onLongPress(e: MotionEvent) = onLongPressed(e)
        }
    ).apply {
        // The detector takes the listener above for one, and then swallows a drag begun soon after a tap.
        setOnDoubleTapListener(null)
    }

    private val scales = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                touch.pinched()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (model == null || selection.active) return true
                scaleFactor = client.onScale(scaleFactor * detector.scaleFactor)
                return true
            }
        }
    ).apply { isQuickScaleEnabled = false }

    private val blinkTick: Runnable = Runnable {
        blink.tick()
        invalidate()
    }
    private val blink: CursorBlink = CursorBlink(schedule = { postDelayed(blinkTick, it) }, cancel = { removeCallbacks(blinkTick) }, now = SystemClock::uptimeMillis)

    init {
        isVerticalScrollBarEnabled = true
    }

    fun attach(model: GhosttyModel) {
        settle()
        mouse.release()
        selection.stop()
        this.model = model
        wantFullFrame = true
        sized = false
        model.scrollToBottom()
        updateSize()
        invalidate()
    }

    fun detach() {
        settle()
        mouse.release()
        selection.stop()
        stopFling()
        model = null
        updateBlink()
        invalidate()
    }

    fun screenChanged() {
        if (!isAttachedToWindow) return
        blink.outputArrived()
        postInvalidateOnAnimation()
    }

    fun setTextSize(px: Int) {
        renderer = GhosttyRenderer(px, renderer.typeface)
        updateSize()
        invalidate()
    }

    fun setTypeface(typeface: Typeface) {
        renderer = GhosttyRenderer(renderer.textSize, typeface)
        updateSize()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = updateSize()

    // Termux's sums, so that a screen fits the same size on either engine.
    private fun updateSize() {
        val m = model ?: return
        if (width == 0 || height == 0) return
        val columns = maxOf(MIN_SIZE, (width / renderer.fontWidth).toInt())
        val rows = maxOf(MIN_SIZE, (height - renderer.lineSpacingAndAscent) / renderer.lineSpacing)
        if (sized && columns == sizedColumns && rows == sizedRows && cellWidth() == sizedCellWidth && renderer.lineSpacing == sizedCellHeight) return
        sized = true
        sizedColumns = columns
        sizedRows = rows
        sizedCellWidth = cellWidth()
        sizedCellHeight = renderer.lineSpacing
        m.resize(columns, rows, cellWidth(), renderer.lineSpacing)
        invalidate()
    }

    private fun cellWidth() = renderer.fontWidth.toInt()

    override fun onCheckIsTextEditor() = true

    override fun isOpaque() = true

    override fun onDraw(canvas: Canvas) {
        val m = model
        if (m == null) {
            canvas.drawColor(BLANK)
            return
        }
        val start = System.nanoTime()
        guard("drawing the terminal") {
            pump()
            updateBlink()
            renderer.draw(canvas, grid, blink.visible)
            selection.render(grid)
        }
        m.counters.drew(start)
        client.drawn()
    }

    private fun updateBlink() = blink.update(model != null && isAttachedToWindow && isShown && hasWindowFocus() && isFocused && grid.cursorVisible && grid.cursorBlinking && grid.cursorRow >= 0)

    // A frame is what changed, and may not hold it all: a row per call at the least, so this ends.
    private fun pump() {
        val m = model ?: return
        var full = wantFullFrame
        wantFullFrame = false
        do {
            frame.clear()
            val n = m.render(frame, full)
            full = false
            if (n == 0) return
            frame.limit(n)
        } while (grid.apply(frame))
    }

    override fun computeVerticalScrollRange() = if (model == null) 1 else grid.scrollTotal

    override fun computeVerticalScrollExtent() = if (model == null) 1 else grid.scrollLength

    override fun computeVerticalScrollOffset() = if (model == null) 1 else grid.scrollOffset

    /** The column under view-relative [x]. */
    fun columnAt(x: Float): Int = (x / renderer.fontWidth).toInt()

    // The viewport's row under view-relative [y].
    private fun viewportRowAt(y: Float): Int = ((y - renderer.lineSpacingAndAscent) / renderer.lineSpacing).toInt()

    /** The selection's row, counted as [SelectedCells]', a handle at view-relative [y] marks. */
    fun rowAtHandle(y: Int): Int = (y - HANDLE_OFFSET) / renderer.lineSpacing + grid.topRow

    /** The view-relative x of a column's left edge. */
    fun pointX(column: Int): Int = (minOf(column, grid.columns) * renderer.fontWidth).roundToInt()

    /** The view-relative y of the top of a row counted as [SelectedCells]'. */
    fun pointY(row: Int): Int = (row - grid.topRow) * renderer.lineSpacing

    fun hyperlinkAt(x: Float, y: Float): String? {
        if (x < 0) return null
        return model?.hyperlinkAt(viewportRowAt(y), columnAt(x))
    }

    fun jumpToPrompt(delta: Int) {
        val m = model ?: return
        m.scrollToPrompt(delta)
        invalidate()
    }

    fun copyCells(startRow: Int, startColumn: Int, endRow: Int, endColumn: Int): String? {
        val m = model ?: return null
        if (!isLaidOut || !m.select(startRow, startColumn, endRow, endColumn)) return null
        return selection.copy()
    }

    private fun onTapped(e: MotionEvent): Boolean {
        if (model == null || mouse.touchpadGesture || !touch.taps(e.eventTime)) return true
        if (selection.active) {
            selection.stop()
            return true
        }
        requestFocus()
        client.onTap(e.x, e.y)
        return true
    }

    private fun onLifted(e: MotionEvent) {
        val m = model ?: return
        if (programGetsMouse(m) && !e.isFromSource(InputDevice.SOURCE_MOUSE) && !selection.active && touch.clicks) {
            val cell = cellAt(e.x, e.y, e.metaState)
            sendMouse(cell, MOUSE_PRESS, MOUSE_LEFT)
            sendMouse(cell, MOUSE_RELEASE, MOUSE_LEFT)
        }
    }

    private fun programGetsMouse(m: GhosttyModel) = programGetsMouse(m.mouseTracking, grid.topRow)

    private fun touchReachesProgram(m: GhosttyModel) = programGetsMouse(m) && touch.reachesProgram

    private fun onDrag(e: MotionEvent, dy: Float): Boolean {
        val m = model ?: return true
        scrollBy(dragCell(e), touch.drag(dy, renderer.lineSpacing), touchReachesProgram(m))
        return true
    }

    private fun dragCell(e: MotionEvent) = dragCell ?: cellAt(e.x, e.y, e.metaState).also { dragCell = it }

    private fun onFlung(e: MotionEvent, velocityY: Float): Boolean {
        val m = model ?: return true
        if (!touch.flings) return true
        stopFling()
        // The edges are where the terminal is now, not where it was drawn last.
        pump()
        val toProgram = touchReachesProgram(m)
        val range = if (toProgram) -grid.rows / 2..grid.rows / 2 else flingRange(grid.topRow, grid.scrollOffset)
        scroller.fling(0, 0, 0, -(velocityY * FLING_SCALE).toInt(), 0, 0, range.first, range.last)
        fling = Fling(m, dragCell(e), toProgram, range.last).also(::post)
        return true
    }

    /** Ends the fling that runs; the rows it had left, 0 without one. */
    private fun stopFling(): Int {
        fling?.let(::removeCallbacks)
        fling = null
        val left = if (scroller.isFinished) 0 else scroller.finalY - scroller.currY
        scroller.abortAnimation()
        return left
    }

    /** Scrolls [m] on as [scroller] says, by rows and not to one: output moves the rows on meanwhile. */
    private inner class Fling(private val m: GhosttyModel, private val cell: MouseCell, private val toProgram: Boolean, private val bottom: Int) : Runnable {
        private val tracking = m.mouseTracking
        private val alternate = m.alternateScreen
        private val returns = m.returnsToBottom
        private var lastY = 0

        // Another screen, or a view that typing brought back to the bottom, isn't the one that was flung.
        private fun goesOn() = isAttachedToWindow && model === m && tracking == m.mouseTracking && alternate == m.alternateScreen && returns == m.returnsToBottom

        override fun run() {
            if (scroller.isFinished) return
            if (!goesOn()) {
                stopFling()
                return
            }
            val more = scroller.computeScrollOffset()
            val rows = scroller.currY - lastY
            lastY = scroller.currY
            // Output since the start has moved the bottom on, so reaching it is no count of rows.
            if (!toProgram && rows > 0 && lastY == bottom) {
                if (m.scrollToBottom()) invalidate()
                stopFling()
                return
            }
            scrollBy(cell, rows, toProgram)
            if (more) post(this)
        }
    }

    private fun onLongPressed(e: MotionEvent) {
        if (model == null || scales.isInProgress || mouse.touchpadGesture || selection.active) return
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (requestFocus()) selection.startWord(viewportRowAt(e.y), columnAt(e.x))
        touch.longPressed()
    }

    /** Scrolls the program that reads the mouse, at [cell], with [toProgram], or else less and its like, or the view. */
    private fun scrollBy(cell: MouseCell, rowsDown: Int, toProgram: Boolean) {
        val m = model ?: return
        if (rowsDown == 0) return
        val up = rowsDown < 0
        val rows = abs(rowsDown)
        when {
            toProgram -> repeat(rows) { sendMouse(cell, MOUSE_PRESS, if (up) MOUSE_WHEEL_UP else MOUSE_WHEEL_DOWN) }

            // What makes less scroll, which takes the alternate screen without a mouse.
            m.alternateScreen -> repeat(rows) { m.scrollKey(if (up) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN) }

            else -> {
                m.scroll(rowsDown)
                invalidate()
            }
        }
    }

    private fun cellAt(x: Float, y: Float, metaState: Int) = MouseCell(columnAt(x), viewportRowAt(y), metaState)

    // The middle of the cell, as the encoder works out its own cell from pixels.
    private fun sendMouse(cell: MouseCell, action: Int, button: Int) {
        val x = cellMiddle(cell.column, sizedColumns, cellWidth())
        val y = cellMiddle(cell.row, sizedRows, renderer.lineSpacing)
        model?.mouse(action, button, x, y, cell.metaState)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val m = model ?: return false
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) && event.action == MotionEvent.ACTION_SCROLL) {
            scrollBy(cellAt(event.x, event.y, event.metaState), mouse.wheel(event.getAxisValue(MotionEvent.AXIS_VSCROLL)), programGetsMouse(m))
            return true
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (model == null) return true
        if (event.action == MotionEvent.ACTION_DOWN) {
            touch.down(stopFling(), grid.topRow < 0)
            dragCell = null
        }
        if (mouse.touch(PointerEvent(event))) return true
        if (selection.active) selection.touched(event)
        recognize(event)
        return true
    }

    private fun recognize(event: MotionEvent) {
        // Before the tap, which would end the selection that makes this no click.
        if (event.action == MotionEvent.ACTION_UP) onLifted(event)
        // Before the scroll, so that it knows of a pinch.
        scales.onTouchEvent(event)
        gestures.onTouchEvent(event)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Some keyboards keep their state under TYPE_NULL, as the Termux view's notes tell.
        outAttrs.inputType = InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
        return keyboard.connect()
    }

    /** See [TerminalSurface.settle]. */
    fun settle() = keyboard.settle()

    private fun typeText(text: CharSequence) {
        selection.stop()
        var i = 0
        while (i < text.length) {
            val high = text[i++]
            var codePoint = when {
                !high.isHighSurrogate() -> high.code
                i < text.length -> Character.toCodePoint(high, text[i++])
                else -> REPLACEMENT_CHARACTER
            }
            if (client.readModifier(Modifier.SHIFT)) codePoint = Character.toUpperCase(codePoint)
            var ctrl = false
            if (codePoint <= LAST_CONTROL && codePoint != ESCAPE) {
                // A keyboard's Enter as text, or a Ctrl sent as its control character.
                if (codePoint == '\n'.code) codePoint = '\r'.code
                ctrl = true
                codePoint = when (codePoint) {
                    31 -> '_'.code
                    30 -> '^'.code
                    29 -> ']'.code
                    28 -> '\\'.code
                    else -> codePoint + 96
                }
            }
            inputCodePoint(SOURCE_SOFT_KEYBOARD, codePoint, ctrl, false)
        }
    }

    fun typeKey(keyCode: Int) {
        onKeyDown(keyCode, KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
    }

    fun typeCodePoint(codePoint: Int) = inputCodePoint(KeyCharacterMap.VIRTUAL_KEYBOARD, codePoint, false, false)

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && selection.active) {
            selection.stop()
            return true
        }
        return super.onKeyPreIme(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!event.isSystem && !isModifier(keyCode)) keyboard.settleText()
        return keyDown(keyCode, event)
    }

    private fun keyDown(keyCode: Int, event: KeyEvent): Boolean {
        val m = model ?: return true
        selection.stop()
        if (client.onKeyDown(keyCode, event)) {
            // Enter in an ended tab continues it, and what comes is to be seen.
            if (keyCode == KeyEvent.KEYCODE_ENTER) m.scrollToBottom()
            invalidate()
            return true
        }
        if (event.isSystem) return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) return super.onKeyDown(keyCode, event)
        // Before it uses up a modifier armed on the bar, which is for the key it comes with.
        if (isModifier(keyCode)) return false

        val metaState = event.metaState
        val control = event.isCtrlPressed || client.readModifier(Modifier.CTRL)
        val leftAlt = metaState and KeyEvent.META_ALT_LEFT_ON != 0 || client.readModifier(Modifier.ALT)
        val shift = event.isShiftPressed || client.readModifier(Modifier.SHIFT)
        val rightAlt = metaState and KeyEvent.META_ALT_RIGHT_ON != 0

        var keyMeta = 0
        if (control) keyMeta = keyMeta or KeyEvent.META_CTRL_ON
        if (event.isAltPressed || leftAlt) keyMeta = keyMeta or KeyEvent.META_ALT_ON
        if (shift) keyMeta = keyMeta or KeyEvent.META_SHIFT_ON
        if (event.isNumLockOn) keyMeta = keyMeta or KeyEvent.META_NUM_LOCK_ON

        // Ctrl is handled here, and left Alt goes to the terminal; right Alt composes characters.
        var bitsToClear = KeyEvent.META_CTRL_MASK
        if (!rightAlt) bitsToClear = bitsToClear or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        var effective = metaState and bitsToClear.inv()
        if (shift) effective = effective or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (client.fnActive()) effective = effective or KeyEvent.META_FUNCTION_ON

        val char = event.getUnicodeChar(effective)
        if (keyboard.onAccent(event, char, shortcut = control || leftAlt) || (!event.isFunctionPressed && typeSpecialKey(m, keyCode, keyMeta, shift))) {
            // As the other modifiers above; for a character inputCodePoint's client does it.
            client.readModifier(Modifier.FN)
            return true
        }
        if (char == 0) return false
        inputCodePoint(event.deviceId, char, control, leftAlt)
        return true
    }

    // Shift with page up or down scrolls the view rather than going to the program.
    private fun typeSpecialKey(m: GhosttyModel, keyCode: Int, keyMeta: Int, shift: Boolean): Boolean {
        if (shift && (keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN)) {
            val rows = if (keyCode == KeyEvent.KEYCODE_PAGE_UP) -grid.rows else grid.rows
            scrollBy(MouseCell(0, 0, 0), rows, programGetsMouse(m))
            return true
        }
        return m.key(keyCode, keyMeta)
    }

    private fun inputCodePoint(source: Int, typed: Int, controlFromEvent: Boolean, leftAltFromEvent: Boolean) {
        val m = model ?: return
        val control = controlFromEvent || client.readModifier(Modifier.CTRL)
        val alt = leftAltFromEvent || client.readModifier(Modifier.ALT)
        if (client.onCodePoint(typed, control)) return
        var codePoint = typed
        if (control) {
            codePoint = when (codePoint) {
                in 'a'.code..'z'.code -> codePoint - 'a'.code + 1
                in 'A'.code..'Z'.code -> codePoint - 'A'.code + 1
                ' '.code, '2'.code -> 0
                '['.code, '3'.code -> 27
                '\\'.code, '4'.code -> 28
                ']'.code, '5'.code -> 29
                '^'.code, '6'.code -> 30
                '_'.code, '7'.code, '/'.code -> 31
                '8'.code -> 127
                else -> codePoint
            }
        }
        if (codePoint < 0) return
        if (source > SOURCE_SOFT_KEYBOARD) codePoint = plainAccent(codePoint)
        if (!Character.isValidCodePoint(codePoint)) return
        // Left Alt is an escape first, which readline's Alt+B and Alt+F read.
        m.write((if (alt) "\u001b" else "") + String(Character.toChars(codePoint)))
    }

    @Suppress("DEPRECATION") // KeyEvent.characters: text a keyboard sends as a key is there and nowhere else.
    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
        val text = event.characters.takeIf { keyCode == KeyEvent.KEYCODE_UNKNOWN } ?: return super.onKeyMultiple(keyCode, repeatCount, event)
        settle()
        typeText(text)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (model == null && keyCode != KeyEvent.KEYCODE_BACK) return true
        if (client.onKeyUp(keyCode, event)) {
            invalidate()
            return true
        }
        if (event.isSystem) return super.onKeyUp(keyCode, event)
        return true
    }

    // A selection's handles and toolbar are windows of their own: they'd stay over whatever shows here instead.
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            mouse.release()
            selection.stop()
        }
        updateBlink()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateBlink()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) mouse.release()
        updateBlink()
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (!gainFocus) mouse.release()
        updateBlink()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateBlink()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        mouse.release()
        stopFling()
        selection.stop()
        blink.update(false)
    }

    private companion object {
        const val DEFAULT_TEXT_PX = 24
        const val MIN_SIZE = 4

        // A big screen of plain cells in one frame; anything more takes more frames.
        const val FRAME_BYTES = 1 shl 18
        const val BLANK = 0xff000000.toInt()
        const val FLING_SCALE = 0.25f

        // The Termux view's getCursorY: a handle's touch point sits this far below its row.
        const val HANDLE_OFFSET = 40
        const val SOURCE_SOFT_KEYBOARD = 0
        const val REPLACEMENT_CHARACTER = 0xFFFD
        const val LAST_CONTROL = 31
        const val ESCAPE = 27

        // ghostty_shim.h's pn_mouse, whose buttons are GhosttyMouseButton's.
        const val MOUSE_PRESS = 0
        const val MOUSE_RELEASE = 1
        const val MOUSE_MOTION = 2
        const val MOUSE_LEFT = 1
        const val MOUSE_WHEEL_UP = 4
        const val MOUSE_WHEEL_DOWN = 5
    }
}
