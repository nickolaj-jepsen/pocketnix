package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.coreui.MenuAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowMenuTest {
    private object ChangedSize : OverrideStore {
        override fun load() = mapOf("" to AppOverride(size = SizePreset.DESKTOP))
        override fun save(app: String, o: AppOverride?) {}
    }

    private val gui = object : GuiBackend by FakeVideo() {
        override val appSettings = AppSettings(ChangedSize)
    }

    private object Unchanged : OverrideStore {
        override fun load() = emptyMap<String, AppOverride>()
        override fun save(app: String, o: AppOverride?) {}
    }

    private fun labels(menu: List<MenuAction>) = menu.map { it.label }

    private fun checked(menu: List<MenuAction>) = labels(menu.filter { it.checked })

    private fun page(label: String, of: GuiBackend) = windowMenu(of, 1, newWindow = null).first { it.label.startsWith(label) }.children

    private val leaving = object : GuiBackend by gui {
        override val canMoveOut = true
        override val canShowOnMonitor = true
    }

    @Test
    fun aPageAndAPoppedOutWindowHaveTheSameEntriesInTheSameOrder() {
        val own = listOf("New window", "Full screen", "Size: Desktop", "Input: Pointer", "Reset size and input")
        assertEquals(own + listOf("Pop out", "Show on monitor", "Close"), labels(windowMenu(leaving, 1, newWindow = {})))
        assertEquals(own + listOf("Move back to pocketnix", "Show on monitor", "Close"), labels(windowMenu(leaving, 1, newWindow = {}, moveBack = {})))
    }

    @Test
    fun whatCantBeDoneIsLeftOut() {
        val unchanged = object : GuiBackend by gui {
            override val appSettings = AppSettings(Unchanged)
        }
        assertEquals(listOf("Full screen", "Size: Phone", "Input: Pointer", "Close"), labels(windowMenu(unchanged, 1, newWindow = null)))
    }

    @Test
    fun theSizeInForceIsMarked() {
        assertEquals(listOf("Desktop"), checked(page("Size: ", gui)))
    }

    @Test
    fun anAppWithoutTouchShowsThePointerItGets() {
        val modes = page("Input: ", gui)
        assertEquals(listOf("Pointer"), checked(modes))
        assertEquals("the others can be picked", listOf("Pointer", "Trackpad"), labels(modes.filter { it.enabled }))
    }

    @Test
    fun anAppWithTouchHasEveryMode() {
        val touch = object : GuiBackend by gui {
            override fun hasTouch(id: Int) = true
        }
        val modes = page("Input: ", touch)
        assertEquals(listOf("Touch"), checked(modes))
        assertEquals(listOf("Touch", "Pointer", "Trackpad"), labels(modes.filter { it.enabled }))
    }

    @Test
    fun aFullScreenWindowsMenuLeavesIt() {
        windowMenu(gui, 1, newWindow = null).first { it.label == "Full screen" }.run()
        assertTrue(gui.fullscreen(1))
        windowMenu(gui, 1, newWindow = null).first { it.label == "Exit full screen" }.run()
        assertFalse(gui.fullscreen(1))
    }

    @Test
    fun aDockedWindowsMenuIsTheMonitors() {
        val docked = object : GuiBackend by leaving {
            override var monitorBars = false
            override fun onMonitor(id: Int) = true
        }
        fun menu() = windowMenu(docked, 1, newWindow = {})
        assertEquals(listOf("New window", "Full screen", "Show Android's bars", "Show on phone", "Close"), labels(menu()))
        menu().first { it.label == "Show Android's bars" }.run()
        assertEquals(listOf("New window", "Full screen", "Hide Android's bars", "Show on phone", "Close"), labels(menu()))
        menu().first { it.label == "Full screen" }.run()
        assertEquals("they're hidden then", listOf("New window", "Exit full screen", "Show on phone", "Close"), labels(menu()))
    }
}
