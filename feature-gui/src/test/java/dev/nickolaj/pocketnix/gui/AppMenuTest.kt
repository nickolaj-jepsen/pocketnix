package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMenuTest {
    private fun needsNewWindow(vararg actions: Pair<String, String>) = AppEntry("app", "App", actions = actions.map { (id, name) -> AppAction(id, name, "") }).needsNewWindow

    @Test
    fun anAppsOwnNewWindowStandsInForTheLaunchers() {
        assertFalse("Firefox", needsNewWindow("new-window" to "New Window", "new-private-window" to "New Private Window"))
        assertFalse("in the guest's language", needsNewWindow("new-window" to "Neues Fenster"))
        assertFalse("under another id", needsNewWindow("NewWin" to "New window"))
    }

    @Test
    fun otherActionsLeaveTheLaunchersOwn() {
        assertTrue("none", needsNewWindow())
        assertTrue("another kind of window", needsNewWindow("new-private-window" to "New Private Window", "new-empty-window" to "New Empty Window"))
    }
}
