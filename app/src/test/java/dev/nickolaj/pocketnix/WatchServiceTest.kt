package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.service.VmHostService
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.service.vmNotice
import dev.nickolaj.pocketnix.vmproc.HostedVm
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A watch needs the app's process, so [VmService] stays for it as for a guest that's up: see [KeepersTest]. */
class WatchServiceTest {
    private val files = Files.createTempDirectory("watch-service").toFile()
    private val machine = MachineAgent()
    private val avf = HostedVm("avf")
    private val rig = VmRig(files, AgentDialer { throw IOException("no agent") }, hosted = listOf(avf.hosted))
    private val pixel = GuestRecord.Local("Pixel", "avf")
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "", null)
    private val stopped = GuestStatus(VmPhase.Stopped, boots = true)

    @After
    fun tearDown() {
        rig.close()
        machine.close()
        files.deleteRecursively()
    }

    private fun watch(): String {
        val id = rig.onMain { rig.vm.active.add(GuestStore.tcpRecord("127.0.0.1", machine.port).copy(name = "Desk", watch = true)) }.id
        rig.onMain { rig.vm.watches.resume() }
        return id
    }

    private fun awaitOff(off: Boolean) = rig.await("a notice that's off: $off") { rig.vm.notice.value.off == off }

    @Test
    fun aWatchKeepsTheServiceWithEverythingStopped() {
        val alone = vmNotice(pixel, stopped, VmState.Stopped, "Pixel", watching = listOf("Desk"))
        assertFalse(alone.off)
        assertFalse("nothing of the active guest to stop", alone.stoppable)
        assertFalse(vmNotice(desk, GuestStatus(VmPhase.Stopped, boots = false), VmState.Stopped, "Pixel", watching = listOf("Laptop")).off)
        assertTrue("and only for a watch", vmNotice(pixel, stopped, VmState.Stopped, "Pixel", watching = emptyList()).off)
    }

    @Test
    fun theNoticeNamesWatchedMachines() {
        val up = vmNotice(pixel, GuestStatus(VmPhase.Running("box"), boots = true), VmState.Running, "Pixel", watching = listOf("Desk", "Server"))
        assertTrue(up.text, up.text.startsWith("Pixel: ") && up.text.endsWith(". Watching Desk, Server"))
        assertTrue("Stop is the VM's", up.stoppable)
    }

    /** The VM's own process has the notification about it, with its button. */
    @Test
    fun besideAVmThatKeepsItselfItSaysOnlyWhatItKeeps() {
        val running = GuestStatus(VmPhase.Running("box"), boots = true)
        val beside = vmNotice(pixel, running, VmState.Running, "Pixel", localKeepsItself = true, watching = listOf("Desk"))
        assertEquals("Watching Desk", beside.text)
        assertFalse(beside.off)
        assertFalse(beside.stoppable)
    }

    @Test
    fun theServiceStartsForAWatchAndEndsWithIt() {
        val id = watch()
        rig.await("the service") { rig.keepers.toList() == listOf(VmService::class.java) }
        assertFalse("not before its notice says so", rig.vm.notice.value.off)
        assertTrue(rig.vm.notice.value.text, rig.vm.notice.value.text.endsWith("Watching Desk"))
        rig.onMain { rig.vm.active.setWatch(id, false) }
        awaitOff(true)
    }

    @Test
    fun aWatchOutlivesTheGuestsStop() {
        watch()
        rig.await("the service") { rig.keepers.isNotEmpty() }
        rig.onMain {
            setKnob(rig.vm.settings, rig.vm.knobs, "vmProcess", "true")
            rig.vm.start()
        }
        rig.await("the VM") { rig.vm.active.localState.value == VmState.Running }
        assertTrue("the VM's own beside it", VmHostService::class.java in rig.keepers)
        assertFalse(rig.vm.notice.value.off)
        rig.onMain { rig.vm.active.local.forceStop() }
        rig.await("the VM's end") { !rig.vm.active.anyUp() }
        assertFalse("it's still needed", rig.vm.notice.value.off)
    }

    /** From the background Android would refuse a service that had to start again. */
    @Test
    fun theServiceStaysFromTheDisconnectToTheWatch() {
        val id = watch()
        rig.onMain { rig.vm.activate(id) }
        rig.await("the session") { rig.vm.watches.states.value.isEmpty() && rig.vm.state.value == VmState.Running }
        val off = CopyOnWriteArrayList<Boolean>()
        val seen = CoroutineScope(Dispatchers.Unconfined).launch { rig.vm.notice.collect { off += it.off } }
        rig.onMain { rig.vm.stop() }
        rig.await("the watch") { rig.vm.watches.states.value[id] == WatchState.Up }
        seen.cancel()
        assertFalse("$off", true in off)
    }

    @Test
    fun aRefusedServiceIsAskedForAgain() {
        rig.refused += VmService::class.java
        watch()
        rig.await("the refusal") { rig.vm.serviceRefused.value }
        rig.refused.clear()
        rig.onMain { rig.vm.retryService() }
        assertEquals(listOf(VmService::class.java), rig.keepers.toList())
        assertFalse(rig.vm.serviceRefused.value)
    }
}
