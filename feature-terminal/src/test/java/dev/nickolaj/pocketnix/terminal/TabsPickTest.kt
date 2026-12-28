package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.engine.ConsoleLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tab selection callbacks, focus tracking, and attention/seen handling in [Tabs]. */
class TabsPickTest {
    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test")

    private fun open(origin: Origin = Origin.Restored, backend: QuietBackend = QuietBackend()) = tabs.open(Tab.Kind.Pty("shell"), backend, origin = origin)

    /** Rings [tab]'s bell, whose stream is [backend]'s. */
    private fun ring(tab: Tab, backend: QuietBackend) {
        backend.sink.onOutput(byteArrayOf(7), 0, 1)
        tab.drainOutput()
    }

    @Test
    fun selectingATabInvokesTheCallbackEachTime() {
        val selected = ArrayList<Int>()
        tabs.onSelectTab = { tab, _ -> selected += tab.id }
        val tab = open()
        tabs.select(tab.id)
        tabs.select(tab.id)
        assertEquals(listOf(tab.id, tab.id), selected)
    }

    private fun titled(backend: QuietBackend, tab: Tab, title: String) {
        val osc = "\u001b]2;$title\u0007".toByteArray()
        backend.sink.onOutput(osc, 0, osc.size)
        tab.drainOutput()
    }

    @Test
    fun aRenameWithoutAChangeLeavesTheShellsTitleLive() {
        val backend = QuietBackend()
        val tab = open(backend = backend)
        titled(backend, tab, "~/src")
        tabs.rename(tab.id, "~/src ", shown = "~/src")
        titled(backend, tab, "~/dev")
        assertEquals("~/dev", tab.title)
    }

    @Test
    fun aNameStaysUntilItIsEmptied() {
        val backend = QuietBackend()
        val tab = open(backend = backend)
        tabs.rename(tab.id, "work", shown = "shell")
        titled(backend, tab, "~/dev")
        tabs.rename(tab.id, "work", shown = "work")
        assertEquals("work", tab.title)
        tabs.rename(tab.id, "", shown = "work")
        assertEquals("~/dev", tab.title)
    }

    @Test
    fun aTabThatIsNotThereInvokesNothing() {
        var called = false
        tabs.onSelectTab = { _, _ -> called = true }
        tabs.select(99)
        assertFalse(called)
    }

    @Test
    fun openingATabDoesNotMoveFocusOrSelect() {
        var called = false
        tabs.onSelectTab = { _, _ -> called = true }
        open(Origin.First)
        open(Origin.Restored)
        open(Origin.User)
        assertEquals(Tabs.NO_TAB, tabs.focused.value)
        assertFalse(called)
    }

    @Test
    fun theFocusedTabsCloseLeavesNoneFocused() {
        val first = open()
        val second = open()
        tabs.focusChanged(second.id)
        tabs.close(second.id)
        assertEquals(Tabs.NO_TAB, tabs.focused.value)
        assertEquals(listOf(tabs.console.id, first.id), tabs.all().map { it.id })
    }

    @Test
    fun aClosedTabLeavesTheOthersUnseen() {
        val first = open()
        val backend = QuietBackend()
        val last = open(backend = backend)
        tabs.screenStarted()
        tabs.focusChanged(first.id)
        ring(last, backend)
        tabs.close(first.id)
        assertEquals(Tabs.NO_TAB, tabs.focused.value)
        assertTrue(last.attention)
    }

    @Test
    fun aTabThatIsClosingLosesTheFocusAndItsAlertAndRunsOn() {
        val seen = ArrayList<Tab>()
        tabs.alerts = object : Tabs.Alerts {
            override fun alert(tab: Tab, watched: Boolean, screenShown: Boolean, title: String?, body: String?) = Unit

            override fun seen(tab: Tab) {
                seen += tab
            }
        }
        val tab = open()
        tabs.focusChanged(tab.id)
        tabs.closeSoon(tab.id)
        assertEquals(listOf(tab), seen)
        assertEquals(Tabs.NO_TAB, tabs.focused.value)
        assertSame(tab, tabs.closing.value)
        assertTrue(tab in tabs.all() && tab.model.running)
        assertFalse(tab in tabs.open())
        tabs.settle()
        assertNull(tabs.closing.value)
        assertFalse(tab in tabs.all())
    }

    @Test
    fun aKeptTabComesBackWithoutTheFocusThatANewOneTakes() {
        val tab = open(Origin.User)
        tabs.closeSoon(tab.id)
        tabs.keep()
        assertNull(tabs.closing.value)
        assertEquals(Origin.Restored, tab.origin)
    }

    @Test
    fun aSelectedTabIsClosingNoMore() {
        val tab = open()
        tabs.closeSoon(tab.id)
        tabs.select(tab.id)
        assertNull(tabs.closing.value)
        tabs.settle()
        assertTrue(tab in tabs.all())
    }

    @Test
    fun theConsoleIsNeverClosing() {
        tabs.closeSoon(tabs.console.id)
        assertNull(tabs.closing.value)
    }

    @Test
    fun releasedTabsLeaveNoneFocused() {
        val tab = open()
        tabs.focusChanged(tab.id)
        tabs.releaseAll()
        assertEquals(Tabs.NO_TAB, tabs.focused.value)
    }

    @Test
    fun theFocusedConsoleStaysSoWhenTheTabsAreReleased() {
        open()
        tabs.focusChanged(tabs.console.id)
        tabs.releaseAll()
        assertEquals(tabs.console.id, tabs.focused.value)
    }

    @Test
    fun aFocusedTabIsSeen() {
        val backend = QuietBackend()
        val tab = open(backend = backend)
        tabs.screenStarted()
        tabs.focusChanged(null)
        ring(tab, backend)
        assertTrue("no tab was shown", tab.attention)
        tabs.focusChanged(tab.id)
        assertFalse(tab.attention)
        ring(tab, backend)
        assertFalse("it's in view", tab.attention)
    }

    @Test
    fun noTabStaysFocusedWhenTheTabsAreReleased() {
        open()
        tabs.focusChanged(null)
        tabs.releaseAll()
        assertEquals(Tabs.NO_TAB, tabs.focused.value)
        assertNull(tabs.onSelectTab)
    }
}
