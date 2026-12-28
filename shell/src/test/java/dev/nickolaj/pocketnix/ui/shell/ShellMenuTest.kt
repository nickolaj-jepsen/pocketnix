package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.coreui.MenuAction
import org.junit.Assert.assertEquals
import org.junit.Test

class ShellMenuTest {
    private fun entry(id: String, appWide: Boolean = false) = MenuEntry(id, id, appWide = appWide) {}

    private val app = listOf(entry("console"), entry("reboot"), entry("hosts", appWide = true), entry("settings", appWide = true))

    private val phone = MenuAction("phone", leaves = true)

    private fun menu(vararg page: String) = shellMenu(page.map(::entry), app, phone)

    /** The host's own entries are on its page, which a row leads to. */
    @Test
    fun thePagesEntriesComeFirstAndTheHostIsOneRow() {
        val menu = menu("Size", "Close")
        assertEquals(listOf("Size", "Close", "phone", "hosts", "settings"), menu.map { it.label })
        assertEquals(listOf("phone"), menu.filter { it.divided }.map { it.label })
        assertEquals("the one with an arrow", listOf("phone"), menu.filter { it.leaves }.map { it.label })
    }

    @Test
    fun withoutAPageItIsTheHostAndTheAppsOwnWithNoLine() {
        assertEquals(listOf("phone" to false, "hosts" to false, "settings" to false), menu().map { it.label to it.divided })
    }

    @Test
    fun withoutAHostItHasNoRowForOne() {
        val menu = shellMenu(listOf(entry("Close")), app, host = null)
        assertEquals(listOf("Close" to false, "hosts" to true, "settings" to false), menu.map { it.label to it.divided })
    }

    @Test
    fun whatTheBarsSwipesDoComesOverThePagesOwn() {
        val menu = shellMenu(listOf(entry("Size"), entry("Close")), app, phone, bar = listOf(entry("Overview")))
        assertEquals(listOf("Overview", "Size", "Close", "phone", "hosts", "settings"), menu.map { it.label })
        assertEquals(listOf("Size", "phone"), menu.filter { it.divided }.map { it.label })
    }

    @Test
    fun anEntryUnderALineIsStillItself() {
        val zoom = MenuEntry("zoom", "Zoom", checked = true) {}
        assertEquals(listOf(true), shellMenu(listOf(zoom), app, phone, bar = listOf(entry("Overview"))).filter { it.checked }.map { it.divided })
    }

    @Test
    fun whatIsForScriptsAloneIsNotDrawn() {
        val all = app + entry("reopen", appWide = true).copy(scripted = true)
        assertEquals(listOf("phone", "hosts", "settings"), shellMenu(emptyList(), all, phone).map { it.label })
    }

    /** Where the row takes two lines, it breaks at a plain space. */
    @Test
    fun theHostsRowKeepsItsStateInOnePiece() {
        val row = hostEntry("Phone VM", GuestStatus(VmPhase.AgentLate, boots = true)) {}.label
        assertEquals(listOf("Phone", "VM", "·\u00A0Not\u00A0answering"), row.split(' '))
    }

    @Test
    fun theHostsRowHasItsStateInAWordOrTwo() {
        fun row(phase: VmPhase) = hostEntry("Phone VM", GuestStatus(phase, boots = true)) {}.label
        assertEquals("Phone VM ·\u00A0Stopped", row(VmPhase.Stopped))
        assertEquals("Phone VM ·\u00A0Booting", row(VmPhase.Booting))
        assertEquals("Phone VM ·\u00A0Running", row(VmPhase.Running("nixos")))
        assertEquals("Phone VM ·\u00A0Refused", row(VmPhase.Refused("a reason of any length")))
        assertEquals("desk ·\u00A0Connected", hostEntry("desk", GuestStatus(VmPhase.Running("nixos"), boots = false)) {}.label)
    }
}
