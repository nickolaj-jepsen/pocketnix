package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellMenuTest {
    private fun entry(id: String, appWide: Boolean = false) = MenuEntry(id, id, appWide = appWide) {}

    private val app = listOf(entry("console"), entry("reboot"), entry("hosts", appWide = true), entry("settings", appWide = true))

    private fun menu(vararg page: String) = shellMenu(page.map(::entry), app, "phone · Stopped")

    @Test
    fun thePagesEntriesComeFirstAndTheHostsOwnAreBehindOneRow() {
        val menu = menu("Size", "Close")
        assertEquals(listOf("Size", "Close", "phone · Stopped", "hosts", "settings"), menu.map { it.label })
        assertEquals(listOf("console", "reboot"), menu[2].children.map { it.label })
        assertEquals(listOf("phone · Stopped"), menu.filter { it.divided }.map { it.label })
    }

    @Test
    fun withoutAPageItIsTheHostAndTheAppsOwnWithNoLine() {
        assertEquals(listOf("phone · Stopped" to false, "hosts" to false, "settings" to false), menu().map { it.label to it.divided })
    }

    @Test
    fun withoutAHostItHasNoRowForOne() {
        val menu = shellMenu(listOf(entry("Close")), app, guest = null)
        assertEquals(listOf("Close" to false, "hosts" to true, "settings" to false), menu.map { it.label to it.divided })
    }

    @Test
    fun whatTheBarsSwipesDoComesOverThePagesOwn() {
        val menu = shellMenu(listOf(entry("Size"), entry("Close")), app, "phone", bar = listOf(entry("Overview")))
        assertEquals(listOf("Overview", "Size", "Close", "phone", "hosts", "settings"), menu.map { it.label })
        assertEquals(listOf("Size", "phone"), menu.filter { it.divided }.map { it.label })
    }

    @Test
    fun anEntryUnderALineIsStillItself() {
        val zoom = MenuEntry("zoom", "Zoom", checked = true) {}
        assertEquals(listOf(true), shellMenu(listOf(zoom), app, "phone", bar = listOf(entry("Overview"))).filter { it.checked }.map { it.divided })
    }

    @Test
    fun whatIsForScriptsAloneIsNotDrawn() {
        val all = app + entry("reopen").copy(scripted = true)
        assertEquals(listOf("console", "guests"), shellMenu(emptyList(), all, "phone").first().children.map { it.label })
    }

    @Test
    fun theRowHasTheStateInAWordOrTwo() {
        fun row(phase: VmPhase) = guestRow("Phone VM", GuestStatus(phase, boots = true))
        assertEquals("Phone VM · Stopped", row(VmPhase.Stopped))
        assertEquals("Phone VM · Booting", row(VmPhase.Booting))
        assertEquals("Phone VM · Running", row(VmPhase.Running("nixos")))
        assertEquals("Phone VM · Refused", row(VmPhase.Refused("a reason of any length")))
        assertEquals("desk · Connected", guestRow("desk", GuestStatus(VmPhase.Running("nixos"), boots = false)))
    }
}
