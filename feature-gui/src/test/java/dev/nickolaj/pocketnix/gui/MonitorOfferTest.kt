package dev.nickolaj.pocketnix.gui

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** When the page in front has the banner that offers a monitor, and what its buttons do. */
class MonitorOfferTest : SessionRig() {
    private val scope = CoroutineScope(main.asCoroutineDispatcher())
    private val backends = GuiBackends(session, FakeVideo(), scope)
    private val ui = GuiUi(backends, ContextWrapper(null), ControlChannel(scope, "test"), scope)
    private val foot = WindowKey("local", WindowKind.WINDOW, "i-1/$FOOT")
    private val term = WindowKey("local", WindowKind.WINDOW, "i-1/$TERM")

    @Before
    fun connected() {
        connect { toplevel(FOOT, "foot").toplevel(TERM, "term") }
        front(foot)
    }

    private fun front(key: WindowKey?) {
        backends.front.value = key
        idle()
    }

    private fun plugIn(m: Monitor = WIDE) {
        monitors.plugIn(m)
        idle()
    }

    private fun unplug() {
        monitors.unplug()
        idle()
    }

    private fun offer(): Banner? = ui.banners.value.also { b -> assertEquals(listOf(BANNER_MONITOR).take(b.size), b.map { it.id }) }.firstOrNull()

    private fun press(label: String) {
        val action = checkNotNull(offer()).actions.single { it.label == label }
        main.submit(action.run).get(TIMEOUT_S, TimeUnit.SECONDS)
        idle()
    }

    @Test
    fun aMonitorIsOfferedToAWindowInFront() {
        assertNull("no monitor", offer())
        plugIn()
        assertNotNull(offer())
        front(null)
        assertNull("the launcher", offer())
        front(WindowKey("local", WindowKind.TERMINAL, "1"))
        assertNull("a terminal can't go there", offer())
        front(term)
        assertNotNull(offer())
        screen.shellOn.value = WIDE.displayId
        idle()
        assertNull("it's there already, with the shell", offer())
        screen.shellOn.value = 0
        idle()
        assertNotNull(offer())
        unplug()
        assertNull(offer())
    }

    @Test
    fun theOfferTakesTheWindowInFront() {
        plugIn()
        front(term)
        press("Show")
        assertEquals(WIDE, session.monitorOf(TERM))
        assertNull(offer())
        front(foot)
        assertNull("the monitor has a window", offer())
    }

    @Test
    fun theOfferNamesItsWindow() {
        settle { toplevel(TERM, "a".repeat(500)) }
        plugIn()
        assertTrue("foot" in checkNotNull(offer()).text)
        front(term)
        assertTrue("a title can be any length", checkNotNull(offer()).text.length < 100)
    }

    @Test
    fun notNowHoldsUntilTheNextPlugIn() {
        plugIn()
        press("Not now")
        assertNull(offer())
        front(term)
        assertNull("nor for another window", offer())
        monitors.added(WIDE.displayId + 7)
        idle()
        assertNull("nor for another display", offer())
        unplug()
        plugIn()
        assertNotNull(offer())
    }

    @Test
    fun aWindowTakenBackToThePhoneIsNotOfferedTheMonitor() {
        plugIn()
        press("Show")
        session.showOnPhone(FOOT)
        idle()
        assertNull(offer())
    }

    @Test
    fun aMonitorWhoseWindowClosedIsOfferedToTheNext() {
        plugIn()
        press("Show")
        settle { json(JSONObject().put("type", "toplevel-removed").put("id", FOOT)) }
        front(term)
        assertNotNull(offer())
    }

    @Test
    fun aWindowOnItsWayToTheMonitorIsNotOfferedIt() {
        plugIn()
        screen.refusals = Int.MAX_VALUE
        press("Show")
        assertNull(offer())
        repeat(MonitorDock.TRIES) { retries.advance(1_000) }
        idle()
        assertNotNull("it can be tried again", offer())
    }

    /** A flicker of the offer would be read out, and be under a finger that means the page. */
    @Test
    fun aMonitorThatGetsItsWindowAgainIsNotOffered() {
        plugIn()
        press("Show")
        unplug()
        screen.refusals = 1
        plugIn()
        assertNull(offer())
        retries.advance(1_000)
        idle()
        assertNotNull(session.monitorOf(FOOT))
        assertNull(offer())
    }
}
