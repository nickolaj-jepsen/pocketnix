package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.gui.DesktopApps
import dev.nickolaj.pocketnix.gui.LaunchState
import dev.nickolaj.pocketnix.gui.cantStart
import dev.nickolaj.pocketnix.gui.noAppsYet
import dev.nickolaj.pocketnix.gui.splashStatus
import dev.nickolaj.pocketnix.service.tileSubtitle
import dev.nickolaj.pocketnix.ui.statusText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What each status surface says of a guest the phone boots and of one it only connects to, in every phase. */
class GuestStatusTest {
    /** The word every surface has for a phase, and what the longer texts have to say of it where the word isn't in them. */
    private class Row(val phase: VmPhase, val local: Says, val remote: Says)

    private class Says(val word: String, val splash: String, val reason: String = "")

    private val table = listOf(
        Row(VmPhase.Stopped, Says("Stopped", "VM is stopped"), Says("Disconnected", "Not connected to this machine")),
        Row(VmPhase.Starting, Says("Starting", "Starting the VM"), Says("Connecting", "Connecting")),
        Row(VmPhase.Booting, Says("Booting", "Starting the VM"), Says("Connecting", "Connecting")),
        Row(VmPhase.Lost, Says("Not answering", "console shows"), Says("Connecting", "Connecting")),
        Row(VmPhase.AgentLate, Says("Not answering", "console shows"), Says("Not answering", "isn't answering")),
        Row(VmPhase.Running("box"), Says("Running", "Foot"), Says("Connected", "Foot")),
        Row(VmPhase.Refused("too old"), Says("Refused", "too old", "too old"), Says("Refused", "too old", "too old")),
        Row(VmPhase.Stopping, Says("Stopping", "VM is stopping"), Says("Disconnecting", "Disconnecting")),
        Row(VmPhase.Failed("no route"), Says("Failed", "VM failed: no route", "no route"), Says("Failed", "no route", "no route"))
    )

    private fun surfaces(s: GuestStatus) = mapOf(
        "status line" to statusText(s, "phone"),
        "line" to s.line,
        "tile" to tileSubtitle(s),
        "splash" to splashStatus("Foot", "laptop", s, DesktopApps.ON, guiReady = true, LaunchState.Pending, guiOption = null).text
    )

    private fun check(phase: VmPhase, boots: Boolean, says: Says) {
        val status = GuestStatus(phase, boots)
        val where = "$phase, boots=$boots"
        assertEquals(where, says.word, status.short)
        assertEquals("tile in $where", says.word, tileSubtitle(status))
        val got = surfaces(status)
        for (surface in listOf("status line", "line")) {
            val text = got.getValue(surface)
            assertTrue("$surface in $where: $text", text.startsWith(says.word) && says.reason in text)
        }
        assertTrue("splash in $where: ${got["splash"]}", says.splash in got.getValue("splash"))
    }

    @Test
    fun theTableHasEveryPhase() {
        assertEquals(VmPhase::class.java.phases(), table.map { it.phase.javaClass.simpleName }.toSet())
    }

    // Every phase is declared inside VmPhase.
    private fun Class<*>.phases() = declaredClasses.filter { VmPhase::class.java.isAssignableFrom(it) }.map { it.simpleName }.toSet()

    @Test
    fun everySurfaceSaysItsPhase() {
        for (row in table) {
            check(row.phase, boots = true, row.local)
            check(row.phase, boots = false, row.remote)
        }
    }

    @Test
    fun theStatusLineNamesTheMachineThatRuns() {
        assertEquals("Running · box", statusText(GuestStatus(VmPhase.Running("box"), boots = true), "phone"))
        assertEquals("Connected · box", statusText(GuestStatus(VmPhase.Running("box"), boots = false), "phone"))
        assertEquals("Running", statusText(GuestStatus(VmPhase.Running(null), boots = true), "phone"))
    }

    @Test
    fun aVmWithoutADiskIsNotSetUp() {
        val status = GuestStatus(VmPhase.Stopped, boots = true, unset = true)
        for ((surface, text) in surfaces(status) - "splash" + ("tile" to tileSubtitle(status))) assertEquals(surface, "Not set up", text)
    }

    @Test
    fun aVmWhoseDiskIsOnItsWayIsBeingSetUp() {
        val status = GuestStatus(VmPhase.Stopped, boots = true, unset = true, settingUp = true)
        for ((surface, text) in surfaces(status) - "splash") assertEquals(surface, "Setting up", text)
        assertEquals("The VM is being set up.", status.long)
    }

    @Test
    fun oneWordHasOneColour() {
        val lights = table.flatMap { row -> listOf(true, false).map { GuestStatus(row.phase, it) } }.groupBy({ it.short }, { it.light })
        for ((word, colours) in lights) assertEquals(word, 1, colours.toSet().size)
    }

    @Test
    fun onlyAMachineHasAnAgentToItsOwner() {
        for (row in table) for ((surface, text) in surfaces(GuestStatus(row.phase, boots = true))) assertFalse("$surface in ${row.phase}: $text", "agent" in text)
    }

    @Test
    fun noSurfaceSpeaksOfAVmOrABootOnARemote() {
        val phonesOwn = Regex("\\bVM\\b|boot|console", RegexOption.IGNORE_CASE)
        for (row in table) {
            for ((surface, text) in surfaces(GuestStatus(row.phase, boots = false))) assertFalse("$surface in ${row.phase}: $text", phonesOwn.containsMatchIn(text))
        }
        val laptop = GuestRecord.Remote("laptop", "laptop", GuestRecord.Transport.SSH, "10.0.0.2", 22, "nick", "", null)
        for (text in listOf(noAppsYet(boots = false), cantStart(laptop).text)) assertFalse(text, phonesOwn.containsMatchIn(text))
    }
}
