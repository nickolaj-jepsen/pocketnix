package dev.nickolaj.pocketnix.terminal

import android.content.Context
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration

/** What [TerminalMouse] reads of a [MotionEvent]. */
internal class PointerEvent(
    val action: Int,
    val x: Float,
    val y: Float,
    val time: Long,
    /** False for a finger or a pen on the screen. */
    val mouse: Boolean = true,
    /** Fingers on a touchpad that scroll or pinch: a mouse's event by its source, without a button. */
    val touchpadGesture: Boolean = false,
    val buttons: Int = 0,
    val metaState: Int = 0
) {
    constructor(e: MotionEvent) : this(
        e.actionMasked,
        e.x,
        e.y,
        e.eventTime,
        e.isFromSource(InputDevice.SOURCE_MOUSE),
        e.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE || e.classification == MotionEvent.CLASSIFICATION_PINCH,
        e.buttonState,
        e.metaState
    )
}

/**
 * A mouse on a terminal's view, whichever engine's it is. Whose a press is gets settled as it comes down, for all of it: a
 * program that reads the mouse hears of its press and motion, and always of a release, whatever ends it. What is left to
 * the view it takes for a finger's.
 */
internal class TerminalMouse(
    private val target: Target,
    /** How far a click may stray, in pixels. */
    private val slop: Int,
    private val longPressMs: Long,
    /** A second click this soon after one isn't another. */
    private val doubleTapMs: Long
) {
    constructor(context: Context, target: Target) : this(
        target,
        ViewConfiguration.get(context).scaledTouchSlop,
        ViewConfiguration.getLongPressTimeout().toLong(),
        ViewConfiguration.getDoubleTapTimeout().toLong()
    )

    interface Target {
        /** Whether text is being selected, which a press goes to. */
        val selecting: Boolean

        /** Whether a program gets a press that comes now. */
        val programGetsMouse: Boolean

        /** Sends the program its left button, held where [at] is. */
        fun send(what: Button, at: PointerEvent)

        /** The program's click is the view's tap, too. */
        fun onTap(x: Float, y: Float)

        fun onContextMenu(x: Float, y: Float)

        /** The middle button's paste. */
        fun onPaste()
    }

    enum class Button { PRESS, MOTION, RELEASE }

    private enum class Owner { VIEW, PROGRAM, NOBODY }

    private var owner = Owner.VIEW

    /** Where the button the program has down is, null without one. */
    private var held: PointerEvent? = null
    private var pressedAt: PointerEvent? = null
    private var strayed = false
    private var clickedAt: Long? = null
    private var wheelRemainder = 0f

    /** Whether the touch is a touchpad's scroll or pinch, which is neither a tap nor a long press. */
    var touchpadGesture = false
        private set

    /** Takes a touch event before the view's own gestures; true if it isn't for them. */
    fun touch(e: PointerEvent): Boolean {
        if (e.action == MotionEvent.ACTION_DOWN) {
            release()
            touchpadGesture = e.touchpadGesture
            owner = ownerOf(e)
            if (owner == Owner.PROGRAM) press(e)
        } else if (held != null) {
            follow(e)
        }
        return owner != Owner.VIEW
    }

    /** Ends the press the program has: the view loses the mouse, and nothing says where the button comes up. */
    fun release() {
        val at = held ?: return
        held = null
        target.send(Button.RELEASE, at)
    }

    /** The rows down that a wheel turned by [turn], [MotionEvent.AXIS_VSCROLL], scrolls. A fine one adds up to them. */
    fun wheel(turn: Float): Int {
        val rows = -turn * WHEEL_ROWS
        if (rows * wheelRemainder < 0) wheelRemainder = 0f
        val whole = rows + wheelRemainder
        wheelRemainder = whole - whole.toInt()
        return whole.toInt()
    }

    private fun ownerOf(e: PointerEvent): Owner {
        if (!e.mouse || e.touchpadGesture || target.selecting) return Owner.VIEW
        if (e.buttons and MotionEvent.BUTTON_SECONDARY != 0) {
            target.onContextMenu(e.x, e.y)
            return Owner.NOBODY
        }
        if (e.buttons and MotionEvent.BUTTON_TERTIARY != 0) {
            target.onPaste()
            return Owner.NOBODY
        }
        // Shift keeps the mouse from the program, as in other terminals: a long press can then select text.
        return if (target.programGetsMouse && e.metaState and KeyEvent.META_SHIFT_ON == 0) Owner.PROGRAM else Owner.VIEW
    }

    private fun press(e: PointerEvent) {
        held = e
        pressedAt = e
        strayed = false
        target.send(Button.PRESS, e)
    }

    private fun follow(e: PointerEvent) {
        val from = pressedAt ?: return
        when (e.action) {
            MotionEvent.ACTION_MOVE -> {
                held = e
                val dx = e.x - from.x
                val dy = e.y - from.y
                if (dx * dx + dy * dy > slop * slop) strayed = true
                // Up with another button still down, which keeps the touch going.
                if (from.buttons and e.buttons.inv() and MotionEvent.BUTTON_PRIMARY != 0) release() else target.send(Button.MOTION, e)
            }

            MotionEvent.ACTION_UP -> {
                held = e
                release()
                if (!strayed && e.time - from.time < longPressMs) click(e)
            }

            // Its position isn't the mouse's.
            MotionEvent.ACTION_CANCEL -> release()
        }
    }

    private fun click(e: PointerEvent) {
        val before = clickedAt
        if (before != null && e.time - before < doubleTapMs) return
        clickedAt = e.time
        target.onTap(e.x, e.y)
    }

    private companion object {
        /** A notch's. */
        const val WHEEL_ROWS = 3
    }
}
