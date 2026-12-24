package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class BackOrderTest {
    private fun back(before: Boolean = true, selection: Boolean = false, list: Boolean = false, overview: Boolean = false, fullscreen: Boolean = false, keyboard: Boolean = false) = BackOrder.step(before, list, overview, fullscreen, keyboard) { selection }

    @Test
    fun theListOfPagesClosesBeforeAnything() {
        assertEquals(BackOrder.Step.CLOSE_LIST, back(list = true, selection = true, overview = true, fullscreen = true, keyboard = true))
    }

    @Test
    fun aSelectionEndsFirst() {
        assertEquals(BackOrder.Step.DONE, back(selection = true, overview = true, fullscreen = true, keyboard = true))
    }

    @Test
    fun theKeyboardClosesBeforeWhatItIsOpenOver() {
        assertEquals(BackOrder.Step.HIDE_KEYBOARD, back(keyboard = true))
        assertEquals("the overview's search", BackOrder.Step.HIDE_KEYBOARD, back(keyboard = true, overview = true))
        assertEquals("a full screen", BackOrder.Step.HIDE_KEYBOARD, back(keyboard = true, fullscreen = true))
        assertEquals("no page before it", BackOrder.Step.HIDE_KEYBOARD, back(before = false, keyboard = true))
    }

    @Test
    fun theOverviewClosesBeforeTheStripMoves() {
        assertEquals(BackOrder.Step.CLOSE_OVERVIEW, back(before = false, overview = true))
    }

    @Test
    fun aFullScreenIsLeftBeforeTheStripMoves() {
        assertEquals(BackOrder.Step.LEAVE_FULLSCREEN, back(fullscreen = true))
        assertEquals("no page before it", BackOrder.Step.LEAVE_FULLSCREEN, back(before = false, fullscreen = true))
        assertEquals("the overview over it goes first", BackOrder.Step.CLOSE_OVERVIEW, back(overview = true, fullscreen = true))
    }

    @Test
    fun thenItGoesToThePageBefore() {
        assertEquals(BackOrder.Step.PREVIOUS, back())
    }

    @Test
    fun withoutOneItLeaves() {
        assertEquals(BackOrder.Step.LEAVE, back(before = false))
    }

    @Test
    fun aSwipeDownPutsAwayWhatIsNearestTheBar() {
        assertEquals(BackOrder.Step.HIDE_KEYBOARD, BackOrder.swipeDown(overview = true, barRevealed = false, keyboard = true))
        assertEquals(BackOrder.Step.CLOSE_OVERVIEW, BackOrder.swipeDown(overview = true, barRevealed = false, keyboard = false))
        assertEquals(BackOrder.Step.HIDE_BAR, BackOrder.swipeDown(overview = false, barRevealed = true, keyboard = false))
        assertEquals("never off the page", BackOrder.Step.DONE, BackOrder.swipeDown(overview = false, barRevealed = false, keyboard = false))
    }
}
