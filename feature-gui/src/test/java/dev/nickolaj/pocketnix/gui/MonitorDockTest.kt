package dev.nickolaj.pocketnix.gui

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.coreui.PageHost
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A real [GuiSession]'s windows on a monitor whose screen is a [FakeScreen]. */
class MonitorDockTest : SessionRig() {
    @Before
    fun connected() {
        monitors.monitor = WIDE
        connect { toplevel(FOOT, "foot").toplevel(TERM, "term") }
    }

    private fun dock(id: Int): FakeDocked {
        session.showOnMonitor(id)
        idle()
        return checkNotNull(screen.shown)
    }

    private fun docking(id: Int) = session.windows.value.inApp.first { it.id == id }.docking

    /** Time for the monitor to be asked once more. */
    private fun askAgain() = retries.advance(MonitorDock.RETRY_MS)

    private fun activate(id: Int) = settle { json(JSONObject().put("type", "activate").put("window", id)) }

    private fun activity(id: Int) = Host(id).also {
        session.popOut(id)
        idle()
        assertTrue(session.bind(it, 7, "i-1", id))
    }

    @Test
    fun aDockedWindowOpensNoTaskAndTakesNoPage() {
        val page = Host(FOOT)
        assertTrue(session.bindPage(page, FOOT, "i-1"))
        val docked = dock(FOOT)
        assertEquals(WIDE, docked.monitor)
        assertTrue(page.dismissed)
        assertEquals(emptyList<Int>(), tasks.opened)
        assertFalse(session.bindPage(Host(FOOT), FOOT, "i-1"))
        assertFalse(docked.dismissed)

        session.showOnPhone(FOOT)
        assertTrue(session.bindPage(Host(FOOT), FOOT, "i-1"))
        assertTrue(docked.dismissed)
        assertEquals("the keys come along", 1, screen.toPhone)
        assertEquals("i-1/$FOOT", next(picked).id)
    }

    @Test
    fun aSecondWindowSendsTheFirstBackToItsPage() {
        val foot = dock(FOOT)
        val term = dock(TERM)
        assertTrue(foot.dismissed)
        assertFalse(term.dismissed)
        assertEquals(0, docking(FOOT))
        assertNull(session.monitorOf(FOOT))
        assertTrue(session.bindPage(Host(FOOT), FOOT, "i-1"))
    }

    @Test
    fun aMonitorThatRefusesIsAskedAgain() {
        screen.refusals = 2
        session.showOnMonitor(FOOT)
        assertNull(session.monitorOf(FOOT))
        assertEquals("it stays on its page until then", 0, docking(FOOT))
        askAgain()
        assertNull(session.monitorOf(FOOT))
        askAgain()
        assertEquals(WIDE, session.monitorOf(FOOT))
        assertEquals(0, screen.complaints)
    }

    @Test
    fun aMonitorThatKeepsRefusingIsLeftAlone() {
        screen.refusals = Int.MAX_VALUE
        session.showOnMonitor(FOOT)
        repeat(MonitorDock.TRIES) { askAgain() }
        assertEquals(1, screen.complaints)
        assertFalse(screen.shellThere)
        screen.refusals = 0
        askAgain()
        assertNull(session.monitorOf(FOOT))
    }

    /** Waiting doesn't help there. */
    @Test
    fun aMonitorThatHasTheShellIsSaidToRefuseForThat() {
        screen.refusals = Int.MAX_VALUE
        screen.shellOn.value = WIDE.displayId
        session.showOnMonitor(FOOT)
        repeat(MonitorDock.TRIES) { askAgain() }
        assertEquals(1, screen.complaints)
        assertTrue(screen.shellThere)
    }

    @Test
    fun aWindowThatClosesWhileItWaitsIsNotDocked() {
        screen.refusals = 1
        session.showOnMonitor(FOOT)
        settle { json(JSONObject().put("type", "toplevel-removed").put("id", FOOT)) }
        askAgain()
        assertEquals(emptyList<FakeDocked>(), screen.took)
        assertEquals(0, screen.complaints)
    }

