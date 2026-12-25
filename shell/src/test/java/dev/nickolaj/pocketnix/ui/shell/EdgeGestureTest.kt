package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** On a page 1000 wide at density 2: an edge is 48 px, and a swipe is taken past 24. */
class EdgeGestureTest {
    private val g = EdgeGesture(2f)

    private fun down(x: Float, finger: Boolean = true, enabled: Boolean = true) = g.down(x, 500f, 1000f, finger, enabled)

    @Test
    fun aSwipeInwardIsTakenAtTheTrigger() {
        down(10f)
        assertFalse(g.move(34f, 500f))
        assertTrue(g.move(35f, 500f))
    }

    @Test
    fun aSwipeInwardFromTheRightEdgeIsTaken() {
        down(990f)
        assertFalse(g.move(970f, 500f))
        assertTrue(g.move(960f, 500f))
    }

    @Test
    fun aSwipeIsTakenOnce() {
        down(10f)
        assertTrue(g.move(60f, 500f))
        assertFalse(g.move(90f, 500f))
    }

    @Test
    fun aTouchAwayFromTheEdgesIsThePages() {
        down(48f)
        assertFalse(g.move(300f, 500f))
        down(952f)
        assertFalse(g.move(500f, 500f))
    }

    @Test
    fun aVerticalSwipeIsThePagesForGood() {
        down(10f)
        assertFalse(g.move(20f, 530f))
        assertFalse(g.move(300f, 530f))
    }

    @Test
    fun aSwipeMoreDownThanInwardIsThePages() {
        down(10f)
        assertFalse(g.move(40f, 535f))
        down(10f)
        assertTrue(g.move(45f, 530f))
    }

    @Test
    fun aSwipeOutwardIsThePages() {
        down(40f)
        assertFalse(g.move(0f, 500f))
        assertFalse("nor when it turns back", g.move(200f, 500f))
    }

    @Test
    fun aMouseNeverSwipes() {
        down(10f, finger = false)
        assertFalse(g.move(300f, 500f))
    }

    @Test
    fun theEdgesAreOffInFullScreenAndWithTheSetting() {
        down(10f, enabled = false)
        assertFalse(g.move(300f, 500f))
    }

    @Test
    fun aSecondFingerEndsTheSwipe() {
        down(10f)
        g.stop()
        assertFalse(g.move(300f, 500f))
    }
}
