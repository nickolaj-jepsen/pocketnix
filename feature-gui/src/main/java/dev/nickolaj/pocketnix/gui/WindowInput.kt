package dev.nickolaj.pocketnix.gui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.roundToInt

/**
 * A mouse's Back button that a window's app had, for which Android sends the
 * window a Back of its own as well, just after the button comes up.
 */
internal class MouseBack(private val now: () -> Long = SystemClock::uptimeMillis) {
    private var at: Long? = null

    /** MotionEvent's [buttons] went down or came up. */
    fun changed(buttons: Int) {
        if (buttons and MotionEvent.BUTTON_BACK != 0) at = now()
    }

    /** Whether a Back that comes now is the button's, and so for nobody else. */
    fun hadBack(): Boolean = at?.let { now() - it <= LIMIT_MS } == true

    companion object {
        /** Longer than the key takes by way of the keyboard, and shorter than anyone takes to go back by another way. */
        const val LIMIT_MS = 200L
    }
}

/**
 * A window's mouse, touchpad and keyboard as GUI protocol input, in the
 * window's pixels: the SurfaceView's coordinates mapped back through
 * [zoom]. Touchscreen gestures are the input mode's ([TouchMode]).
 */
internal class WindowInput(
    private val window: Int,
    private val send: (ByteArray) -> Unit,
    /** Window pixels per logical pixel, for wheel steps. */
    private val scale: () -> Float,
    private val zoom: Zoom,
    private val guest: GuestModifiers
) {
    private val main = Handler(Looper.getMainLooper())
    private var buttons = 0
    private var x = 0f
    private var y = 0f
    private var pressing = false
    private var swipeX = 0f
    private var swipeY = 0f
    private val keys = HardwareKeys(window, guest)

    val mouseBack = MouseBack()

    // A mouse press starts with a hover exit; only one that nothing follows is a leave.
    private val leave = Runnable { send(Gui.pointerLeave(window)) }

    /** Touch and generic motion events on the window's view; true when consumed. */
    fun motion(e: MotionEvent): Boolean {
        main.removeCallbacks(leave)
        modifiers(e.actionMasked, e.metaState)
        if (e.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) return swipe(e)
        val mouse = e.isFromSource(InputDevice.SOURCE_MOUSE) || e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
        when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> move(e)

            MotionEvent.ACTION_HOVER_EXIT -> main.postDelayed(leave, LEAVE_DELAY_MS)

            MotionEvent.ACTION_SCROLL -> scroll(e, mouse)

            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL,
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE
            // A press without a button state (an injected mouse tap) is a left click.
            -> if (e.buttonState != 0 || buttons != 0) mouseButtons(e) else buttonless(e)

            else -> return false
        }
        return true
    }

    /** A touchscreen's event, whose gestures are [mode]'s. */
    fun finger(e: MotionEvent, mode: TouchMode) {
        modifiers(e.actionMasked, e.metaState)
        mode.on(Touches.of(e))
    }

    /** A modifier for a click or a scroll may be held, or let go, while another window has the keyboard: only the mouse's or the finger's event tells. */
    internal fun modifiers(action: Int, metaState: Int) {
        when (action) {
            // MODIFIERS takes the guest's keyboard focus along, which hovering mustn't.
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_HOVER_EXIT -> {}

            // One that Android makes up says nothing is held.
            MotionEvent.ACTION_CANCEL -> {}

            else -> guest.tellHeld(window, keys.mods(metaState))?.let(send)
        }
    }

    private fun move(e: MotionEvent) {
        val wx = zoom.windowX(e.x)
        val wy = zoom.windowY(e.y)
        if (wx == x && wy == y) return
        x = wx
        y = wy
        send(Gui.pointerMotion(window, x, y))
    }

    /** A mouse or touchpad: buttons from the event's button state, whichever path it came by. */
    private fun mouseButtons(e: MotionEvent) {
        // A cancel's position is 0, 0.
        if (e.actionMasked != MotionEvent.ACTION_CANCEL) move(e)
        val now = if (e.actionMasked == MotionEvent.ACTION_CANCEL) 0 else e.buttonState
        val changed = now xor buttons
        mouseBack.changed(changed)
        for ((bit, btn) in BUTTONS) {
            if (changed and bit != 0) send(Gui.pointerButton(window, x, y, btn, now and bit != 0))
        }
        buttons = now
    }

    private fun buttonless(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                move(e)
                pressing = true
                send(Gui.pointerButton(window, x, y, GuiWire.BTN_LEFT, true))
            }

            MotionEvent.ACTION_MOVE -> move(e)

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (pressing) {
                if (e.actionMasked == MotionEvent.ACTION_UP) move(e)
                pressing = false
                send(Gui.pointerButton(window, x, y, GuiWire.BTN_LEFT, false))
            }
        }
    }

    private fun scroll(e: MotionEvent, mouse: Boolean) {
        // Android's vertical axis is positive away from the user; Wayland's is down.
        val v = -e.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val h = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
        if (v == 0f && h == 0f) return
        val step = WHEEL_STEP * scale()
        if (mouse && e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
            send(Gui.pointerAxis(window, x, y, GuiWire.AXIS_WHEEL, 0, h * step, v * step, (h * 120).roundToInt(), (v * 120).roundToInt()))
        } else {
            send(Gui.pointerAxis(window, x, y, GuiWire.AXIS_CONTINUOUS, 0, h * step, v * step, 0, 0))
        }
    }

    /** A touchpad's two-finger swipe: Android moves a fake finger, which scrolls the content along with it. */
    private fun swipe(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeX = e.x
                swipeY = e.y
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = (swipeX - e.x) / zoom.scale
                val dy = (swipeY - e.y) / zoom.scale
                swipeX = e.x
                swipeY = e.y
                if (dx != 0f || dy != 0f) send(Gui.pointerAxis(window, x, y, GuiWire.AXIS_FINGER, 0, dx, dy, 0, 0))
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> send(Gui.pointerAxis(window, x, y, GuiWire.AXIS_FINGER, 3, 0f, 0f, 0, 0))
        }
        return true
    }

    /** A hardware key event for the window; true when it went to the guest. */
    fun key(e: KeyEvent): Boolean {
        // Menu is a system key, but on a keyboard it's the guest's context-menu key.
        if (e.isSystem && e.keyCode != KeyEvent.KEYCODE_MENU) return false
        val scanCode = if (e.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD) 0 else e.scanCode
        val frames = keys.key(e.keyCode, scanCode, e.action == KeyEvent.ACTION_DOWN, e.metaState, e.downTime, repeat = e.repeatCount > 0, cancelled = e.isCanceled) ?: return false
        frames.forEach(send)
        return true
    }

    /** Taps evdev [key] [count] times with [extra] (MOD_* bits) added to the modifiers, then restores them. */
    fun tap(key: Int, count: Int = 1, extra: Int = 0) {
        withModifiers(extra) {
            repeat(count) {
                send(Gui.key(window, key, true))
                send(Gui.key(window, key, false))
            }
        }
    }

    /** Types [text] as key presses with [extra] modifiers held, as Ctrl or Alt from the app's own keys. */
    fun type(text: String, extra: Int = 0) {
        if (text.isEmpty()) return
        withModifiers(extra) { send(Gui.text(window, text)) }
    }

    private inline fun withModifiers(extra: Int, block: () -> Unit) {
        val held = guest.of(window)
        guest.tellChanged(window, held or extra)?.let(send)
        block()
        guest.tellChanged(window, held)?.let(send)
    }

    /** The window gained focus. */
    fun focused() = send(guest.focused(window))

    fun release() {
        main.removeCallbacks(leave)
    }

    private companion object {
        const val LEAVE_DELAY_MS = 50L

        // Logical pixels per wheel notch, as libinput reports them.
        const val WHEEL_STEP = 15f
        val BUTTONS = listOf(
            MotionEvent.BUTTON_PRIMARY to GuiWire.BTN_LEFT,
            MotionEvent.BUTTON_SECONDARY to GuiWire.BTN_RIGHT,
            MotionEvent.BUTTON_TERTIARY to GuiWire.BTN_MIDDLE,
            MotionEvent.BUTTON_BACK to GuiWire.BTN_SIDE,
            MotionEvent.BUTTON_FORWARD to GuiWire.BTN_EXTRA
        )
    }
}
