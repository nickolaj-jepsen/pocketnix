package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.service.HostStop
import dev.nickolaj.pocketnix.service.NoticeHost
import dev.nickolaj.pocketnix.service.VmHostService
import dev.nickolaj.pocketnix.service.VmNotice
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
    private val rig = VmRig(files, AgentDialer { throw IOException("no agent") }, immediate = true, hosted = listOf(avf.hosted))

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

    private val watched = NoticeHost("desk", "Desk", GuestStatus(VmPhase.Stopped, boots = false), watched = "Disconnected · notifications on")

    @Test
    fun aWatchKeepsTheServiceWithEverythingStopped() {
        val alone = vmNotice(emptyList(), GuestRecord.LOCAL_ID, "Pixel", watched = listOf(watched))
        assertFalse(alone.off)
        assertEquals("nothing to stop", emptyList<HostStop>(), alone.stops)
        assertEquals("Desk · Disconnected · notifications on", alone.text)
        assertTrue(alone.title, "Desk" in alone.title)
    }

    @Test
    fun aWatchedMachineHasALineBesideTheVm() {
        val pixel = NoticeHost(GuestRecord.LOCAL_ID, "Pixel", GuestStatus(VmPhase.Running("box"), boots = true))
        val up = vmNotice(listOf(pixel), GuestRecord.LOCAL_ID, "Pixel", watched = listOf(watched, watched.copy(id = "server", name = "Server")))
        assertEquals("VM running", up.title)
        assertEquals(listOf("Pixel · Running", "Desk · Disconnected · notifications on", "Server · Disconnected · notifications on"), up.text.lines())
    }

    @Test
    fun theServiceStartsForAWatchAndEndsWithIt() {
        val id = watch()
        rig.await("the service") { rig.keepers.toList() == listOf(VmService::class.java) }
        assertFalse("not before its notice says so", rig.vm.notice.value.off)
        assertTrue(rig.vm.notice.value.text, "Desk · Disconnected" in rig.vm.notice.value.text)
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
        val notices = CopyOnWriteArrayList<VmNotice>()
        val seen = CoroutineScope(Dispatchers.Unconfined).launch { rig.vm.notice.collect { notices += it } }
        rig.onMain { rig.vm.stop() }
        rig.await("the watch") { rig.vm.watches.states.value[id] == WatchState.Up }
        seen.cancel()
        assertFalse("$notices", notices.any { it.off })
        assertTrue("it's about the machine all along, once: $notices", notices.all { it.title.split("Desk").size == 2 })
    }

    @Test
    fun aRefusedServiceIsAskedForAgain() {
        rig.refused += VmService::class.java
        watch()
        rig.await("the refusal") { rig.vm.serviceRefused.value }
        rig.refused.clear()
        rig.onMain { rig.vm.retryService(notifies = true) }
        assertEquals(listOf(VmService::class.java), rig.keepers.toList())
        assertFalse(rig.vm.serviceRefused.value)
    }

    /** Android dropped its notification, and shows none until the service posts it anew. */
    @Test
    fun theServiceStartsAgainOnceNotificationsAreAllowed() {
        watch()
        rig.await("the service") { rig.keepers.size == 1 }
        rig.onMain { rig.vm.retryService(notifies = false) }
        assertEquals("while they're off", 1, rig.keepers.size)
        rig.onMain { rig.vm.retryService(notifies = true) }
        assertEquals("allowed since", 2, rig.keepers.size)
        rig.onMain { rig.vm.retryService(notifies = true) }
        assertEquals("a notification swiped away stays away", 2, rig.keepers.size)
    }

    /** The app started behind the screen, as at boot, so nothing here saw the notifications off. */
    @Test
    fun theServiceStartsAgainAsTheAppFirstComesToTheFront() {
        watch()
        rig.await("the service") { rig.keepers.size == 1 }
        rig.onMain { rig.vm.retryService(notifies = true) }
        assertEquals(2, rig.keepers.size)
    }
}