    @Test
    fun aWaitEndsWithItsGuest() {
        screen.refusals = 1
        session.showOnMonitor(FOOT)
        session.stop(closeWindows = true)
        connect("i-2") { toplevel(FOOT, "another") }
        askAgain()
        assertEquals(emptyList<FakeDocked>(), screen.took)
    }

    @Test
    fun aWindowThatClosesAsItIsShownTakesNoMonitorFromAnother() {
        val foot = dock(FOOT)
        screen.onShow = { settle { json(JSONObject().put("type", "toplevel-removed").put("id", TERM)) } }
        session.showOnMonitor(TERM)
        idle()
        assertTrue(screen.took.last().dismissed)
        assertNull("another had its screen", session.monitorOf(FOOT))
        assertTrue(foot.dismissed)
    }

    @Test
    fun aMonitorPulledWhileAWindowWaitsEndsTheWait() {
        screen.refusals = 1
        session.showOnMonitor(FOOT)
        monitors.unplug()
        askAgain()
        assertNull(session.monitorOf(FOOT))
        assertEquals(0, screen.complaints)
    }

    @Test
    fun aLostScreenPutsTheWindowBackOnItsPage() {
        val docked = dock(FOOT)
        screen.onLost()
        idle()
        assertNull(session.monitorOf(FOOT))
        assertTrue(docked.dismissed)
        assertTrue(session.bindPage(Host(FOOT), FOOT, "i-1"))
        screen.onLost()
    }

    @Test
    fun anotherModeIsAnotherDockingAndANewRefreshRateIsNot() {
        val first = dock(FOOT)
        val number = docking(FOOT)
        monitors.monitor = WIDE.copy(refresh = 120_000)
        monitors.changed(WIDE.displayId)
        assertEquals(120_000, session.monitorOf(FOOT)?.refresh)
        assertEquals(number, docking(FOOT))
        assertFalse(first.dismissed)

        monitors.monitor = WIDE.copy(width = 1920, height = 1080)
        monitors.changed(WIDE.displayId)
        assertNotEquals(number, docking(FOOT))
        assertTrue(first.dismissed)
        assertEquals(1920, screen.shown?.monitor?.width)
    }

    /** The next plug-in of [m], a display of its own to Android. */
    private fun plugInAgain(m: Monitor = WIDE) {
        monitors.plugIn(m.copy(displayId = m.displayId + 1))
        idle()
    }

    @Test
    fun aMonitorThatComesBackSoonGetsItsWindowAgain() {
        val first = dock(FOOT)
        monitors.unplug()
        idle()
        assertTrue(first.dismissed)
        retries.advance(MonitorDock.REPLUG_MS - 1)
        plugInAgain()
        assertEquals(WIDE.displayId + 1, session.monitorOf(FOOT)?.displayId)
        assertNull("no page comes to the front for it", picked.poll())
    }

