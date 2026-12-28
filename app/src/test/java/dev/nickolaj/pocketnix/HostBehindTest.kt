package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import java.io.File
import java.nio.file.Files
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
}
