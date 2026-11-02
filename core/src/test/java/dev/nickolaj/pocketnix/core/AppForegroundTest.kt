package dev.nickolaj.pocketnix.core

import android.app.Activity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppForegroundTest {
    // Stand-ins: a guest window's activity runs in a task of its own, so the terminal screen is stopped behind it.
    private class GuestWindow : Activity()
    private class Terminal : Activity()
    private class Picker :
        Activity(),
        Helper

    @Test
    fun aGuestWindowInFrontIsTheForeground() {
        val foreground = AppForeground()
        val terminal = Terminal()
        foreground.onActivityStarted(terminal)
        foreground.onActivityStarted(GuestWindow())
        foreground.onActivityStopped(terminal)
        assertTrue(foreground.visible.value)
    }

    @Test
    fun aHelperAloneIsNotTheForeground() {
        val foreground = AppForeground()
        foreground.onActivityStarted(Picker())
        assertFalse(foreground.visible.value)
    }

    @Test
    fun stoppingTheLastActivityLeavesTheForeground() {
        val foreground = AppForeground()
        val window = GuestWindow()
        val picker = Picker()
        foreground.onActivityStarted(window)
        foreground.onActivityStarted(picker)
        foreground.onActivityStopped(window)
        assertFalse(foreground.visible.value)
    }

    @Test
    fun becomingVisibleTellsTheListenersOnce() {
        val foreground = AppForeground()
        var told = 0
        foreground.onVisible { told++ }
        foreground.onActivityStarted(Terminal())
        foreground.onActivityStarted(GuestWindow())
        assertEquals(1, told)
    }
}