    @Test
    fun aMonitorThatComesBackLaterGetsNothing() {
        dock(FOOT)
        monitors.unplug()
        retries.advance(MonitorDock.REPLUG_MS)
        plugInAgain()
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun anotherMonitorGetsNothing() {
        for (other in listOf(WIDE.copy(product = "DEL 2 P2419H"), WIDE.copy(width = 1920, height = 1080))) {
            monitors.plugIn(WIDE)
            dock(FOOT)
            monitors.unplug()
            plugInAgain(other)
            assertNull("$other", session.monitorOf(FOOT))
            retries.advance(MonitorDock.REPLUG_MS)
        }
    }

    @Test
    fun withTheAppOutOfSightAMonitorGetsNothingAgain() {
        dock(FOOT)
        monitors.unplug()
        tasks.visible = false
        plugInAgain()
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun aWindowTakenToThePhoneStaysThere() {
        dock(FOOT)
        session.showOnPhone(FOOT)
        monitors.unplug()
        plugInAgain()
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun aWindowPoppedOutMeanwhileIsNotDockedAgain() {
        dock(FOOT)
        monitors.unplug()
        session.popOut(FOOT)
        session.popIn(FOOT)
        plugInAgain()
        assertNull(session.monitorOf(FOOT))
    }

    /** The next guest's compositor counts its windows from the start too. */
    @Test
    fun anotherGuestsWindowIsNotDockedAgain() {
        dock(FOOT)
        monitors.unplug()
        session.stop(closeWindows = true)
        connect("i-2") { toplevel(FOOT, "foot") }
        plugInAgain()
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun aWindowShownMeanwhileKeepsTheMonitor() {
        dock(FOOT)
        monitors.unplug()
        plugInAgain(WIDE.copy(product = "DEL 2 P2419H"))
        dock(TERM)
        plugInAgain()
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun aMonitorThatDropsAgainBeforeItTookItsWindowStillGetsIt() {
        dock(FOOT)
        monitors.unplug()
        screen.refusals = 1
        plugInAgain()
        monitors.unplug()
        askAgain()
        plugInAgain()
        assertNotNull(session.monitorOf(FOOT))
    }

    /** Nobody asked for the docking, so nobody waits for word of it. */
    @Test
    fun aMonitorThatComesBackAndRefusesIsAskedAgainInSilence() {
        dock(FOOT)
        monitors.unplug()
        screen.refusals = 1
        plugInAgain()
        assertNull(session.monitorOf(FOOT))
        askAgain()
        assertEquals(WIDE.displayId + 1, session.monitorOf(FOOT)?.displayId)

        monitors.unplug()
        screen.refusals = Int.MAX_VALUE
        plugInAgain()
        repeat(MonitorDock.TRIES) { askAgain() }
        assertEquals(0, screen.complaints)
    }

    @Test
    fun aPoppedOutWindowMovesIntoTheShellToDock() {
        val activity = activity(FOOT)
        val docked = dock(FOOT)
        assertTrue(activity.dismissed)
        assertFalse(docked.dismissed)
        assertNotEquals(0, docking(FOOT))
        assertEquals("i-1/$FOOT", next(picked).id)
    }

    @Test
    fun aDockedWindowThatPopsOutLeavesTheMonitor() {
        val docked = dock(FOOT)
        activity(FOOT)
        assertTrue(docked.dismissed)
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun aDockedWindowHearsOfItsClient() {
        settle { json(JSONObject().put("type", "cursor").put("window", FOOT).put("name", "text")) }
        val docked = dock(FOOT)
        assertEquals("text", docked.cursor)
        settle { json(JSONObject().put("type", "toplevel-request").put("id", FOOT).put("request", "fullscreen")) }
        assertEquals(listOf(true), docked.fullscreen)
        assertTrue(session.fullscreen(FOOT))
    }

    /** The compositor tells of a cursor only as it changes. */
    @Test
    fun aWindowKeepsItsCursorWhereverItGoes() {
        dock(FOOT)
        settle { json(JSONObject().put("type", "cursor").put("window", FOOT).put("name", "text")) }
        session.showOnPhone(FOOT)
        val page = Host(FOOT)
        assertTrue(session.bindPage(page, FOOT, "i-1"))
        idle()
        assertEquals("text", page.cursor)
        val activity = activity(FOOT)
        idle()
        assertEquals("text", activity.cursor)
    }

    @Test
    fun aGuestsActivationTakesNoKeysFromTheMonitor() {
        dock(FOOT).focused = true
        activate(TERM)
        assertEquals("i-1/$TERM", next(pickedByGuest).id)
        assertEquals(0, tasks.mainScreens)
        dock(FOOT).focused = false
        activate(TERM)
        assertEquals(1, tasks.mainScreens)
    }

    @Test
    fun aDockingsPageIsItsTrackpad() {
        dock(FOOT)
        val host = object : PageHost {
            override fun drawn() {}
            override fun fullscreen(on: Boolean) {}
        }
        assertTrue(session.pageView(ContextWrapper(null), host, session.windows.value.inApp.first { it.id == FOOT }) is FakePad)
    }
}
