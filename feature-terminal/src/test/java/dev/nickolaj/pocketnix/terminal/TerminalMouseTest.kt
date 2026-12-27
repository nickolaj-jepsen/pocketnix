package dev.nickolaj.pocketnix.terminal

import android.view.KeyEvent
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What becomes of a mouse's buttons and wheel: what a program that reads them hears, and what the view's gestures get. */
class TerminalMouseTest {
    private val log = mutableListOf<String>()

    private val target = object : TerminalMouse.Target {
        override var selecting = false
        override var programGetsMouse = true

        override fun send(what: TerminalMouse.Button, at: PointerEvent) {
            log += "$what ${at.x.toInt()},${at.y.toInt()}"
        }

        override fun onTap(x: Float, y: Float) {
            log += "tap"
        }

        override fun onContextMenu(x: Float, y: Float) {
            log += "menu"
        }

        override fun onPaste() {
            log += "paste"
        }
    }

    private val mouse = TerminalMouse(target, slop = 8, longPressMs = 400, doubleTapMs = 300)

    /** One event of a mouse; true if the view's gestures don't get it. */
    private fun mouse(action: Int, x: Int = 10, y: Int = 20, at: Long = 1000, buttons: Int = MotionEvent.BUTTON_PRIMARY) = mouse.touch(PointerEvent(action, x.toFloat(), y.toFloat(), at, buttons = buttons))

    private fun up(x: Int = 10, y: Int = 20, at: Long = 1000) = mouse(MotionEvent.ACTION_UP, x, y, at, buttons = 0)

    @Test
    fun aDragIsAPressEachMotionOnceAndARelease() {
        assertTrue(mouse(MotionEvent.ACTION_DOWN))
        assertTrue(mouse(MotionEvent.ACTION_MOVE, x = 40))
        assertTrue(mouse(MotionEvent.ACTION_MOVE, x = 70))
        assertTrue(up(x = 70))
        assertEquals(listOf("PRESS 10,20", "MOTION 40,20", "MOTION 70,20", "RELEASE 70,20"), log)
    }

    @Test
    fun aClickIsTheProgramsAndATap() {
        mouse(MotionEvent.ACTION_DOWN)
        up()
        assertEquals(listOf("PRESS 10,20", "RELEASE 10,20", "tap"), log)
    }

    @Test
    fun theSecondClickOfTwoIsNoTap() {
        for (at in listOf(1000L, 1200L)) {
            mouse(MotionEvent.ACTION_DOWN, at = at)
            up(at = at)
        }
        assertEquals(1, log.count { it == "tap" })
        assertEquals(2, log.count { it.startsWith("PRESS") })
    }

    @Test
    fun aLongPressOfAMouseIsNoTap() {
        mouse(MotionEvent.ACTION_DOWN, at = 1000)
        up(at = 1500)
        assertEquals(listOf("PRESS 10,20", "RELEASE 10,20"), log)
    }

    @Test
    fun aCancelledPressIsReleasedWhereItWas() {
        mouse(MotionEvent.ACTION_DOWN)
        mouse(MotionEvent.ACTION_MOVE, x = 40)
        mouse(MotionEvent.ACTION_CANCEL, x = 0, y = 0)
        assertEquals(listOf("PRESS 10,20", "MOTION 40,20", "RELEASE 40,20"), log)
    }

    @Test
    fun aPressTheViewLosesIsReleasedOnceAndItsRestIsNobodys() {
        mouse(MotionEvent.ACTION_DOWN)
        mouse.release()
        mouse.release()
        assertTrue(mouse(MotionEvent.ACTION_MOVE, x = 40))
        assertTrue(up(x = 40))
        assertEquals(listOf("PRESS 10,20", "RELEASE 10,20"), log)
    }

    @Test
    fun aPressWhoseEndNeverCameIsReleasedByTheNext() {
        mouse(MotionEvent.ACTION_DOWN)
        mouse(MotionEvent.ACTION_DOWN, x = 50)
        assertEquals(listOf("PRESS 10,20", "RELEASE 10,20", "PRESS 50,20"), log)
    }

