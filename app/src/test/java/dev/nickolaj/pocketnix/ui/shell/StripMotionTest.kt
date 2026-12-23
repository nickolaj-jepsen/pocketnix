package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StripMotionTest {
    private fun motion(at: Int = 0, last: Int = 5) = StripMotion(density = 2f).apply {
        pitch = 1000f
        pagesChanged(emptyList(), (0..last).toList())
        jump(at)
    }

    /** Runs the flight in frames of 10 ms, from 0 on, and hands every position to [each]. */
    private fun StripMotion.land(each: (Float) -> Unit = {}): Long {
        var now = 0L
        while (frame(now)) {
            each(position)
            now += 10_000_000
            assertTrue("still flying at $position", now < 5_000_000_000)
        }
        return now
    }

    private fun dragged(from: Int, dx: Float) = motion(from).apply {
        grab()
        drag(dx)
    }

    @Test
    fun theStripFollowsTheFinger() {
        val m = dragged(1, -400f)
        assertEquals(1.4f, m.position, 0.001f)
        m.drag(250f)
        assertEquals(0.75f, m.position, 0.001f)
    }

    @Test
    fun aZoomedOutStripFollowsTheFinger() {
        val m = motion(1)
        m.go(1, 0, 0.5f)
        m.land()
        m.grab()
        m.drag(-250f)
        assertEquals(1.5f, m.position, 0.001f)
    }

    @Test
    fun theEndsResist() {
        assertEquals(-0.1f, dragged(0, 400f).position, 0.001f)
        assertEquals(5.1f, dragged(5, -400f).position, 0.001f)
    }

    @Test
    fun aStripCaughtPastItsEndDoesNotJump() {
        val m = dragged(0, 400f)
        m.grab()
        m.drag(0f)
        assertEquals(-0.1f, m.position, 0.001f)
    }

    @Test
    fun withoutAFlingItGoesToTheNearestPage() {
        assertEquals(1, dragged(1, -400f).release(0f, 0))
        assertEquals(2, dragged(1, -600f).release(0f, 0))
        // 350 dp a second at this density is 700 px.
        assertEquals(1, dragged(1, -400f).release(-699f, 0))
    }

    @Test
    fun aFlingGoesToTheNextPageHoweverShortTheDrag() {
        assertEquals(2, dragged(1, -30f).release(-701f, 0))
        assertEquals(0, dragged(1, 30f).release(701f, 0))
    }

    @Test
    fun aHardFlingCrossesSeveralPages() {
        // 0.3 of a page dragged and 15 pages a second for 0.18 s.
        assertEquals(3, dragged(0, -300f).release(-15_000f, 0))
        assertEquals(5, dragged(0, -300f).release(-90_000f, 0))
    }

    @Test
    fun aFlingBackEndsWhereTheDragBegan() {
        assertEquals(1, dragged(1, -900f).release(701f, 0))
    }

    @Test
    fun aFlingFromAHairBeforeThePageStillGetsPastIt() {
        val m = motion(1)
        m.go(2, 0)
        var now = 0L
        while (m.position < 1.98f) {
            now += 10_000_000
            m.frame(now)
        }
        assertTrue(m.moving)
        m.grab()
        m.drag(-5f)
        assertEquals(3, m.release(-701f, 0))
    }

    @Test
    fun aFlingBackFromMidFlightDoesNotSkipThePageItLeft() {
        val m = motion(2)
        m.go(1, 0)
        var now = 0L
        while (m.position > 1.8f) {
            now += 10_000_000
            m.frame(now)
        }
        assertTrue("caught at ${m.position}", m.position in 1.55f..1.8f)
        m.grab()
        m.drag(-20f)
        assertEquals(2, m.release(-701f, now))
    }

    @Test
    fun aSpeedThatIsNoNumberIsNoFling() {
        assertEquals(1, dragged(1, -100f).release(Float.NaN, 0))
    }

    @Test
    fun aCancelledDragGoesBack() {
        val m = dragged(1, -900f)
        assertEquals(1, m.cancel(0))
        m.land()
        assertEquals(1f, m.position, 0f)
    }

    @Test
    fun theSpringEndsAtRestOnItsPage() {
        val m = motion()
        m.go(3, 0, 0.6f)
        assertEquals(3, m.target)
        assertTrue(m.moving)
        val took = m.land()
        assertEquals(3f, m.position, 0f)
        assertEquals(0.6f, m.zoom, 0f)
        assertFalse(m.moving)
        assertNull(m.target)
        assertTrue("$took", took in 300_000_000..1_500_000_000)
    }

    @Test
    fun theSpringDoesNotPassItsPageByItself() {
        val m = motion()
        m.go(2, 0)
        var before = 0f
        m.land {
            assertTrue("$before then $it", it in before..2f)
            before = it
        }
    }

    @Test
    fun aNewTargetKeepsTheSpeed() {
        val m = motion()
        m.go(1, 0)
        m.frame(50_000_000)
        val at = m.position
        m.go(2, 50_000_000)
        assertEquals(at, m.position, 0f)
        m.frame(51_000_000)
        // The spring to page 1 does 5.7 pages a second there; one from a standstill would have moved a tenth of this.
        assertEquals(0.0059f, m.position - at, 0.0005f)
    }

    @Test
    fun aFingerCatchesAFlyingStrip() {
        val m = motion()
        m.go(4, 0)
        m.frame(50_000_000)
        val at = m.position
        m.grab()
        assertTrue(m.dragging)
        assertFalse(m.frame(60_000_000))
        assertEquals(at, m.position, 0f)
    }

    @Test
    fun aFlightIsNearlyThereOnceItIsCloseAndSlow() {
        val m = motion(1)
        assertFalse("at rest", m.nearlyThere)
        m.go(2, 0)
        assertFalse("just begun", m.nearlyThere)
        var now = 0L
        // 8 dp at this density are 16 px.
        while (m.position < 1.98f) {
            assertFalse("at ${m.position}", m.nearlyThere)
            now += 10_000_000
            m.frame(now)
        }
        while (m.position < 1.995f) {
            now += 10_000_000
            m.frame(now)
        }
        assertTrue(m.moving)
        assertTrue(m.nearlyThere)
    }

    @Test
    fun aFlingThatPassesItsPageIsNotNearlyThere() {
        val m = dragged(0, -950f)
        assertEquals(1, m.release(-2500f, 0))
        var passed = false
        var now = 0L
        while (m.position < 1f) {
            now += 1_000_000
            m.frame(now)
            passed = passed || (m.position in 0.99f..1f && !m.nearlyThere)
        }
        assertTrue(passed)
    }

    @Test
    fun aZoomStillUnderWayIsNotNearlyThere() {
        val m = motion(1)
        m.go(1, 0, 0.6f)
        m.frame(50_000_000)
        assertFalse(m.nearlyThere)
        m.frame(400_000_000)
        assertTrue(m.moving)
        assertTrue(m.nearlyThere)
    }

    @Test
    fun aCaughtZoomGoesOnWhereItWasGoing() {
        val m = motion(1)
        m.go(1, 0, 0.6f)
        m.frame(50_000_000)
        m.grab()
        m.release(0f, 0)
        m.land()
        assertEquals(0.6f, m.zoom, 0f)
    }

    @Test
    fun aPageInsertedToTheLeftDoesNotMoveWhatTheFingerHolds() {
        val m = dragged(1, -400f)
        m.pagesChanged(listOf(0, 1, 2), listOf(0, 9, 1, 2))
        assertEquals(2.4f, m.position, 0.001f)
        m.drag(-500f)
        assertEquals(2.5f, m.position, 0.001f)
    }

    @Test
    fun aFlightKeepsItsPageWhenOneIsInsertedToTheLeft() {
        val m = motion()
        m.go(2, 0)
        m.pagesChanged(listOf(0, 1, 2), listOf(9, 0, 1, 2))
        m.land()
        assertEquals(3f, m.position, 0f)
    }

    @Test
    fun aFlightKeepsItsPageWhenOneIsInsertedOnTheWay() {
        val m = motion()
        m.go(3, 0)
        m.frame(50_000_000)
        val at = m.position
        assertTrue("$at", at in 0.5f..1.4f)
        m.pagesChanged(listOf(0, 1, 2, 3, 4), listOf(0, 1, 9, 2, 3, 4))
        assertEquals(4, m.target)
        m.frame(50_000_000)
        assertEquals("without a jump", at, m.position, 0.001f)
        m.frame(51_000_000)
        // 1 ms at the old spring's 17 pages a second; from a standstill it would be a fortieth of this.
        assertTrue("nor a stop", m.position - at > 0.01f)
        m.land()
        assertEquals(4f, m.position, 0f)
    }

    @Test
    fun aFlightWhosePageWentLandsOnTheOneToItsLeft() {
        val m = motion()
        m.go(3, 0)
        m.pagesChanged(listOf(0, 1, 2, 3, 4), listOf(0, 1, 2, 4))
        assertEquals(2, m.target)
    }

    @Test
    fun aCancelledDragGoesBackToItsPageThoughOneCameBesideIt() {
        val m = dragged(1, -600f)
        m.pagesChanged(listOf(0, 1, 2), listOf(0, 1, 9, 2))
        assertEquals("page 2 stays under the finger", 2.6f, m.position, 0.001f)
        assertEquals(1, m.cancel(0))
    }

    @Test
    fun aStripAtRestStaysWithinFewerPages() {
        val m = motion(at = 5)
        m.pagesChanged(listOf(0, 1, 2, 3, 4, 5), listOf(0, 1, 2))
        assertEquals(2f, m.position, 0f)
    }

    @Test
    fun theLeftNeighbourSlidesToWhereTheMiddlePageWas() {
        val m = motion(at = 2)
        m.pagesChanged(listOf(0, 1, 2, 3, 4, 5), listOf(0, 1, 3, 4, 5), slideAt = 0)
        assertEquals(1f, m.position, 0f)
        assertFalse("the strip rests", m.moving)
        assertEquals("from its old place", -1f, m.shift(1), 0f)
        assertEquals("the right one stands", 0f, m.shift(2), 0f)
        var before = -1f
        val took = m.land {
            assertTrue("$before then ${m.shift(1)}", m.shift(1) in before..0f)
            before = m.shift(1)
        }
        assertFalse(m.sliding)
        assertEquals(0f, m.shift(1), 0f)
        assertTrue("$took", took in 200_000_000..800_000_000)
    }

    @Test
    fun theRightNeighbourSlidesInWhenAPageOnItsLeftWent() {
        val m = motion(at = 1)
        m.pagesChanged(listOf(0, 1, 2, 3), listOf(0, 1, 3), slideAt = 0)
        assertEquals(listOf(0f, 0f, 1f), (0..2).map(m::shift))
    }

    @Test
    fun aSecondPageThatGoesTakesTheSlideOnFromWhereItIs() {
        val m = motion(at = 1)
        m.pagesChanged(listOf(0, 1, 2, 3, 4), listOf(0, 1, 3, 4), slideAt = 0)
        m.frame(50_000_000)
        val left = m.shift(3)
        assertTrue("$left", left in 0.1f..0.9f)
        m.pagesChanged(listOf(0, 1, 3, 4), listOf(0, 1, 4), slideAt = 50_000_000)
        assertEquals(1 + left, m.shift(2), 0.001f)
    }

    @Test
    fun aPageThatComesDuringASlideDoesNotEndIt() {
        val m = motion(at = 1)
        m.pagesChanged(listOf(0, 1, 2, 3), listOf(0, 1, 3), slideAt = 0)
        m.frame(50_000_000)
        val at = m.shift(2)
        m.pagesChanged(listOf(0, 1, 3), listOf(0, 1, 3, 9), slideAt = 50_000_000)
        assertEquals(at, m.shift(2), 0.001f)
    }

    @Test
    fun aSlideGoesOnUnderAFinger() {
        val m = motion(at = 1)
        m.pagesChanged(listOf(0, 1, 2, 3), listOf(0, 1, 3), slideAt = 0)
        m.frame(50_000_000)
        val at = m.shift(2)
        m.grab()
        assertEquals(at, m.shift(2), 0f)
        assertTrue(m.frame(60_000_000))
        assertTrue(m.shift(2) < at)
        assertTrue(m.dragging)
    }

    @Test
    fun aPageThatComesOrAnUnwatchedChangeSlidesNothing() {
        val m = motion(at = 1)
        m.pagesChanged(listOf(0, 1, 2), listOf(0, 1, 9, 2), slideAt = 0)
        assertFalse(m.sliding)
        m.pagesChanged(listOf(0, 1, 9, 2), listOf(0, 1, 2))
        assertFalse(m.sliding)
    }

    @Test
    fun aStripWithoutASizeCanBeDragged() {
        val m = StripMotion(1f)
        m.pitch = 0f
        m.grab()
        m.drag(-10f)
        assertEquals(0, m.release(-5000f, 0))
    }
}
