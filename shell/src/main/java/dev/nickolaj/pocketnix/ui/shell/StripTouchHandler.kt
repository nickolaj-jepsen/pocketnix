package dev.nickolaj.pocketnix.ui.shell

import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.VelocityTracker
import dev.nickolaj.pocketnix.core.guard

/**
 * Owns edge-touch buffering ([EdgeHold]), gesture recognition ([StripTouch]), velocity tracking, and overview
 * card lifting state for [StripView].
 */
internal class StripTouchHandler(
    density: Float,
    private val postDelayed: (Runnable, Long) -> Unit,
    private val removeCallbacks: (Runnable) -> Unit,
    private val superDispatch: (MotionEvent) -> Boolean,
    private val touched: () -> Any?,
    private val leftInset: () -> Int,
    private val width: () -> Int,
    private val closeAt: () -> Float,
    private val swipes: () -> Boolean,
    private val moving: () -> Boolean,
    private val overview: () -> Boolean,
    private val verticalWorkspaces: (Float, Float) -> Boolean = { _, _ -> false },
    private val arrive: () -> Unit,
    private val onAction: (StripAction) -> Unit
) {
    val touch = StripTouch(density)
    val hold = EdgeHold<MotionEvent>(density, touched)
    private val holdEnds = Runnable { guard("strip: the edge's touch") { handOn(hold.end()) } }
    private var velocity: VelocityTracker? = null

    var lifting = false
    var lifted: PageHolder? = null

    fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            forgetHeld()
            if (!guard("strip: hold", false) { holds(e) }) return superDispatch(e)
        } else if (!hold.holding) {
            return superDispatch(e)
        } else {
            guard("strip: the edge's touch") { held(e) }
        }
        return true
    }

    private fun finger(e: MotionEvent) = !e.isFromSource(InputDevice.SOURCE_MOUSE) && e.getToolType(0) != MotionEvent.TOOL_TYPE_MOUSE

    private fun holds(e: MotionEvent): Boolean {
        arrive()
        // It catches a strip that moves, and in the overview no page gets a touch.
        val may = swipes() && touched() != null
        if (!hold.down(MotionEvent.obtain(e), e.x - leftInset(), e.y, width().toFloat(), finger(e), may)) return false
        postDelayed(holdEnds, (EdgeHold.LONGEST_MS - (SystemClock.uptimeMillis() - e.eventTime)).coerceAtLeast(0))
        return true
    }

    private fun held(e: MotionEvent) = when (e.actionMasked) {
        MotionEvent.ACTION_MOVE -> handOn(hold.move(MotionEvent.obtain(e), e.x - leftInset(), e.y))
        MotionEvent.ACTION_CANCEL -> forgetHeld()
        else -> handOn(hold.end(MotionEvent.obtain(e)))
    }

    /** Goes through what was held as if it came now, but for its times. */
    private fun handOn(events: List<MotionEvent>) {
        if (events.isEmpty()) return
        removeCallbacks(holdEnds)
        for (e in events) {
            if (!hold.lost) superDispatch(e)
            e.recycle()
        }
    }

    fun forgetHeld() {
        removeCallbacks(holdEnds)
        hold.drop().forEach(MotionEvent::recycle)
    }

    fun touched(e: MotionEvent) {
        onAction(read(e))
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            recycleVelocity()
        }
    }

    private fun down(e: MotionEvent): StripAction {
        recycleVelocity()
        velocity = VelocityTracker.obtain()
        lifting = false
        arrive()
        val action = touch.down(e.x - leftInset(), e.y, width().toFloat(), finger(e), swipes(), moving(), overview(), verticalWorkspaces(e.x - leftInset(), e.y))
        if (touch.waiting) Log.i(TAG, "a touch at the edge, ${e.x.toInt()},${e.y.toInt()} of ${width()}")
        return action
    }

    private fun read(e: MotionEvent): StripAction {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) return down(e).also { velocity?.addMovement(e) }
        velocity?.addMovement(e)
        touch.closeAt = closeAt()
        val waited = touch.waiting
        val action = when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> touch.move(e.x - leftInset(), e.y)
            MotionEvent.ACTION_POINTER_DOWN -> touch.secondFinger()
            MotionEvent.ACTION_UP -> touch.up(e.y, speed { xVelocity }, speed { yVelocity })
            MotionEvent.ACTION_CANCEL -> touch.cancel()
            else -> StripAction.None
        }
        if (waited && !touch.waiting) {
            Log.i(TAG, "the edge touch ${if (action == StripAction.Grab) "is a swipe" else "is the page's"} at ${e.x.toInt()},${e.y.toInt()}, ${MotionEvent.actionToString(e.actionMasked)}")
        }
        return action
    }

    private fun speed(along: VelocityTracker.() -> Float): Float {
        val v = velocity ?: return 0f
        v.computeCurrentVelocity(1000)
        return v.along()
    }

    fun recycleVelocity() {
        velocity?.recycle()
        velocity = null
    }

    fun dispose() {
        forgetHeld()
        recycleVelocity()
    }

    private companion object {
        const val TAG = "shell"
    }
}
