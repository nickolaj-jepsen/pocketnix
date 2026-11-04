package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.engine.ConsoleLog
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TabsShownTest {
    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test")

    @Test
    fun aScreenShowsTheTerminalFromItsStartToItsStop() {
        assertFalse(tabs.shown)
        tabs.screenStarted()
        assertTrue(tabs.shown)
        tabs.screenStopped()
        assertFalse(tabs.shown)
    }

    @Test
    fun anOldScreensStopAfterANewOnesStartLeavesTheTerminalShown() {
        tabs.screenStarted()
        tabs.screenStarted()
        tabs.screenStopped()
        assertTrue(tabs.shown)
        tabs.screenStopped()
        assertFalse(tabs.shown)
    }

    @Test
    fun aStopWithoutAStartDoesntHideTheNextScreen() {
        tabs.screenStopped()
        tabs.screenStarted()
        assertTrue(tabs.shown)
        tabs.screenStarted()
        tabs.screenStopped()
        assertTrue(tabs.shown)
    }
}
