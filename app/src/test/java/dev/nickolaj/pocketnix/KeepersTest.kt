package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.GuestJob
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.service.HostStop
import dev.nickolaj.pocketnix.service.VmHostService
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.vmproc.HostedVm
import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A guest's agent with something that mustn't sleep. */
private class AwakeAgent : Closeable {
    private val agent = FakeAgent { c ->
        if (c.hello.optString("stream") == Wire.STREAM_CONTROL) {
            c.send("""{"type":"wake","held":true,"holders":[{"who":"rsync","why":"backup"}]}""")
            while (true) {
                val req = c.readJson() ?: break
                c.send(JSONObject().put("type", req.optString("type")).put("id", req.optInt("id")))
            }
        }
    }
    val dialer get() = agent.dialer

    override fun close() = agent.close()
}

/**
 * Which foreground service keeps what's up. [VmService] ends on a notice that's off, so wherever it's needed the notice
 * mustn't be, or the service goes from under what needs it.
 */
class KeepersTest {
    private val root = Files.createTempDirectory("keepers").toFile()
    private val desk = RigAgent()
    private val avf = HostedVm("avf")
    private val rig = VmRig(root, AgentDialer { throw IOException("no agent") }, hosted = listOf(avf.hosted))

    @After
    fun tearDown() {
        rig.close()
        desk.close()
        root.deleteRecursively()
    }

    private fun awaitOff(off: Boolean) = rig.await("a notice that's off: $off") { rig.vm.notice.value.off == off }

    private fun startInItsOwn() {
        rig.onMain {
            setKnob(rig.vm.settings, rig.vm.knobs, "vmProcess", "true")
            rig.vm.start()
        }
        rig.await("the VM") { rig.vm.active.localState.value == VmState.Running }
    }

    private fun connect() {
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
        rig.await("the remote") { rig.vm.state.value == VmState.Running && rig.vm.engine.value.id != "avf" }
    }

    @Test
    fun aVmInTheAppsProcessIsThatOnesToKeep() {
        rig.onMain { rig.vm.start() }
        assertEquals(listOf(VmService::class.java), rig.keepers.toList())
        awaitOff(false)
        rig.onMain { rig.local.forceStop() }
        awaitOff(true)
    }

    @Test
    fun aVmInItsOwnProcessHasItsOwnService() {
        startInItsOwn()
        assertEquals(listOf(VmHostService::class.java), rig.keepers.toList())
        awaitOff(true)
        assertFalse(rig.vm.serviceRefused.value)
    }

    @Test
    fun aRemoteInFrontOfItIsTheAppsToKeep() {
        startInItsOwn()
        rig.keepers.clear()
        connect()
        assertEquals(setOf(VmHostService::class.java, VmService::class.java), rig.keepers.toSet())
        awaitOff(false)
        rig.await("the VM's own word of it") { avf.host.notice.value?.run { stop != null && title.startsWith("VM ") } == true }
        assertTrue("which this one leaves to it", rig.vm.notice.value.run { stops.none { it.id == GuestRecord.LOCAL_ID } && "VM" !in title })
        rig.onMain { rig.vm.stop() }
        awaitOff(true)
        assertEquals("the VM runs on", VmState.Running, avf.engine.state.value)
    }

    /** The VM is off meanwhile, so the service has only the work to stay for, and the VM's own one ends with it. */
    @Test
    fun workOnTheDiskOfAVmThatsOffIsTheAppsToKeep() {
        val free = CompletableDeferred<Unit>()
        rig.onMain {
            rig.vm.debugScope.launch {
                rig.vm.active.holdDisk(claim = false) {
                    free.await()
                    true
                }
            }
        }
        awaitOff(false)
        assertEquals(listOf(VmService::class.java), rig.keepers.toList())
        assertEquals(emptyList<HostStop>(), rig.vm.notice.value.stops)
        free.complete(Unit)
        awaitOff(true)
        assertFalse(rig.vm.active.diskHeld.value)
    }

