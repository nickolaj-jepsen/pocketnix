package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** On a screen 2000 high at density 2, where a swipe begins in the lowest 100 px and is taken past 48. */
class RevealGestureTest {
    private val g = RevealGesture(2f)

    private fun down(y: Float, finger: Boolean = true) = g.down(500f, y, 2000f, 100f, finger)

    @Test
    fun aSwipeUpFromTheEdgeIsTakenOnce() {
        down(1950f)
        assertFalse(g.move(500f, 1902f))
        assertTrue(g.move(500f, 1901f))
        assertFalse(g.move(500f, 1800f))
        assertFalse(g.waiting)
    }

    @Test
    fun aTouchOverTheEdgeIsThePages() {
        down(1899f)
        assertFalse(g.waiting)
        assertFalse(g.move(500f, 1500f))
    }

    @Test
    fun aSwipeAlongTheEdgeStaysThePages() {
        down(1950f)
        assertFalse(g.move(560f, 1940f))
        assertFalse(g.move(560f, 1500f))
    }

    @Test
    fun aSecondFingerEndsIt() {
        down(1950f)
        g.stop()
        assertFalse(g.move(500f, 1500f))
    }

    @Test
    fun aMouseIsThePages() {
        down(1950f, finger = false)
        assertFalse(g.move(500f, 1500f))
    }
}
