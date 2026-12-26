package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PadViewTest {
    /** Three lines at size 40, the longest 900 wide. */
    private fun size(width: Int, height: Int) = PadView.hintSize(size = 40f, wide = 900f, width, height)

    @Test
    fun theHintShrinksToThePadsWidthOrHeight() {
        assertEquals("room for all of it", 40f, size(1080, 1500), 0f)
        assertEquals(20f, size(500, 1500), 0.01f)
        assertEquals("landscape, over a keyboard", 20f, size(2400, 96), 0.01f)
        assertEquals("the narrower fit", 10f, size(500, 48), 0.01f)
    }

    @Test
    fun aScreenReaderHearsWhatThePadIsBeforeItsGestures() {
        val first = PadView.SPOKEN.substringBefore(". ").lowercase()
        assertTrue(first, "trackpad" in first && "monitor" in first)
    }
}
