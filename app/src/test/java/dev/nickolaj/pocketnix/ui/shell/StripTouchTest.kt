package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** At density 1 on a strip 400 wide: an edge is 24, a swipe is taken after 12, and a finger may stray 10. */
class StripTouchTest {
    private val t = StripTouch(1f)

    private fun down(x: Float, finger: Boolean = true, edges: Boolean = true, moving: Boolean = false, overview: Boolean = false) = t.down(x, 300f, 400f, finger, edges, moving, overview)

    @Test
    fun aTouchInTheMiddleIsThePages() {
        assertEquals(StripAction.None, down(200f))
        assertEquals(StripAction.None, t.move(100f, 300f))
        assertFalse(t.taken)
        assertEquals(StripAction.None, t.up(300f, 100f))
    }

    @Test
    fun aSwipeFromTheEdgeIsTakenFromThePageAndCountsFromThere() {
        assertEquals(StripAction.None, down(5f))
        assertTrue(t.waiting)
        assertFalse(t.taken)
        assertEquals(StripAction.Grab, t.move(20f, 300f))
        assertTrue(t.taken)
        assertFalse(t.waiting)
        assertEquals(StripAction.Drag(30f), t.move(50f, 400f))
        assertEquals(StripAction.Release, t.up(400f, 100f))
    }

    @Test
    fun aMouseOrEdgesTurnedOffLeaveTheEdgeToThePage() {
        down(5f, finger = false)
        assertEquals(StripAction.None, t.move(100f, 300f))
        down(5f, edges = false)
        assertFalse(t.waiting)
        assertEquals(StripAction.None, t.move(100f, 300f))
        assertFalse(t.taken)
    }

    @Test
    fun aSecondFingerLeavesAnEdgeTouchToThePage() {
        down(5f)
        assertEquals(StripAction.None, t.secondFinger())
        assertEquals(StripAction.None, t.move(100f, 300f))
        assertFalse(t.taken)
    }

    @Test
    fun aSecondFingerSettlesADragAndTheRestOfTheTouchDoesNothing() {
        down(200f, moving = true)
        assertEquals(StripAction.Settle, t.secondFinger())
        assertTrue(t.taken)
        assertEquals(StripAction.None, t.move(100f, 300f))
        assertEquals(StripAction.None, t.up(300f, 100f))
    }

    @Test
    fun aFingerCatchesAMovingStrip() {
        assertEquals(StripAction.Grab, down(200f, moving = true))
        assertTrue(t.taken)
        assertEquals(StripAction.Drag(-40f), t.move(160f, 300f))
    }

    @Test
    fun aTouchTakenAwayCancelsTheDrag() {
        down(200f, moving = true)
        assertEquals(StripAction.Cancel, t.cancel())
        down(200f)
        assertEquals(StripAction.None, t.cancel())
    }

    @Test
    fun aTapInTheOverviewPicks() {
        assertEquals(StripAction.None, down(200f, overview = true))
        assertTrue(t.taken)
        assertEquals(StripAction.None, t.move(206f, 306f))
        assertEquals(StripAction.Tap(200f, 300f), t.up(306f, 100f))
    }

    @Test
    fun aSidewaysDragInTheOverviewMovesTheStrip() {
        down(200f, overview = true)
        assertEquals(StripAction.Grab, t.move(185f, 305f))
        assertEquals(StripAction.Drag(-15f), t.move(170f, 305f))
    }

    @Test
    fun aSwipeUpInTheOverviewLiftsAPageAndFarEnoughClosesIt() {
        down(200f, overview = true)
        assertEquals(StripAction.Lift(200f, 300f, -20f), t.move(201f, 280f))
        assertEquals(StripAction.Lift(200f, 300f, 0f), t.move(201f, 320f))
        assertEquals(StripAction.Drop(close = true), t.up(199f, 100f))
        down(200f, overview = true)
        t.move(201f, 280f)
        assertEquals(StripAction.Drop(close = false), t.up(200f, 100f))
    }

    @Test
    fun aLiftedPageIsNotClosedByASecondFingerOrACancel() {
        down(200f, overview = true)
        t.move(200f, 100f)
        assertEquals(StripAction.Drop(close = false), t.secondFinger())
        down(200f, overview = true)
        t.move(200f, 100f)
        assertEquals(StripAction.Drop(close = false), t.cancel())
    }

    @Test
    fun aSwipeDownInTheOverviewDoesNothing() {
        down(200f, overview = true)
        assertEquals(StripAction.None, t.move(200f, 320f))
        assertEquals(StripAction.None, t.move(100f, 320f))
        assertEquals(StripAction.None, t.up(320f, 100f))
    }
}
