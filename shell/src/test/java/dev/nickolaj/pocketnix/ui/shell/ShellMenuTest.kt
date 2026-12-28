package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellMenuTest {
    private fun entry(id: String, appWide: Boolean = false) = MenuEntry(id, id, appWide = appWide) {}

    private val app = listOf(entry("console"), entry("guests"), entry("settings", appWide = true))

    private fun menu(vararg page: String) = shellMenu(page.map(::entry), app, "phone · Stopped")

    @Test
    fun thePagesEntriesComeFirstAndTheGuestsAreBehindOneRow() {
        val menu = menu("Size", "Close")
        assertEquals(listOf("Size", "Close", "phone · Stopped", "settings"), menu.map { it.label })
        assertEquals(listOf("console", "guests"), menu[2].children.map { it.label })
        assertEquals(listOf("phone · Stopped"), menu.filter { it.divided }.map { it.label })
    }

    @Test
    fun withoutAPageItIsTheGuestAndSettingsWithNoLine() {
        assertEquals(listOf("phone · Stopped" to false, "settings" to false), menu().map { it.label to it.divided })
    }

    @Test
    fun withoutAHostItHasNoRowForOne() {
        val menu = shellMenu(listOf(entry("Close")), app, guest = null)
        assertEquals(listOf("Close" to false, "settings" to true), menu.map { it.label to it.divided })
    }

    @Test
    fun whatTheBarsSwipesDoComesOverThePagesOwn() {
        val menu = shellMenu(listOf(entry("Size"), entry("Close")), app, "phone", bar = listOf(entry("Overview")))
        assertEquals(listOf("Overview", "Size", "Close", "phone", "settings"), menu.map { it.label })
        assertEquals(listOf("Size", "phone"), menu.filter { it.divided }.map { it.label })
    }

    @Test
    fun theRowHasTheStateInAWordOrTwo() {
        fun row(phase: VmPhase) = guestRow("This phone", GuestStatus(phase, boots = true))
        assertEquals("This phone · Stopped", row(VmPhase.Stopped))
        assertEquals("This phone · Booting", row(VmPhase.Booting))
        assertEquals("This phone · Running", row(VmPhase.Running("nixos")))
        assertEquals("This phone · Refused", row(VmPhase.Refused("a reason of any length")))
        assertEquals("desk · Connected", guestRow("desk", GuestStatus(VmPhase.Running("nixos"), boots = false)))
    }
}
