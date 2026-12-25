package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Test

/** At density 2: a finger may stray 20 px, a swipe down is 48 and taken back at 36, and 48 is what a sideways one may wobble. A flick is 700 px a second. */
class BarGestureTest {
    private val g = BarGesture(2f)

    @Test
    fun aSidewaysSwipeDragsTheStripFromWhereItWasTaken() {
        g.down(100f, 20f)
        assertEquals(BarAction.None, g.move(119f, 20f))
        assertEquals(BarAction.Grab, g.move(125f, 20f))
        assertEquals(BarAction.Drag(-30f, 0f), g.move(95f, 20f))
        assertEquals(BarAction.Release(-900f, 0f, down = false), g.up(95f, 20f, vx = -900f))
    }

    @Test
    fun aSwipeUpCountsFromWhereItWasTakenAndPansInTheSameDrag() {
        g.down(100f, 60f)
        assertEquals(BarAction.None, g.move(100f, 41f))
        assertEquals(BarAction.Grab, g.move(100f, 30f))
        assertEquals(BarAction.Drag(0f, 50f), g.move(100f, -20f))
        assertEquals(BarAction.Drag(-200f, 50f), g.move(-100f, -20f))
        assertEquals("back again", BarAction.Drag(0f, 0f), g.move(100f, 30f))
        assertEquals(BarAction.Release(10f, 800f, down = false), g.up(100f, 30f, vx = 10f, vy = -800f))
    }

    @Test
    fun aWobbleInASidewaysSwipeHasNoHeight() {
        g.down(100f, 60f)
        g.move(130f, 60f)
        assertEquals(BarAction.Drag(100f, 0f), g.move(230f, 12f))
        assertEquals(BarAction.Drag(100f, 0f), g.move(230f, 108f))
        assertEquals("nor speed", BarAction.Release(900f, 0f, down = false), g.up(230f, 12f, vx = 900f, vy = -800f))
    }

    @Test
    fun aSidewaysSwipeThatGoesOnUpHasItsHeightFromTheWobbleOn() {
        g.down(100f, 60f)
        g.move(130f, 60f)
        assertEquals(BarAction.Drag(100f, 10f), g.move(230f, 2f))
        assertEquals(BarAction.Release(0f, 800f, down = false), g.up(230f, 2f, vy = -800f))
    }

    @Test
    fun aSwipeDownIsKnownOnceTheFingerIsUp() {
        g.down(100f, 20f)
        assertEquals(BarAction.Grab, g.move(100f, 41f))
        assertEquals(BarAction.Drag(0f, -47f), g.move(100f, 88f))
        assertEquals(BarAction.Drag(0f, -49f, down = true), g.move(100f, 90f))
        assertEquals(BarAction.Release(0f, 0f, down = true), g.up(100f, 90f))
    }

    @Test
    fun aSwipeDownIsTakenBackByGoingUpAgain() {
        g.down(100f, 20f)
        g.move(100f, 41f)
        g.move(100f, 120f)
        assertEquals("a slow release does what the last word was", BarAction.Drag(0f, -37f, down = true), g.move(100f, 78f))
        assertEquals(BarAction.Drag(0f, -35f, down = false), g.move(100f, 76f))
        assertEquals(BarAction.Release(0f, 0f, down = false), g.up(100f, 76f))
        g.down(100f, 20f)
        g.move(100f, 41f)
        g.move(100f, 120f)
        assertEquals("by its speed too", BarAction.Release(0f, 701f, down = false), g.up(100f, 120f, vy = -701f))
    }

    @Test
    fun aPullUpThatHurriesBackPutsNothingAway() {
        g.down(100f, 300f)
        g.move(100f, 270f)
        g.move(100f, 70f)
        assertEquals("still over its start", BarAction.Release(0f, -2000f, down = false), g.up(100f, 150f, vy = 2000f))
        g.down(100f, 300f)
        g.move(100f, 270f)
        g.move(100f, 70f)
        assertEquals("just past it", BarAction.Release(0f, -2000f, down = false), g.up(100f, 280f, vy = 2000f))
        g.down(100f, 300f)
        g.move(100f, 270f)
        g.move(100f, 70f)
        assertEquals("well past it", BarAction.Release(0f, -2000f, down = true), g.up(100f, 300f, vy = 2000f))
    }

    @Test
    fun aFlickDownIsOneHoweverShort() {
        g.down(100f, 20f)
        g.move(100f, 41f)
        assertEquals(BarAction.Release(0f, -701f, down = true), g.up(100f, 41f, vy = 701f))
    }

    @Test
    fun aSidewaysSwipeThatEndsLowPutsNothingAway() {
        g.down(100f, 20f)
        g.move(130f, 20f)
        g.move(300f, 150f)
        assertEquals(BarAction.Release(0f, 0f, down = false), g.up(300f, 150f))
    }

    @Test
    fun aSwipeDownThatWaversIsStillOneHalfWayBack() {
        g.down(100f, 20f)
        g.move(100f, 41f)
        g.move(100f, 120f)
        assertEquals(BarAction.Release(0f, 0f, down = true), g.up(100f, 78f))
        g.down(100f, 20f)
        g.move(100f, 41f)
        assertEquals("the next begins anew", BarAction.Release(0f, 0f, down = false), g.up(100f, 78f))
    }

    @Test
    fun aSecondFingerSettlesADragOnly() {
        g.down(100f, 20f)
        assertEquals(BarAction.None, g.secondFinger())
        g.down(100f, 60f)
        g.move(100f, 30f)
        assertEquals(BarAction.Settle, g.secondFinger())
        assertEquals("and the rest does nothing", BarAction.None, g.move(100f, -100f))
        assertEquals(BarAction.None, g.up(100f, -100f))
    }

    @Test
    fun aTouchOnAKeyMayWobbleFurther() {
        g.down(100f, 60f)
        assertEquals(BarAction.None, g.move(100f, 25f, onKey = true))
        assertEquals(BarAction.Grab, g.move(100f, 23f, onKey = true))
        assertEquals("up counts from there", BarAction.Drag(0f, 0f), g.move(100f, 23f, onKey = true))
    }

    @Test
    fun aSwipeDownFromAKeyIsNoLongerThanFromBesideIt() {
        g.down(100f, 20f)
        assertEquals(BarAction.Grab, g.move(100f, 57f, onKey = true))
        assertEquals(BarAction.Drag(0f, -49f, down = true), g.move(100f, 90f, onKey = true))
        assertEquals(BarAction.Release(0f, 0f, down = true), g.up(100f, 90f))
    }

    @Test
    fun aTouchThatAKeyNeedsIsNoSwipeOrTapAnyMore() {
        g.down(100f, 60f)
        assertEquals(BarAction.None, g.taken())
        assertEquals(BarAction.None, g.move(100f, -100f))
        assertEquals(BarAction.None, g.up(100f, -100f))
    }

    @Test
    fun aTouchThatStaysIsATap() {
        g.down(100f, 20f)
        g.move(110f, 25f)
        assertEquals(BarAction.Tap, g.up(110f, 25f))
    }

    @Test
    fun aTouchTakenAwayCancelsOnlyADrag() {
        g.down(100f, 20f)
        assertEquals(BarAction.None, g.cancel())
        g.down(100f, 20f)
        g.move(150f, 20f)
        assertEquals(BarAction.Cancel, g.cancel())
        assertEquals(BarAction.None, g.up(150f, 20f))
    }
}
