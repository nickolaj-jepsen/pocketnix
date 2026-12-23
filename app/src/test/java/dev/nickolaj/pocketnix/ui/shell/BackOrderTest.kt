package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class BackOrderTest {
    private fun back(index: Int = 2, selection: Boolean = false, overview: Boolean = false, barRevealed: Boolean = false, keyboard: Boolean = false) = BackOrder.step(index, overview, barRevealed, keyboard) { selection }

    @Test
    fun aSelectionEndsFirst() {
        assertEquals(BackOrder.Step.DONE, back(selection = true, overview = true, barRevealed = true, keyboard = true))
    }

    @Test
    fun theKeyboardClosesBeforeWhatItIsOpenOver() {
        assertEquals(BackOrder.Step.HIDE_KEYBOARD, back(keyboard = true))
        assertEquals("the overview's search", BackOrder.Step.HIDE_KEYBOARD, back(keyboard = true, overview = true))
        assertEquals("the first page", BackOrder.Step.HIDE_KEYBOARD, back(index = 0, keyboard = true))
    }

    @Test
    fun theOverviewClosesBeforeTheStripMoves() {
        assertEquals(BackOrder.Step.CLOSE_OVERVIEW, back(index = 0, overview = true))
    }

    @Test
    fun aRevealedBarHidesBeforeTheStripMoves() {
        assertEquals(BackOrder.Step.HIDE_BAR, back(barRevealed = true))
    }

    @Test
    fun thenItGoesToThePreviousPage() {
        assertEquals(BackOrder.Step.PREVIOUS, back(index = 1))
    }

    @Test
    fun atTheFirstPageItLeaves() {
        assertEquals(BackOrder.Step.LEAVE, back(index = 0))
    }
}
