package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockedFocusTest {
    private val timer = ManualTimer()
    private val heard = ArrayList<Boolean>()
    private val focus = DockedFocus(timer) { heard += it }

    /** Longer than it's held back. */
    private fun pass() = timer.advance(1_000)

    @Test
    fun theTrackpadInFrontHasTheKeysWhileItsWindowDoes() {
        focus.pad(page = true, phone = false)
        assertFalse(focus.focused)
        focus.pad(page = true, phone = true)
        assertTrue(focus.focused)
        focus.pad(page = true, phone = false)
        pass()
        assertEquals(listOf(true, false), heard)
    }

    @Test
    fun theMonitorHasTheKeysWhateverPageIsInFront() {
        focus.pad(page = false, phone = false)
        focus.monitor(true)
        assertEquals(listOf(true), heard)
    }

    @Test
    fun keysThatGoFromOneWindowToTheOtherAreNoUnfocus() {
        focus.pad(page = true, phone = true)
        // The phone's window hears first, and the monitor's a tenth of a second later.
        focus.pad(page = true, phone = false)
        timer.advance(100)
        focus.monitor(true)
        pass()
        // The other order.
        focus.pad(page = true, phone = true)
        focus.monitor(false)
        pass()
        assertEquals(listOf(true), heard)
    }

    @Test
    fun anotherPageInFrontTakesTheKeysAtOnce() {
        focus.pad(page = true, phone = true)
        focus.pad(page = false, phone = true)
        assertEquals(listOf(true, false), heard)
    }

    @Test
    fun aPageThatGoesAndIsMadeAnewIsNoUnfocus() {
        focus.pad(page = true, phone = true)
        focus.pad(page = false, phone = false)
        focus.pad(page = true, phone = true)
        pass()
        assertEquals(listOf(true), heard)
    }
}
