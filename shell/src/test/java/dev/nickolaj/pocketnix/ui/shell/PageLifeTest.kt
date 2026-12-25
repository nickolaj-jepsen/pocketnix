package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageLifeTest {
    private val life = PageLife()

    @Test
    fun aPageWithoutALiveViewShowsItsStillOrElseItsCard() {
        assertEquals(Cover.STILL, life.cover(still = true))
        assertEquals(Cover.CARD, life.cover(still = false))
    }

    @Test
    fun theCoverStaysUntilThePageDraws() {
        val view = life.open()
        assertEquals(Cover.STILL, life.cover(still = true))
        assertEquals(Cover.CARD, life.cover(still = false))
        assertTrue(life.drew(view))
        assertEquals(Cover.NONE, life.cover(still = true))
    }

    @Test
    fun aPageThatDrawsNothingLosesItsCoverInTheEnd() {
        life.open()
        assertTrue(life.timedOut())
        assertEquals(Cover.NONE, life.cover(still = true))
        assertFalse("it has drawn nothing", life.drawn)
    }

    @Test
    fun aFirstPictureAfterTheTimeoutStillCounts() {
        val view = life.open()
        life.timedOut()
        assertTrue(life.drew(view))
        assertTrue(life.drawn)
    }

    @Test
    fun anEarlierViewsPictureLiftsNoCover() {
        val earlier = life.open()
        life.close()
        life.open()
        assertFalse(life.drew(earlier))
        assertEquals(Cover.CARD, life.cover(still = false))
    }

    @Test
    fun aClosedPageDrawsNothing() {
        val view = life.open()
        life.close()
        assertFalse(life.drew(view))
        assertFalse(life.timedOut())
    }

    @Test
    fun aLeavingPageGoesOnceItsStillIsThere() {
        life.open()
        val leave = life.leave()
        assertTrue(life.leaving)
        assertTrue(life.left(leave))
        life.close()
        assertFalse("the timeout after the still", life.left(leave))
    }

    @Test
    fun aPageWantedAgainIsNotLetGoByItsLateStill() {
        life.open()
        val first = life.leave()
        life.stay()
        assertFalse(life.leaving)
        assertFalse(life.left(first))
        val second = life.leave()
        assertFalse(life.left(first))
        assertTrue(life.left(second))
    }
}
