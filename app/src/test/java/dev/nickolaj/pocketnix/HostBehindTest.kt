package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.managed.MENU_UPDATES
import dev.nickolaj.pocketnix.ui.KnobForm
import dev.nickolaj.pocketnix.ui.statusDetails
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is done to a host reaches that one, and not the one in front of it. */
class HostBehindTest {
    private val files = Files.createTempDirectory("host-behind").toFile()
    private val phone = RigAgent()
    private val desk = RigAgent()
    private val rig = VmRig(files, phone.dialer)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        desk.close()
        files.deleteRecursively()
    }

    /** The VM up, and the machine up in front of it. */
    private fun vmBehindDesk(): String {
        rig.boot()
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
        rig.awaitUp()
        return rig.vm.active.guest.value.id
    }

    private fun up(id: String) = rig.vm.sessionOf(id)!!.control.link.value is ControlChannel.Link.Up

    @Test
    fun aCheckpointOfTheVmLeavesTheMachineInFrontAlone() {
        File(files, "disk.img").writeText("a disk")
        val machine = vmBehindDesk()
        rig.onMain { rig.vm.checkpoints.take() }
        rig.await("the VM asked to go off") { Wire.TYPE_POWEROFF in phone.asked }
        rig.onMain { rig.local.state.value = VmState.Stopped }
        rig.await("the copy's end") { rig.vm.checkpoints.state.value.work == null }
        assertNull(rig.vm.checkpoints.state.value.failure)
        assertNotNull(rig.vm.checkpoints.state.value.taken)
        rig.await("the VM again") { up(GuestRecord.LOCAL_ID) }
        assertEquals(machine, rig.vm.active.guest.value.id)
        assertTrue(rig.onMain { up(machine) })
        assertFalse(Wire.TYPE_POWEROFF in desk.asked)
        assertEquals("no hard stop", 0, rig.local.forceStops)
    }

    @Test
    fun theBootMenuRestartsTheVmAndNotTheMachineInFront() {
        val machine = vmBehindDesk()
        val dials = desk.controlOpened.get()
        rig.onMain { rig.vm.restartWithBootMenu() }
        rig.await("the VM's hard stop") { rig.local.forceStops == 1 }
        rig.await("the VM again") { up(GuestRecord.LOCAL_ID) }
        assertTrue(rig.onMain { up(machine) })
        assertEquals("the machine's link is the one it had", dials, desk.controlOpened.get())
    }

    /** Its key is asked about over its page: unasked, that is only of the one in front. */
    @Test
    fun aMachineBehindIsTrustedAndConnectedFromItsPage() = SshFixture().use { machine ->
        VmRig(Files.createTempDirectory("host-behind-key").toFile(), phone.dialer, sshKeys = machine.keys).use { r ->
            r.boot()
            val id = r.onMain { r.vm.active.add(machine.record.copy(hostKey = null)) }.id
            r.onMain {
                r.vm.appUi.showHost(id)
                r.vm.appUi.startOrGo(id)
            }
            val s = r.vm.sessionOf(id)!!
            fun review() = runBlocking { r.vm.appUi.pageBannersOf(s).first() }.firstOrNull { it.id == BANNER_HOST_KEY }?.actions?.single()
            r.await("the refusal") { review() != null }
            r.onMain { review()!!.run() }
            r.await("the question") { r.vm.ui.dialogs.value.size == 2 }
            r.onMain { (r.vm.ui.dialogs.value.last().content as AppUi.Asked).yes() }
            r.await("the link") { s.control.link.value is ControlChannel.Link.Up }
            assertEquals(GuestRecord.LOCAL_ID, r.vm.active.guest.value.id)
        }
    }

    private fun sheets() = rig.vm.ui.dialogs.value.map { it.id }

    /** Taps the row or button [entry] of the page of host [id]. */
    private fun tap(id: String, entry: String) = rig.onMain {
        rig.vm.appUi.showHost(id)
        rig.vm.appUi.entriesOf(rig.vm.sessionOf(id)!!).first().single { it.id == entry }.run()
    }

    /** Answers the question on the screen, which names [host]. */
    private fun sayYes(host: String) {
        rig.await("the question") { rig.vm.ui.dialogs.value.lastOrNull()?.content is AppUi.Asked }
        rig.onMain {
            val asked = rig.vm.ui.dialogs.value.last()
            assertTrue(host in (asked.content as AppUi.Asked).about)
            asked.dismiss()
            (asked.content as AppUi.Asked).yes()
        }
    }

    @Test
    fun aRebootFromThePageOfTheVmReachesTheVmsAgent() {
        val machine = vmBehindDesk()
        tap(GuestRecord.LOCAL_ID, MENU_REBOOT)
        sayYes(rig.vm.guests.value.single { it.id == GuestRecord.LOCAL_ID }.name)
        rig.await("the reboot") { Wire.TYPE_REBOOT in phone.asked }
        assertFalse(Wire.TYPE_REBOOT in desk.asked)
        rig.await("the sheets gone") { sheets().isEmpty() }
        assertEquals("nobody asked to go there", machine, rig.vm.active.guest.value.id)
    }

    /** What its sheets are drawn with and act through: a sheet has no other way to an agent. */
    @Test
    fun theSheetsOfTheVmAskTheVmsAgent() {
        vmBehindDesk()
        val s = rig.vm.sessionOf(GuestRecord.LOCAL_ID)!!
        tap(GuestRecord.LOCAL_ID, MENU_UPDATES)
        rig.await("the sheet over the page") { sheets() == listOf(DIALOG_HOST, MENU_UPDATES) }
        rig.await("the VM's agent asked") {
            // Unheard until the feature is attached.
            s.scope.launch { s.parts.managed.storage() }
            Wire.TYPE_STORAGE in phone.asked
        }
        assertFalse(Wire.TYPE_STORAGE in desk.asked)
    }

    @Test
    fun theVmsSettingsAreTheVms() {
        val machine = vmBehindDesk()
        val its = rig.vm.sessionOf(machine)!!
        val before = its.settings.wakeLocks
        val s = rig.vm.sessionOf(GuestRecord.LOCAL_ID)!!
        val rows = rig.vm.settingsRows(s)
        KnobForm(s.settings).run {
            edit(rows.single { it.knob === KnobRegistry.memoryMb }, "3072")
            edit(rows.single { it.knob === KnobRegistry.wakeLocks }, !before)
            save(rows)
        }
        assertEquals(3072, rig.vm.active.forLocal.memoryMb)
        assertEquals(!before, rig.vm.active.forLocal.wakeLocks)
        assertEquals("the machine's own", before, its.settings.wakeLocks)
    }

    @Test
    fun theConsoleFromThePageGoesToTheVm() {
        vmBehindDesk()
        val s = rig.vm.sessionOf(GuestRecord.LOCAL_ID)!!
        // They need a notification manager, which the JVM has none of.
        s.parts.tabs.alerts = null
        tap(GuestRecord.LOCAL_ID, MENU_CONSOLE)
        rig.await("the VM's console") { rig.vm.strip.strip.value.focusedKey?.kind == WindowKind.CONSOLE }
        assertEquals(GuestRecord.LOCAL_ID, rig.vm.active.guest.value.id)
        rig.await("the sheets gone") { sheets().isEmpty() }
    }

    @Test
    fun theDetailsAreThoseOfTheHostBehind() {
        val machine = vmBehindDesk()
        val facts = rig.onMain { rig.vm.appUi.statusFacts(rig.vm.sessionOf(GuestRecord.LOCAL_ID)!!) }
        assertEquals(GuestRecord.LOCAL_ID, facts.guest.id)
        assertEquals(rig.vm.sessionOf(GuestRecord.LOCAL_ID)!!.control.link.value, facts.link)
        assertEquals(machine, rig.onMain { rig.vm.appUi.statusFacts(rig.vm.sessionOf(machine)!!) }.guest.id)
    }

    private fun machineBehindVm(): String {
        val machine = vmBehindDesk()
        rig.onMain { rig.vm.activate(GuestRecord.LOCAL_ID) }
        return machine
    }

    @Test
    fun aDisconnectFromThePageOfTheMachineLeavesTheVmInFrontUp() {
        val machine = vmBehindDesk()
        // The first one opens with the connection, and is what there is to ask about.
        rig.await("a terminal there") { rig.vm.stopQuestion(machine) != null }
        rig.onMain {
            rig.vm.activate(GuestRecord.LOCAL_ID)
            rig.vm.appUi.showHost(machine)
            rig.vm.appUi.askStop(machine)
        }
        sayYes(rig.vm.guests.value.single { it.id == machine }.name)
        rig.await("the machine off") { rig.vm.sessionOf(machine)!!.state.value == VmState.Stopped }
        assertTrue(rig.onMain { up(GuestRecord.LOCAL_ID) })
        assertFalse(Wire.TYPE_POWEROFF in phone.asked)
        assertFalse("a disconnect ends nothing there", Wire.TYPE_POWEROFF in desk.asked)
    }

    @Test
    fun aRemovalFromThePageOfTheMachineTakesThatOne() {
        val machine = machineBehindVm()
        val name = rig.vm.guests.value.single { it.id == machine }.name
        rig.onMain {
            rig.vm.appUi.showHost(machine)
            rig.vm.appUi.askRemove(rig.vm.sessionOf(machine)!!)
        }
        sayYes(name)
        rig.await("it gone") { rig.vm.guests.value.map { it.id } == listOf(GuestRecord.LOCAL_ID) }
        assertTrue(rig.onMain { up(GuestRecord.LOCAL_ID) })
    }

    /** The one in front goes after a switch, which must wait: the machine isn't what stands in the way. */
    @Test
    fun aRemovalThatHasToWaitIsntOneThatFailed() {
        val machine = vmBehindDesk()
        val copied = CompletableDeferred<Unit>()
        rig.onMain {
            rig.vm.localSession.scope.launch { rig.vm.active.holdDisk(claim = false) { copied.await().let { true } } }
            rig.vm.appUi.askRemove(rig.vm.sessionOf(machine)!!)
        }
        rig.await("the disk's work") { rig.vm.switchBlocked() != null }
        sayYes(rig.vm.guests.value.single { it.id == machine }.name)
        assertNull(rig.vm.active.removeFailed.value)
        assertEquals(machine, rig.vm.active.guest.value.id)
        copied.complete(Unit)
    }

    @Test
    fun aMachineIsWhereItWasConnectedToThoughItsAddressWasEditedSince() {
        val machine = vmBehindDesk()
        val s = rig.vm.sessionOf(machine)!!
        fun where() = rig.onMain { statusDetails(rig.vm.appUi.statusFacts(s)) }.toMap().getValue("Where")
        rig.onMain { rig.vm.active.edit((s.record.value as GuestRecord.Remote).copy(host = "new.lan")) }
        assertTrue(where(), "127.0.0.1:${desk.port}" in where())
        rig.onMain { rig.vm.stopGuest(machine) }
        rig.await("the disconnect") { s.state.value == VmState.Stopped }
        assertTrue(where(), "new.lan:${desk.port}" in where())
    }

    // --- Where a sheet leads ---

    @Test
    fun aPageOpenedFromASheetGoesBackToThat() {
        rig.onMain {
            rig.vm.appUi.showSettings()
            rig.vm.appUi.showHost()
        }
        rig.await("the page") { sheets() == listOf(MENU_SETTINGS, DIALOG_HOST) }
        rig.onMain { rig.vm.ui.dialogs.value.last().dismiss() }
        rig.await("the settings again") { sheets() == listOf(MENU_SETTINGS) }
    }

    @Test
    fun goingToAHostLeavesTheSheets() {
        val machine = vmBehindDesk()
        rig.onMain {
            rig.vm.appUi.showGuests()
            rig.vm.appUi.showHost(GuestRecord.LOCAL_ID)
            assertTrue(rig.vm.appUi.goTo(GuestRecord.LOCAL_ID))
        }
        assertEquals(GuestRecord.LOCAL_ID, rig.vm.active.guest.value.id)
        rig.await("the sheets gone") { sheets().isEmpty() }
        assertTrue(rig.onMain { up(machine) })
    }

    /** A machine that was never in front since the app started has no session yet. */
    @Test
    fun thePageOfAMachineConnectsNothing() {
        val machine = rig.onMain { rig.vm.active.add(GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "127.0.0.1", desk.port, "", "", null)) }
        rig.onMain { rig.vm.appUi.showHost(machine.id) }
        rig.await("the page") { sheets() == listOf(DIALOG_HOST) }
        assertEquals(VmState.Stopped, rig.vm.sessionOf(machine.id)!!.state.value)
        assertEquals(0, desk.controlOpened.get())
    }
}
