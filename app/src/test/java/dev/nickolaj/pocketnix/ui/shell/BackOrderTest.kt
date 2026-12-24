package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class BackOrderTest {
    private fun back(index: Int = 2, selection: Boolean = false, list: Boolean = false, overview: Boolean = false, fullscreen: Boolean = false, keyboard: Boolean = false) = BackOrder.step(index, list, overview, fullscreen, keyboard) { selection }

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
        assertEquals("the first page", BackOrder.Step.HIDE_KEYBOARD, back(index = 0, keyboard = true))
    }

    @Test
    fun theOverviewClosesBeforeTheStripMoves() {
        assertEquals(BackOrder.Step.CLOSE_OVERVIEW, back(index = 0, overview = true))
    }

    @Test
    fun aFullScreenIsLeftBeforeTheStripMoves() {
        assertEquals(BackOrder.Step.LEAVE_FULLSCREEN, back(fullscreen = true))
        assertEquals("the first page", BackOrder.Step.LEAVE_FULLSCREEN, back(index = 0, fullscreen = true))
        assertEquals("the overview over it goes first", BackOrder.Step.CLOSE_OVERVIEW, back(overview = true, fullscreen = true))
    }

    @Test
    fun thenItGoesToThePreviousPage() {
        assertEquals(BackOrder.Step.PREVIOUS, back(index = 1))
    }

    @Test
    fun atTheFirstPageItLeaves() {
        assertEquals(BackOrder.Step.LEAVE, back(index = 0))
    }

    @Test
    fun aSwipeDownPutsAwayWhatIsNearestTheBar() {
        assertEquals(BackOrder.Step.HIDE_KEYBOARD, BackOrder.swipeDown(overview = true, barRevealed = false, keyboard = true))
        assertEquals(BackOrder.Step.CLOSE_OVERVIEW, BackOrder.swipeDown(overview = true, barRevealed = false, keyboard = false))
        assertEquals(BackOrder.Step.HIDE_BAR, BackOrder.swipeDown(overview = false, barRevealed = true, keyboard = false))
        assertEquals("never off the page", BackOrder.Step.DONE, BackOrder.swipeDown(overview = false, barRevealed = false, keyboard = false))
    }
}