    @Test
    fun theLeftButtonIsReleasedThoughAnotherStaysDown() {
        mouse(MotionEvent.ACTION_DOWN)
        mouse(MotionEvent.ACTION_MOVE, buttons = MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY)
        mouse(MotionEvent.ACTION_MOVE, buttons = MotionEvent.BUTTON_SECONDARY)
        mouse(MotionEvent.ACTION_MOVE, x = 40, buttons = MotionEvent.BUTTON_SECONDARY)
        up(x = 40)
        assertEquals(listOf("PRESS 10,20", "MOTION 10,20", "RELEASE 10,20"), log)
    }

    @Test
    fun aProgramThatStartsReadingTheMouseDuringAPressDoesNotGetItsRest() {
        target.programGetsMouse = false
        assertFalse(mouse(MotionEvent.ACTION_DOWN))
        target.programGetsMouse = true
        assertFalse(mouse(MotionEvent.ACTION_MOVE, x = 40))
        assertFalse(up(x = 40))
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun theRightButtonIsTheMenusUntilItIsUp() {
        assertTrue(mouse(MotionEvent.ACTION_DOWN, buttons = MotionEvent.BUTTON_SECONDARY))
        assertTrue(mouse(MotionEvent.ACTION_MOVE, x = 40, buttons = MotionEvent.BUTTON_SECONDARY))
        assertTrue(up(x = 40))
        assertEquals(listOf("menu"), log)
    }

    @Test
    fun theMiddleButtonPastesOnce() {
        assertTrue(mouse(MotionEvent.ACTION_DOWN, buttons = MotionEvent.BUTTON_TERTIARY))
        assertTrue(mouse(MotionEvent.ACTION_MOVE, x = 11, buttons = MotionEvent.BUTTON_TERTIARY))
        assertTrue(up())
        assertEquals(listOf("paste"), log)
    }

    @Test
    fun aPressIsTheViewsWhileTextIsSelected() {
        target.selecting = true
        assertFalse(mouse(MotionEvent.ACTION_DOWN))
        assertFalse(up())
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun aPressWithShiftIsTheViews() {
        assertFalse(mouse.touch(PointerEvent(MotionEvent.ACTION_DOWN, 10f, 20f, 1000, buttons = MotionEvent.BUTTON_PRIMARY, metaState = KeyEvent.META_SHIFT_ON)))
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun aFingerIsTheViews() {
        assertFalse(mouse.touch(PointerEvent(MotionEvent.ACTION_DOWN, 10f, 20f, 1000, mouse = false)))
        assertFalse(mouse.touchpadGesture)
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun aTouchpadsScrollIsTheViewsAndNoPress() {
        assertFalse(mouse.touch(PointerEvent(MotionEvent.ACTION_DOWN, 10f, 20f, 1000, touchpadGesture = true)))
        assertFalse(mouse.touch(PointerEvent(MotionEvent.ACTION_MOVE, 10f, 60f, 1000, touchpadGesture = true)))
        assertTrue(mouse.touchpadGesture)
        assertEquals(emptyList<String>(), log)
        mouse(MotionEvent.ACTION_DOWN)
        assertFalse(mouse.touchpadGesture)
    }

    @Test
    fun aWheelsNotchIsThreeRowsAndTwoAtOnceSix() {
        assertEquals(listOf(-3, 3, -6), listOf(1f, -1f, 2f).map(mouse::wheel))
    }

    @Test
    fun aWheelTurnedSidewaysScrollsNoRows() {
        assertEquals(0, mouse.wheel(0f))
    }

    @Test
    fun aFineWheelAddsUpToRows() {
        assertEquals(listOf(0, 0, 1, 0, 0, 1), List(6) { mouse.wheel(-0.125f) })
        // The other way starts anew.
        assertEquals(listOf(0, 0, -1), List(3) { mouse.wheel(0.125f) })
    }
}
