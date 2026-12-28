package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.ui.KnobForm
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.launch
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

    private fun sheets() = rig.vm.ui.dialogs.value.map { it.id }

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
    fun aRebootOfTheVmReachesTheVmsAgent() {
        val machine = vmBehindDesk()
        rig.onMain { rig.vm.reboot(GuestRecord.LOCAL_ID) }
        rig.await("the reboot") { Wire.TYPE_REBOOT in phone.asked }
        assertFalse(Wire.TYPE_REBOOT in desk.asked)
        assertEquals("nobody asked to go there", machine, rig.vm.active.guest.value.id)
    }

    /** What its sheets are drawn with and act through: a sheet has no other way to an agent. */
    @Test
    fun theSheetsOfTheVmAskTheVmsAgent() {
        vmBehindDesk()
        val s = rig.vm.sessionOf(GuestRecord.LOCAL_ID)!!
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
        val rows = KnobRegistry.rows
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
    fun theConsoleOfTheVmGoesToTheVm() {
        vmBehindDesk()
        val s = rig.vm.sessionOf(GuestRecord.LOCAL_ID)!!
        // They need a notification manager, which the JVM has none of.
        s.parts.tabs.alerts = null
        rig.onMain {
            rig.vm.appUi.showGuests()
            rig.vm.appUi.showConsole(GuestRecord.LOCAL_ID)
        }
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
    fun aDisconnectOfTheMachineLeavesTheVmInFrontUp() {
        val machine = machineBehindVm()
        rig.onMain { rig.vm.appUi.askStop(machine) }
        sayYes(rig.vm.guests.value.single { it.id == machine }.name)
        rig.await("the machine off") { rig.vm.sessionOf(machine)!!.state.value == VmState.Stopped }
        assertTrue(rig.onMain { up(GuestRecord.LOCAL_ID) })
        assertFalse(Wire.TYPE_POWEROFF in phone.asked)
        assertFalse("a disconnect ends nothing there", Wire.TYPE_POWEROFF in desk.asked)
    }
}
