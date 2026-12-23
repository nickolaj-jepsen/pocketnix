package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.engine.ConsoleLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which selections are someone's pick, and what a screen that owns the selection sets. */
class TabsPickTest {
    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test")

    private fun open(origin: Origin = Origin.Restored, backend: QuietBackend = QuietBackend()) = tabs.open(Tab.Kind.Pty("shell"), backend, origin = origin)

    /** Rings [tab]'s bell, whose stream is [backend]'s. */
    private fun ring(tab: Tab, backend: QuietBackend) {
        backend.sink.onOutput(byteArrayOf(7), 0, 1)
        tab.drainOutput()
    }

    @Test
    fun aSelectedTabIsThePersonsPick() {
        val tab = open()
        tabs.select(tab.id)
        assertEquals(Pick(1, tab.id, 0, byGuest = false), tabs.picks.value)
    }

    @Test
    fun pickingTheSelectedTabAgainIsAnotherPick() {
        val tab = open()
        tabs.select(tab.id)
        tabs.select(tab.id)
        assertEquals(Pick(2, tab.id, 0, byGuest = false), tabs.picks.value)
    }

    @Test
    fun aTabThatIsNotThereIsNoPick() {
        tabs.select(99)
        assertNull(tabs.picks.value)
    }

    @Test
    fun aWindowsPickSaysWhoMadeIt() {
        tabs.selectWindow(7)
        assertEquals(Pick(1, null, 7, byGuest = false), tabs.picks.value)
        tabs.selectWindow(8, byGuest = true)
        assertEquals(Pick(2, null, 8, byGuest = true), tabs.picks.value)
    }

    @Test
    fun onlyATabThePersonOpenedIsPicked() {
        assertEquals(open(Origin.First).id, tabs.selected.value)
        assertEquals(open(Origin.Restored).id, tabs.selected.value)
        assertNull(tabs.picks.value)
        val tab = open(Origin.User)
        assertEquals(Pick(1, tab.id, 0, byGuest = false), tabs.picks.value)
    }

    @Test
    fun theTabAClosedOneGivesWayToIsNoPick() {
        val first = open()
        val second = open()
        tabs.close(second.id)
        assertEquals(first.id, tabs.selected.value)
        assertNull(tabs.picks.value)
    }

    @Test
    fun aClosedTabLeavesTheOthersUnseenWhileTheScreenLeads() {
        val first = open()
        val backend = QuietBackend()
        val last = open(backend = backend)
        tabs.screenStarted()
        tabs.led = true
        tabs.follow(first.id, 0)
        ring(last, backend)
        tabs.close(first.id)
        assertEquals(Tabs.NO_TAB, tabs.selected.value)
        assertTrue(last.attention)
    }

    @Test
    fun theConsoleThatReleasedTabsGiveWayToIsNoPick() {
        open()
        tabs.releaseAll()
        assertEquals(tabs.console.id, tabs.selected.value)
        assertNull(tabs.picks.value)
    }

    @Test
    fun theTerminalAWindowThatLeftGivesWayToIsNoPick() {
        tabs.selectWindow(7)
        tabs.windowsChanged(emptyList())
        assertEquals(0, tabs.selectedWindow.value)
        assertEquals(Pick(1, null, 7, byGuest = false), tabs.picks.value)
    }

    @Test
    fun followingSelectsWithoutAPick() {
        val tab = open()
        open()
        tabs.follow(tab.id, 0)
        assertEquals(tab.id, tabs.selected.value)
        tabs.follow(null, 7)
        assertEquals(Tabs.NO_TAB, tabs.selected.value)
        assertEquals(7, tabs.selectedWindow.value)
        assertNull(tabs.picks.value)
    }

    @Test
    fun aFollowedTabIsSeen() {
        val backend = QuietBackend()
        val tab = open(backend = backend)
        tabs.screenStarted()
        tabs.follow(null, 0)
        ring(tab, backend)
        assertTrue("no tab was shown", tab.attention)
        tabs.follow(tab.id, 0)
        assertFalse(tab.attention)
        ring(tab, backend)
        assertFalse("it's in view", tab.attention)
    }

    @Test
    fun noTabStaysSelectedWhenTheTabsAreReleased() {
        open()
        tabs.follow(null, 0)
        tabs.releaseAll()
        assertEquals(Tabs.NO_TAB, tabs.selected.value)
    }
}
