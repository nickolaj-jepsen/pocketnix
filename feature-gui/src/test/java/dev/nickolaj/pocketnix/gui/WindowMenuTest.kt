package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.coreui.MenuAction
import org.junit.Assert.assertEquals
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
        val labels = labels(windowMenu(gui, 1, listOf(MenuAction(SHOW_ON_MONITOR))))
        assertTrue(labels.any { it.startsWith("Size: ") })
        assertTrue(labels.any { it.startsWith("Input: ") })
        assertEquals(listOf("Reset to config", "Show on monitor", "Close"), labels.takeLast(3))
    }

    @Test
    fun aDockedWindowsMenuHasNoPhoneSettings() {
        assertEquals(listOf("Show on phone", "Close"), labels(windowMenu(gui, 1, listOf(MenuAction(SHOW_ON_PHONE)), onMonitor = true)))
    }
}
