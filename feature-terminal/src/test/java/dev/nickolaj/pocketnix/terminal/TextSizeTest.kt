package dev.nickolaj.pocketnix.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSizeTest {
    // A Pixel 8 Pro's.
    private val density = 2.625f

    @Test
    fun aSizeNeverChangedIsShownAsWhatItIs() {
        assertEquals(12, TextSize.dp(0, density))
        assertTrue(TextSize.isDefault(0, density))
    }

    @Test
    fun aPinchedSizeIsShownInWholeDp() {
        assertEquals(15, TextSize.dp(40, density))
        assertFalse(TextSize.isDefault(40, density))
    }

    @Test
    fun aStepUpAndBackIsTheDefaultAgain() {
        val up = TextSize.stepped(0, 1, density)!!
        assertEquals(13, TextSize.dp(up, density))
        assertFalse(TextSize.isDefault(up, density))
        assertTrue(TextSize.isDefault(TextSize.stepped(up, -1, density)!!, density))
    }

    @Test
    fun everyStepMovesTheSizeShown() {
        for (density in listOf(1.33f, 1.7f, 2f, 2.625f, 3.5f)) {
            var stored = 0
            var shown = 12
            while (true) {
                stored = TextSize.stepped(stored, 1, density) ?: break
                assertEquals("at density $density", ++shown, TextSize.dp(stored, density))
            }
        }
    }

    @Test
    fun theStepsEndWhereAPinchDoes() {
        // 13 px, the last whole dp above a pinch's smallest.
        assertNull(TextSize.stepped(13, -1, density))
        assertNull(TextSize.stepped(96, 1, density))
    }
}
