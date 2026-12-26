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

    private fun labels(menu: List<MenuAction>) = menu.map { it.label }

    @Test
    fun aWindowsMenuOnThePhoneHasItsSettings() {
        val menu = windowMenu(gui, 1, listOf(MenuAction(SHOW_ON_MONITOR)))
        val labels = labels(menu)
        assertTrue(labels.any { it.startsWith("Size: ") })
        assertTrue(labels.any { it.startsWith("Input: ") })
        assertEquals(listOf("Reset to config", "Show on monitor", "Close"), labels.takeLast(3))
        val sizes = menu.first { it.label.startsWith("Size: ") }.children
        assertEquals(listOf(SizePreset.DESKTOP.label), sizes.filter { it.checked }.map { it.label })
    }

    @Test
    fun aStripWindowsMenuLeavesTheKeyboardToTheBar() {
        val labels = labels(stripWindowMenu(gui, 1, newWindow = {}) {})
        assertEquals("New window", labels.first())
        assertEquals(listOf("Full screen", "Close"), labels.takeLast(2))
        assertFalse("Keyboard" in labels)
    }

    @Test
    fun aStripWindowThatCanLeaveSaysWhereTo() {
        val leaving = object : GuiBackend by gui {
            override val canMoveOut = true
            override val canShowOnMonitor = true
        }
        val labels = labels(stripWindowMenu(leaving, 1, newWindow = null) {})
        assertEquals(listOf("Full screen", "Pop out", "Show on monitor", "Close"), labels.takeLast(4))
        assertFalse("New window" in labels)
    }

    @Test
    fun aFullScreenWindowsMenuLeavesIt() {
        stripWindowMenu(gui, 1, newWindow = null) {}.first { it.label == "Full screen" }.run()
        assertTrue(gui.fullscreen(1))
        assertTrue("Leave full screen" in labels(stripWindowMenu(gui, 1, newWindow = null) {}))
    }

    @Test
    fun aDockedWindowsMenuIsTheMonitors() {
        val docked = object : GuiBackend by gui {
            override val canMoveOut = true
            override val canShowOnMonitor = true
            override var monitorBars = false
            override fun onMonitor(id: Int) = true
        }
        fun menu() = stripWindowMenu(docked, 1, newWindow = {}) {}
        assertEquals(listOf("New window", "Full screen", "Show Android's bars", "Show on phone", "Close"), labels(menu()))
        menu().first { it.label == "Show Android's bars" }.run()
        assertEquals(listOf("New window", "Full screen", "Hide Android's bars", "Show on phone", "Close"), labels(menu()))
        menu().first { it.label == "Full screen" }.run()
        assertEquals("they're hidden then", listOf("New window", "Leave full screen", "Show on phone", "Close"), labels(menu()))
    }
}
