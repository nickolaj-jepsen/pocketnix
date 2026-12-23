package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Test

/** At density 2: a finger may stray 20 px, and a swipe up or down is 48. */
class BarGestureTest {
    private val g = BarGesture(2f)

    private fun tap(x: Float, now: Long): BarAction {
        g.down(x, 20f)
        return g.up(x, now)
    }

    @Test
    fun aSidewaysSwipeDragsTheStripFromWhereItWasTaken() {
        g.down(100f, 20f)
        assertEquals(BarAction.None, g.move(119f, 20f))
        assertEquals(BarAction.Grab, g.move(125f, 20f))
        assertEquals(BarAction.Drag(-30f), g.move(95f, 60f))
        assertEquals(BarAction.Release, g.up(95f, 0))
    }

    @Test
    fun aSwipeUpOpensTheOverviewOnce() {
        g.down(100f, 60f)
        assertEquals(BarAction.None, g.move(100f, 12f))
        assertEquals(BarAction.Overview, g.move(100f, 11f))
        assertEquals(BarAction.None, g.move(200f, -50f))
        assertEquals(BarAction.None, g.up(200f, 0))
    }

    @Test
    fun aSwipeUpThatStopsShortIsNoTap() {
        g.down(100f, 60f)
        assertEquals(BarAction.None, g.move(100f, 25f))
        assertEquals(BarAction.None, g.up(100f, 0))
        g.down(100f, 60f)
        g.move(100f, 25f)
        g.move(100f, 60f)
        assertEquals("nor when the finger comes back", BarAction.None, g.up(100f, 0))
    }

    @Test
    fun aSwipeDownPutsAwayOnce() {
        g.down(100f, 20f)
        assertEquals(BarAction.None, g.move(100f, 68f))
        assertEquals(BarAction.Down, g.move(100f, 69f))
        assertEquals(BarAction.None, g.move(200f, 60f))
        assertEquals(BarAction.None, g.up(100f, 0))
    }

    @Test
    fun aTouchThatStaysIsATap() {
        g.down(100f, 20f)
        g.move(110f, 25f)
        assertEquals(BarAction.Tap, g.up(110f, 0))
    }

    @Test
    fun aSecondTapInTimeAndPlaceIsADoubleTap() {
        assertEquals(BarAction.Tap, tap(100f, 1000))
        assertEquals(BarAction.DoubleTap, tap(150f, 1300))
        assertEquals("a third starts over", BarAction.Tap, tap(150f, 1400))
    }

    @Test
    fun aLateOrDistantTapIsTheFirstOfItsOwn() {
        tap(100f, 1000)
        assertEquals(BarAction.Tap, tap(100f, 1301))
        assertEquals(BarAction.Tap, tap(300f, 1400))
        assertEquals(BarAction.DoubleTap, tap(300f, 1500))
    }

    @Test
    fun aDragBetweenTwoTapsKeepsThemApart() {
        tap(100f, 1000)
        g.down(100f, 20f)
        g.move(150f, 20f)
        g.up(150f, 1100)
        assertEquals(BarAction.Tap, tap(100f, 1200))
    }

    @Test
    fun aTouchTakenAwayCancelsOnlyADrag() {
        g.down(100f, 20f)
        assertEquals(BarAction.None, g.cancel())
        g.down(100f, 20f)
        g.move(150f, 20f)
        assertEquals(BarAction.Cancel, g.cancel())
        assertEquals(BarAction.None, g.up(150f, 0))
    }
}