    @Test
    fun aVmInItsOwnProcessIsHandedOverAndBack() {
        startInItsOwn()
        rig.keepers.clear()
        val offs = CopyOnWriteArrayList<Boolean>()
        val watch = rig.vm.debugScope.launch(Dispatchers.Unconfined) { rig.vm.notice.collect { offs += it.off } }
        val asked = CopyOnWriteArrayList<Class<*>>()
        rig.onMain {
            rig.vm.debugScope.launch {
                rig.vm.active.holdDisk(claim = false) {
                    asked += rig.keepers
                    rig.keepers.clear()
                    avf.engine.state.value == VmState.Stopped
                }
            }
        }
        rig.await("its restart") { offs.size > 1 && !rig.vm.active.diskHeld.value && rig.vm.active.localState.value == VmState.Running }
        awaitOff(true)
        watch.cancel()
        assertEquals("needed once, all along", listOf(true, false, true), offs.filterIndexed { i, off -> i == 0 || off != offs[i - 1] })
        assertTrue("the app's while it's off", VmService::class.java in asked)
        assertTrue("and its own again after", VmHostService::class.java in rig.keepers)
    }

    /** Each guest's wake lock is the service's that keeps it. */
    @Test
    fun onlyTheKeeperOfAGuestHoldsThePhoneAwakeForIt() {
        for (own in listOf(false, true)) {
            val files = Files.createTempDirectory("awake").toFile()
            val awake = AwakeAgent()
            val vm = HostedVm("avf", awake.dialer)
            VmRig(files, awake.dialer, hosted = listOf(vm.hosted)).use { r ->
                r.onMain {
                    setKnob(r.vm.settings, r.vm.knobs, "vmProcess", "$own")
                    r.vm.start()
                }
                r.await("the guest's inhibitor") { r.vm.wakeHolders.value != null }
                if (own) {
                    r.await("its own process to hold it") { vm.host.wake.value?.contains("backup") == true }
                    assertNull(r.onMain { r.vm.wakeHoldersHere.value })
                } else {
                    r.await("the app to hold it") { r.vm.wakeHoldersHere.value?.single()?.why == "backup" }
                }
            }
            awake.close()
            files.deleteRecursively()
        }
    }

    /** The app's service stays from before the VM's start until its end, whichever process has the VM, as it's what the job is left to. */
    @Test
    fun aJobIsTheAppsToKeepAllAlong() {
        rig.onMain {
            setKnob(rig.vm.settings, rig.vm.knobs, "vmProcess", "true")
            rig.vm.jobs.declared(listOf(GuestJob("backup", charging = false, unmetered = false, intervalMs = 86_400_000, limitMs = 3_600_000)))
        }
        val offs = CopyOnWriteArrayList<Boolean>()
        val watch = rig.vm.debugScope.launch(Dispatchers.Unconfined) { rig.vm.notice.collect { offs += it.off } }
        rig.onMain { rig.vm.jobs.fire(0) {} }
        rig.await("the VM") { avf.engine.state.value == VmState.Running }
        assertEquals("its own is the first", listOf(VmService::class.java, VmHostService::class.java), rig.keepers.distinct())
        rig.await("the job's word in its notice") { "backup" in rig.vm.notice.value.text }
        rig.await("the app to hold the phone awake for the job") { rig.vm.wakeHoldersHere.value?.singleOrNull()?.why == "job backup" }
        rig.onMain { avf.engine.forceStop() }
        awaitOff(true)
        watch.cancel()
        assertEquals("needed once, all along", listOf(true, false, true), offs.filterIndexed { i, off -> i == 0 || off != offs[i - 1] })
        rig.await("the job's wake lock to go") { rig.vm.wakeHoldersHere.value == null }
    }

    /** Then the app's service, and its binding, are all that keeps the VM's process. */
    @Test
    fun aRefusalOfItsServiceLeavesItToTheApps() {
        rig.refused += VmHostService::class.java
        startInItsOwn()
        assertEquals(listOf(VmService::class.java), rig.keepers.toList())
        awaitOff(false)
        assertTrue(rig.vm.serviceRefused.value)
        rig.onMain { rig.vm.serviceStarted() }
        assertTrue("the other one's word changes nothing", rig.vm.serviceRefused.value)

        rig.refused.clear()
        rig.onMain { rig.vm.retryService(notifies = true) }
        assertTrue(VmHostService::class.java in rig.keepers)
        assertFalse(rig.vm.serviceRefused.value)
        awaitOff(true)
    }
}
