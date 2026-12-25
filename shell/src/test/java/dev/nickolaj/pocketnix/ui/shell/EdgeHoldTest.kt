package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** On a page 1000 wide at density 1: an edge is 24 px, and a swipe is one past 12. */
class EdgeHoldTest {
    private var page: String? = "page"
    private val hold = EdgeHold<String>(1f) { page }

    private fun down(x: Float, enabled: Boolean = true) = hold.down("down", x, 500f, 1000f, finger = true, enabled = enabled)

    @Test
    fun aSwipeIsTheStripsFromItsStart() {
        assertTrue(down(5f))
        assertEquals(emptyList<String>(), hold.move("a", 12f, 500f))
        assertEquals(listOf("down", "a", "b"), hold.move("b", 20f, 500f))
        assertTrue(hold.swipe)
        assertFalse(hold.holding)
    }

    @Test
    fun aMoveAnotherWayIsThePagesWholeAndInOrder() {
        for ((x, y) in listOf(5f to 520f, 5f to 480f)) {
            down(5f)
            hold.move("a", 6f, 505f)
            assertEquals(listOf("down", "a", "b"), hold.move("b", x, y))
            assertFalse(hold.swipe)
        }
        down(980f)
        assertEquals("outward", listOf("down", "a"), hold.move("a", 995f, 500f))
        assertFalse(hold.swipe)
    }

    @Test
    fun aTapIsThePagesOnceItLifts() {
        down(5f)
        assertEquals(listOf("down", "up"), hold.end("up"))
        assertFalse(hold.swipe)
        assertFalse(hold.holding)
    }

    @Test
    fun aPressIsThePagesWhenItsTimeIsUp() {
        down(995f)
        hold.move("a", 994f, 500f)
        assertEquals(listOf("down", "a"), hold.end())
        assertFalse(hold.swipe)
    }

    @Test
    fun aTouchWhosePageIsNoLongerThereIsNobodys() {
        for (now in listOf("another", null)) {
            page = "page"
            down(5f)
            hold.move("a", 6f, 500f)
            page = now
            assertEquals("to let go of", listOf("down", "a", "up"), hold.end("up"))
            assertTrue(hold.lost)
        }
        page = "page"
        down(5f)
        assertFalse(hold.lost)
        hold.end("up")
        assertFalse(hold.lost)
    }

    @Test
    fun aSwipeIsTheStripsWhereverItIs() {
        down(5f)
        page = null
        hold.move("a", 40f, 500f)
        assertTrue(hold.swipe)
        assertFalse(hold.lost)
    }

    @Test
    fun aTouchTakenAwayIsNobodys() {
        down(5f)
        hold.move("a", 6f, 500f)
        assertEquals(listOf("down", "a"), hold.drop())
        assertFalse(hold.holding)
    }

    @Test
    fun aTouchElsewhereOrWithTheEdgesOffIsntHeld() {
        assertFalse(down(500f))
        assertFalse(down(5f, enabled = false))
    }

    @Test
    fun theNextTouchStartsAfresh() {
        down(5f)
        hold.move("a", 40f, 500f)
        assertFalse(down(500f))
        assertFalse(hold.swipe)
    }
}
