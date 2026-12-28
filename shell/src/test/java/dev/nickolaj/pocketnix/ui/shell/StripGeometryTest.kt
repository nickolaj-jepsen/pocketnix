package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StripGeometryTest {
    // In the overview a page is 600 x 1200, with a pitch of 606, its top at 100.
    private val g = StripGeometry(width = 1000f, height = 2000f, gap = 10f, count = 4, overviewTop = 100f)

    @Test
    fun aPageStandsAPitchFromTheNext() {
        assertEquals(0f, g.translationX(1, 1f, 1f), 0.01f)
        assertEquals(1010f, g.translationX(2, 1f, 1f), 0.01f)
        assertEquals(-505f, g.translationX(1, 1.5f, 1f), 0.01f)
    }

    @Test
    fun thePagesBesideOneWithTheWholeScreenMakeRoomForItsSides() {
        fun aside(page: Int, position: Float, zoom: Float = 1f) = g.aside(page, wide = 1, left = 30f, right = 100f, position, zoom)
        assertEquals(listOf(-30f, 0f, 100f), (0..2).map { aside(it, 1f) })
        assertEquals("half way to the next", 50f, aside(2, 1.5f), 0.01f)
        assertEquals("there", 0f, aside(2, 2f), 0.01f)
        assertEquals("in the overview", 0f, aside(2, 1f, 0.6f), 0.01f)
    }

    @Test
    fun zoomedOutPagesStandCloser() {
        assertEquals(606f, g.translationX(2, 1f, 0.6f), 0.01f)
    }

    @Test
    fun theOverviewsPagesStandUnderItsTop() {
        assertEquals(0f, g.translationY(1f), 0.01f)
        // Scaled about its middle alone, the page's top edge would be at 400.
        assertEquals(-300f, g.translationY(0.6f), 0.01f)
    }

    @Test
    fun thePagesLowerEdgeRisesByTheWayToTheOverview() {
        assertEquals(2000f, g.bottom(1f), 0.01f)
        assertEquals(1300f, g.bottom(0.6f), 0.01f)
        assertEquals(700f, g.way, 0.01f)
    }

    @Test
    fun aPageIsOnScreenWhileAPartOfItIs() {
        assertTrue(g.onScreen(1, 1f, 1f))
        assertFalse(g.onScreen(2, 1f, 1f))
        assertTrue(g.onScreen(2, 1.02f, 1f))
        assertTrue(g.onScreen(2, 1f, 0.6f))
        assertFalse(g.onScreen(3, 1f, 0.6f))
        assertFalse(g.onScreen(4, 3.5f, 1f))
    }

    @Test
    fun aPointInTheOverviewHitsThePageThere() {
        assertEquals(1, g.pageAt(500f, 700f, 1f, 0.6f))
        assertEquals(2, g.pageAt(900f, 700f, 1f, 0.6f))
        assertEquals("the caption", 0, g.pageAt(100f, 50f, 1f, 0.6f))
    }

    @Test
    fun theRoomAroundTheCardsIsNoCard() {
        fun onCard(x: Float, y: Float, position: Float = 1f) = g.onCard(x, y, position, 0.6f, caption = 34f)
        assertTrue(onCard(500f, 700f))
        assertTrue("the caption", onCard(500f, 70f))
        assertFalse("over the captions", onCard(500f, 60f))
        assertFalse("under the pages", onCard(500f, 1301f))
        assertFalse("past the last page", onCard(900f, 700f, position = 3f))
    }

    @Test
    fun aPageThatSlidesIsHitWhereItIsDrawn() {
        // Page 1 comes from the left into the room of one that went.
        val shift = { page: Int -> if (page <= 1) -1f else 0f }
        assertEquals(1, g.pageAt(100f, 700f, 1f, 0.6f, shift))
        assertNull("the room", g.pageAt(500f, 700f, 1f, 0.6f, shift))
        assertEquals(2, g.pageAt(900f, 700f, 1f, 0.6f, shift))
    }

    @Test
    fun aPointBelowThePagesOrPastTheEndsHitsNone() {
        assertNull(g.pageAt(500f, 1301f, 1f, 0.6f))
        assertNull(g.pageAt(100f, 700f, 0f, 0.6f))
        assertNull(g.pageAt(900f, 700f, 3f, 0.6f))
    }

    @Test
    fun aScaledEdgeMovesTowardsItsPivot() {
        assertEquals(100f, StripGeometry.scaled(edge = 100f, pivot = 500f, zoom = 1f, translation = 0f), 0.01f)
        assertEquals(290f, StripGeometry.scaled(edge = 100f, pivot = 500f, zoom = 0.6f, translation = -10f), 0.01f)
    }

    @Test
    fun theStripIsShrunkInTheOverviewOnly() {
        assertEquals(0f, g.shrunk(1f), 0.01f)
        assertEquals(0.5f, g.shrunk(0.8f), 0.01f)
        assertEquals(1f, g.shrunk(0.6f), 0.01f)
    }

    @Test
    fun aStripWithoutASizeHasNothingToHit() {
        assertNull(StripGeometry(0f, 0f, 0f, 3).pageAt(0f, 0f, 0f, 1f))
    }

    @Test
    fun anInsertToTheLeftMovesThePositionAlong() {
        assertEquals(1, reanchor(1.4f, listOf("a", "b", "c"), listOf("a", "x", "b", "c")))
        assertEquals(0, reanchor(1.4f, listOf("a", "b", "c"), listOf("a", "b", "x", "c")))
    }

    @Test
    fun aPageThatWentLeavesItsPlaceToItsLeftThenItsRight() {
        assertEquals(-1, reanchor(1f, listOf("a", "b", "c"), listOf("a", "c")))
        assertEquals(0, reanchor(0f, listOf("a", "b"), listOf("b")))
    }

    @Test
    fun aWholeNewStripStartsAtItsFirstPage() {
        assertEquals(-2, reanchor(2f, listOf("a", "b", "c"), listOf("x")))
        assertEquals(0, reanchor(2f, emptyList<String>(), listOf("x")))
    }
}
