package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.MENU_CONSOLE
import dev.nickolaj.pocketnix.MENU_GUESTS
import dev.nickolaj.pocketnix.MENU_SETTINGS
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellMenuTest {
    private val ran = ArrayList<String>()

    private fun entry(id: String) = MenuEntry(id, id) { ran += id }

    private val app = listOf(entry(MENU_CONSOLE), entry(MENU_GUESTS), entry(MENU_SETTINGS))

    private fun menu(vararg page: String) = shellMenu(page.map(::entry), app, "phone · Stopped") { ran += "went" }

    @Test
    fun thePagesEntriesComeFirstAndTheGuestsAreBehindOneRow() {
        val menu = menu("Size", "Close")
        assertEquals(listOf("Size", "Close", "phone · Stopped", MENU_SETTINGS), menu.map { it.label })
        assertEquals(listOf(MENU_CONSOLE, MENU_GUESTS), menu[2].children.map { it.label })
        assertEquals(listOf("phone · Stopped"), menu.filter { it.divided }.map { it.label })
    }

    @Test
    fun withoutAPageItIsTheGuestAndSettingsWithNoLine() {
        assertEquals(listOf("phone · Stopped" to false, MENU_SETTINGS to false), menu().map { it.label to it.divided })
    }

    @Test
    fun onlyAnEntryThatGoesToAPageSaysSo() {
        val behind = menu().first().children
        behind.single { it.label == MENU_GUESTS }.run()
        assertEquals(listOf(MENU_GUESTS), ran)
        behind.single { it.label == MENU_CONSOLE }.run()
        assertEquals(listOf(MENU_GUESTS, MENU_CONSOLE, "went"), ran)
    }

    @Test
    fun theRowHasTheStateInAWordOrTwo() {
        fun row(phase: VmPhase) = guestRow("This phone", GuestStatus(phase, boots = true))
        assertEquals("This phone · Stopped", row(VmPhase.Stopped))
        assertEquals("This phone · Booting", row(VmPhase.Booting))
        assertEquals("This phone · Running", row(VmPhase.Running("nixos")))
        assertEquals("This phone · Refused", row(VmPhase.Refused("a reason of any length")))
    }
}
