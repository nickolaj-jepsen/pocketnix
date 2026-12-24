package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.terminal.ghostty.TerminalTouch
import dev.nickolaj.pocketnix.terminal.ghostty.cellMiddle
import dev.nickolaj.pocketnix.terminal.ghostty.flingRange
import dev.nickolaj.pocketnix.terminal.ghostty.programGetsMouse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalTouchTest {
    private val touch = TerminalTouch(300).apply { down(0, scrolledBack = false) }

    @Test
    fun aDragScrollsWholeRowsAndKeepsTheRest() {
        assertEquals(0, touch.drag(15f, 20))
        assertEquals(1, touch.drag(15f, 20))
        assertEquals(-1, touch.drag(-30f, 20))
        assertFalse(touch.clicks)
        assertTrue(touch.flings)
    }

    @Test
    fun aNewTouchStartsAfresh() {
        touch.drag(15f, 20)
        touch.down(0, scrolledBack = false)
        assertTrue(touch.clicks)
        assertEquals(0, touch.drag(15f, 20))
    }

    @Test
    fun aPinchNeitherScrollsNorFlingsNorClicks() {
        touch.pinched()
        assertEquals(0, touch.drag(100f, 20))
        assertFalse(touch.flings)
        assertFalse(touch.clicks)
    }

    @Test
    fun aTapActsAtOnceAndADoubleTapOnce() {
        assertTrue(touch.taps(1000))
        touch.down(0, scrolledBack = false)
        assertFalse(touch.taps(1200))
        touch.down(0, scrolledBack = false)
        assertTrue(touch.taps(1301))
    }

    @Test
    fun aProgramGetsBothClicksOfADoubleTap() {
        assertTrue(touch.clicks)
        touch.taps(1000)
        touch.down(0, scrolledBack = false)
        assertTrue(touch.clicks)
    }

    @Test
    fun aTouchThatStopsAFlingIsNoTap() {
        for (left in listOf(30, -30)) {
            touch.down(left, scrolledBack = false)
            assertFalse(touch.taps(1000))
            assertFalse(touch.clicks)
            assertTrue("it may fling again", touch.flings)
        }
    }

    @Test
    fun aFlingOnItsLastRowDoesNotCostATap() {
        touch.down(-1, scrolledBack = false)
        assertTrue(touch.clicks)
        assertTrue(touch.taps(1000))
    }

    @Test
    fun aLongPressIsNoClick() {
        touch.longPressed()
        assertFalse(touch.clicks)
    }

    @Test
    fun aTouchOnRowsScrolledBackToIsTheViewsUntilItLifts() {
        touch.down(0, scrolledBack = true)
        assertFalse(touch.reachesProgram)
        assertFalse(touch.clicks)
        assertTrue("it still opens links and the keyboard", touch.taps(1000))
        assertEquals(1, touch.drag(20f, 20))
        assertFalse(touch.reachesProgram)
        touch.down(0, scrolledBack = false)
        assertTrue(touch.reachesProgram)
        assertTrue(touch.clicks)
    }

    @Test
    fun aProgramGetsTheMouseOnlyWhereItsScreenShows() {
        assertTrue(programGetsMouse(mouseTracking = true, topRow = 0))
        assertFalse(programGetsMouse(mouseTracking = true, topRow = -1))
        assertFalse(programGetsMouse(mouseTracking = false, topRow = 0))
    }

    @Test
    fun aFlingEndsAtTheOldestRowButNotWhereTheBottomWas() {
        assertEquals(-40, flingRange(topRow = -10, scrollOffset = 40).first)
        assertTrue(flingRange(topRow = -10, scrollOffset = 40).last > 10)
    }

    @Test
    fun aFlingHasNowhereToGoWithoutScrollback() {
        assertEquals(0..0, flingRange(topRow = 0, scrollOffset = 0))
    }

    @Test
    fun aTouchBesideTheLastWholeCellIsInThatCell() {
        assertEquals(1016.5f, cellMiddle(54, count = 54, size = 19))
        assertEquals(9.5f, cellMiddle(-1, count = 54, size = 19))
        assertEquals(28.5f, cellMiddle(1, count = 54, size = 19))
        assertEquals(9.5f, cellMiddle(3, count = 0, size = 19))
    }
}
