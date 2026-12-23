package dev.nickolaj.pocketnix.gui

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test

/** What the shell's strip hears of the guest's windows. */
class WindowListTest : SessionRig() {
    private val video = FakeVideo()
    private val scope = CoroutineScope(main.asCoroutineDispatcher())
    private val backends = GuiBackends(session, video, scope)
    private val ui = GuiUi(backends, ContextWrapper(null), ControlChannel(scope, "test"), scope, MutableStateFlow(0)) {}
    private val desktop = WindowTab(Video.WINDOW, "desktop", "Desktop", host = "local", kind = WindowKind.DESKTOP)

    private fun list() = ui.windows.value
    private fun ids() = list().entries.map { it.key.id }
    private fun awaitIds(vararg ids: String) = awaitTrue("the windows ${ids.toList()}") { ids() == ids.toList() }

    @Before
    fun shellOn() {
        session.shell = true
    }

    @Test
    fun aWindowIsKnownByItsCompositorAndId() {
        connect { toplevel(FOOT, "vim", app = "foot") }
        awaitIds("i-1/4")
        val foot = list().entries.first()
        assertEquals(WindowKey("local", WindowKind.WINDOW, "i-1/4"), foot.key)
        assertEquals(listOf("i-1/4", "foot", "vim"), listOf(foot.saved, foot.app, foot.title))
        assertEquals(setOf(WindowKind.WINDOW, WindowKind.DESKTOP), list().kinds)
    }

    @Test
    fun anOriginSaysWhatOpenedTheWindow() {
        connect { toplevel(FOOT, "foot") }
        settle { toplevel(TERM, "term", tab = "aaaa").toplevel(WAITING, "app", launch = "l-1") }
        awaitIds("i-1/4", "i-1/5", "i-1/6")
        assertEquals(listOf(Origin.Restored, Origin.Guest("aaaa", ""), Origin.Guest("", "l-1")), list().entries.map { it.origin })
    }

    @Test
    fun aWindowInItsOwnTaskIsAway() {
        connect { toplevel(FOOT, "foot").toplevel(TERM, "term") }
        session.move(FOOT, "")
        awaitIds("i-1/5")
        assertEquals(setOf("i-1/4"), list().away)
    }

    @Test
    fun aDroppedLinkKeepsItsWindowsListed() {
        connect { toplevel(FOOT, "foot") }
        awaitTrue("the whole list") { list().complete }
        conn.output.close()
        awaitTrue("the drop") { !list().complete }
        assertEquals(listOf("i-1/4"), ids())
    }

    @Test
    fun theDesktopIsOneWindowTheUserOpened() {
        backends.activate(GuiBackends.VIDEO)
        video.tabWindows.value = listOf(desktop)
        awaitIds("desktop")
        val d = list().entries.single()
        assertEquals(WindowKey("local", WindowKind.DESKTOP, "desktop") to Origin.User, d.key to d.origin)
        assertEquals("its place goes with it", "", d.saved)
        assertFalse(list().complete)
    }

    @Test
    fun anotherGuestsDesktopIsLeftOut() {
        connect { toplevel(FOOT, "foot") }
        video.tabWindows.value = listOf(desktop.copy(host = "desk"))
        settle { toplevel(TERM, "term") }
        awaitIds("i-1/4", "i-1/5")
    }

    @Test
    fun aNewTitleKeepsTheWindowsPage() {
        connect { toplevel(FOOT, "old") }
        awaitIds("i-1/4")
        val before = list().entries.single().page
        settle { toplevel(FOOT, "new") }
        awaitTrue("the title") { list().entries.single().title == "new" }
        assertSame(before, list().entries.single().page)
    }

    @Test
    fun theMenusNewWindowIsALaunchOfTheUsers() {
        connect { toplevel(FOOT, "foot", app = "foot") }
        list("foot")
        awaitIds("i-1/4")
        assertNull("not in the app list", ui.newWindowOf("gtk"))
        main.submit(checkNotNull(ui.newWindowOf("foot"))).get(TIMEOUT_S, TimeUnit.SECONDS)
        val id = launched.single()
        awaitTrue("the launch") { heard.any { it.optString("type") == "launch" && it.optString("id") == id } }
        settle { toplevel(TERM, "foot", app = "foot", launch = id) }
        awaitIds("i-1/4", "i-1/5")
        assertEquals(Origin.Guest("", id), list().entries.last().origin)
    }

    @Test
    fun theTerminalsWindowNumberAndTheStripsKeyMatch() {
        connect { toplevel(FOOT, "foot") }
        val key = WindowKey("local", WindowKind.WINDOW, "i-1/4")
        assertEquals(key, backends.keyOf(FOOT))
        assertEquals(FOOT, backends.windowOf(key))
        assertNull(backends.keyOf(TERM))
        assertEquals("another compositor's", 0, backends.windowOf(key.copy(id = "i-0/4")))
    }
}
