package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.managed.ManagedPrefs
import dev.nickolaj.pocketnix.managed.Selections
import dev.nickolaj.pocketnix.service.VmService
import dev.nickolaj.pocketnix.vmproc.HostedEngine
import dev.nickolaj.pocketnix.vmproc.HostedVm
import dev.nickolaj.pocketnix.vmproc.parcel
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A checkpoint made, kept and discarded through the app's real [Vm], on real files. */
class CheckpointsTest {
    private val files = Files.createTempDirectory("checkpoints").toFile()
    private val disk = File(files, "disk.img").apply { writeText(OLD) }
    private val copy = File(files, "disk.checkpoint")
    private val note = File(files, "disk.checkpoint.json")
    private val fs = NioDiskFs()

    /** The VM in a process of its own, which goes on while the app's starts again. */
    private val avf = HostedVm("avf")

    /** The disk's holder in another process, as its lock says. */
    @Volatile private var holder: String? = null

    // No agent: a stop is a hard one, at once.
    private var rig = rig()

    private fun rig(prepare: (FakeContext) -> Unit = {}) = VmRig(files, AgentDialer { throw IOException("no agent") }, hosted = listOf(avf.hosted), diskHeldElsewhere = { holder }, diskFs = fs, prepare = prepare)

    private val checkpoints get() = rig.vm.checkpoints
    private val state get() = checkpoints.state.value
    private val choices get() = ManagedPrefs(rig.context) { GuestRecord.Local("test", "avf") }

    @After
    fun tearDown() {
        rig.close()
        files.deleteRecursively()
    }

    private fun running() = rig.local.state.value == VmState.Running

    private fun start() = rig.onMain { rig.vm.start() }

    private fun awaitIdle() = rig.await("the operation's end") { state.work == null }

    private fun take() {
        rig.onMain { checkpoints.take() }
        awaitIdle()
        assertNotNull(state.failure, state.taken)
    }

    private fun discard() {
        rig.onMain { checkpoints.discard() }
        awaitIdle()
    }

    /** The guest, and the app's choices for it, go on after a checkpoint of [ALICE]'s. */
    private fun takeThenChange() {
        choices.selections = ALICE
        take()
        disk.writeText(NEW)
        choices.selections = BOB
    }

    /** As Android starts the app again after its process died. */
    private fun nextProcess(prepare: (FakeContext) -> Unit = {}) {
        rig.close()
        rig = rig(prepare)
    }

    /** The service that keeps the process ends on a notice that's off, and may not be startable again. */
    @Test
    fun theNoticeIsNeverOffFromTheTapToTheRestart() {
        start()
        rig.await("the notice of a VM") { !rig.vm.notice.value.off }
        for (operation in listOf(checkpoints::take, checkpoints::discard)) {
            rig.keepers.clear()
            val notices = CopyOnWriteArrayList<Boolean>()
            val stops = rig.local.forceStops
            val watch = rig.vm.debugScope.launch(Dispatchers.Unconfined) { rig.vm.notice.collect { notices += it.off } }
            rig.onMain { operation() }
            awaitIdle()
            rig.await("the VM again") { running() && !rig.vm.notice.value.off && rig.vm.notice.value.stops.isNotEmpty() }
            watch.cancel()
            assertNull(state.failure)
            assertEquals("the VM was down for it", stops + 1, rig.local.forceStops)
            assertEquals(setOf(false), notices.toSet())
            assertTrue(VmService::class.java in rig.keepers)
        }
    }

    @Test
    fun aCheckpointGoesBackToTheOldDiskAndChoices() {
        takeThenChange()
        assertEquals("the disk is the guest's alone", OLD, copy.readText())
        discard()
        assertNull(state.failure)
        assertNull(state.taken)
        assertEquals(OLD, disk.readText())
        assertEquals(ALICE, choices.selections)
        assertEquals("the sheets and the launcher go by it before the next connect", ALICE, rig.vm.localSession.parts.managed.choices.value.selections)
        assertFalse("it was off", running())
    }

    /** A guest whose app wasn't asked to set anything up may be by the time it goes back. */
    @Test
    fun choicesMadeSinceAreForgotten() {
        take()
        choices.selections = BOB
        discard()
        assertNull(choices.selections)
    }

    @Test
    fun keepLeavesARunningVmAlone() {
        takeThenChange()
        start()
        val deleting = Held("rename") { checkpoints.keep() }
        assertEquals(Checkpoints.Work.Deleting, state.work)
        deleting.release()
        assertNull(state.taken)
        assertNull(state.failure)
        assertFalse(copy.exists())
        assertEquals(NEW, disk.readText())
        assertEquals(BOB, choices.selections)
        assertEquals(0, rig.local.forceStops)
        assertTrue(running())
    }

    /** [operation], held at its first [call] to the disk's files until [release]. */
    private inner class Held(call: String, operation: () -> Unit) {
        private val begun = CountDownLatch(1)
        private val go = CountDownLatch(1)

        init {
            fs.before = { made, _ ->
                if (made == call) {
                    begun.countDown()
                    go.await(10, TimeUnit.SECONDS)
                }
            }
            rig.onMain { operation() }
            assertTrue(begun.await(10, TimeUnit.SECONDS))
        }

        fun release() {
            fs.before = { _, _ -> }
            go.countDown()
            awaitIdle()
        }
    }

    @Test
    fun aCancelBringsTheVmBackWithoutAWord() {
        start()
        val copying = Held("write") { checkpoints.take() }
        assertFalse(running())
        assertTrue(state.work is Checkpoints.Work.Copying)
        rig.onMain { checkpoints.cancel() }
        copying.release()
        assertNull(state.failure)
        assertNull(state.taken)
        assertEquals(setOf("disk.img"), files.list()!!.filter { it.startsWith("disk.") && it != "disk.lock" }.toSet())
        assertTrue(running())
    }

    @Test
    fun aSecondTapIsIgnored() {
        val copying = Held("write") { checkpoints.take() }
        rig.onMain { checkpoints.discard() }
        rig.onMain { checkpoints.keep() }
        assertTrue(state.work is Checkpoints.Work.Copying)
        copying.release()
        assertNotNull(state.taken)
        assertNull(state.failure)
    }

    @Test
    fun aFailedCopySaysWhyAndBringsTheVmBack() {
        start()
        fs.before = { call, _ -> if (call == "write") throw IOException("the disk can't be read") }
        rig.onMain { checkpoints.take() }
        awaitIdle()
        assertEquals("the disk can't be read", state.failure)
        assertNull(state.taken)
        assertTrue(running())
        rig.onMain { checkpoints.dismissFailure() }
        assertNull(state.failure)
    }

    @Test
    fun noRoomIsSaidBeforeTheVmStops() {
        start()
        fs.space = 3L shl 30
        assertFalse(rig.onMain { checkpoints.room() }.enough)
        rig.onMain { checkpoints.take() }
        awaitIdle()
        assertNotNull(state.failure)
        assertEquals(0, rig.local.forceStops)
        assertTrue(running())
    }

    /** Nothing has happened yet, so the VM comes back to the disk it had. */
    @Test
    fun aDiscardThatCantBeginLeavesAllAsItWas() {
        takeThenChange()
        start()
        fs.before = { call, file -> if (call == "rename" && file == copy) throw IOException("no rename") }
        discard()
        assertEquals("no rename", state.failure)
        assertNotNull(state.taken)
        assertEquals(NEW, disk.readText())
        assertEquals(BOB, choices.selections)
        assertTrue(running())
    }

    /** The old disk with the newer choices would be rebuilt to those at the next connect. */
    @Test
    fun aDiscardWithoutItsChoicesKeepsTheVmOffUntilTheyreBack() {
        takeThenChange()
        start()
        rig.context.commitsFail = true
        discard()
        assertNotNull(state.failure)
        assertNull(state.taken)
        assertEquals("the disk is back", OLD, disk.readText())
        assertFalse("it was up, and isn't started", running())

        rig.onMain { checkpoints.dismissFailure() }
        start()
        assertFalse("nor by hand", running())
        assertNotNull("which says why", state.failure)
        assertFalse(rig.onMain { rig.vm.active.startLocal() })

        rig.context.commitsFail = false
        start()
        assertTrue(running())
        assertEquals(ALICE, choices.selections)
        assertFalse(note.exists())
        assertNull("nor does it say the VM is off still", state.failure)
    }

    /** The failure says it's off until it's started, which is then what finishes the discard. */
    @Test
    fun aDiscardThatFailedOnceWaitsForAStart() {
        takeThenChange()
        start()
        fs.before = { call, _ ->
            if (call == "syncDir") {
                fs.before = { _, _ -> }
                throw IOException("a passing fault")
            }
        }
        discard()
        assertNotNull(state.failure)
        assertNull(state.taken)
        assertFalse(running())

        start()
        assertTrue(running())
        assertEquals(OLD, disk.readText())
        assertEquals(ALICE, choices.selections)
    }

    /** Nor does the next process start it, whatever starts that. */
    @Test
    fun anUnfinishedDiscardKeepsTheVmOffInTheNextProcess() {
        takeThenChange()
        rig.context.commitsFail = true
        discard()
        nextProcess { it.commitsFail = true }
        assertNotNull("it says why from the start", state.failure)
        assertFalse(rig.onMain { rig.vm.active.startLocal() })
        start()
        assertFalse(running())
        rig.onMain { checkpoints.take() }
        awaitIdle()
        assertNull("no checkpoint of a disk without its choices", state.taken)

        rig.context.commitsFail = false
        start()
        assertTrue(running())
        assertEquals(ALICE, choices.selections)
    }

    @Test
    fun aDiscardCutShortIsFinishedBeforeAnythingStarts() {
        takeThenChange()
        Files.move(copy.toPath(), disk.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        nextProcess()
        assertEquals(ALICE, choices.selections)
        assertNull(state.failure)
        assertFalse(note.exists())
    }

    /** It would fail at every start, and the disk is a good one. */
    @Test
    fun choicesThatCantBeReadDontKeepTheDiskFromBooting() {
        for (unreadable in listOf("""{"selections": 5}""", """{}""", """{"selections": {"services": {}}, "rebuildPending": false, "packages": []}""")) {
            disk.writeText(OLD)
            takeThenChange()
            note.writeText(JSONObject(note.readText()).put("managed", JSONObject(unreadable)).toString())
            discard()
            assertNotNull("$unreadable: it says so", state.failure)
            assertEquals(OLD, disk.readText())
            assertNull("$unreadable: nothing to rebuild the guest to", choices.selections)
            assertEquals(emptySet<String>(), choices.packages)
            assertFalse(note.exists())
            start()
            assertTrue(running())
            rig.onMain { rig.local.forceStop() }
            rig.onMain { checkpoints.dismissFailure() }
        }
    }

    @Test
    fun unreadableChoicesFoundAtAStartDontEither() {
        takeThenChange()
        note.writeText(JSONObject(note.readText()).put("managed", JSONObject("{}")).toString())
        Files.move(copy.toPath(), disk.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        nextProcess()
        assertNotNull(state.failure)
        start()
        assertTrue(running())
    }

    @Test
    fun thePartOfACopyCutShortGoesAtTheNextStart() {
        val part = File(files, "disk.checkpoint.part").apply { writeText("half") }
        nextProcess()
        rig.await("the sweep") { !part.exists() }
        take()
        nextProcess()
        assertNotNull("a whole one stays", state.taken)
    }

    private fun runInItsOwnProcess() = avf.host.start("avf", VmSettings(memoryMb = 1024, cpus = 1, network = true).parcel())

    /** A start would only find that VM again, on the disk that went, and all that's done in it from then on would be lost. */
    @Test
    fun aVmTheAppCantReachRefusesIt() {
        takeThenChange()
        runInItsOwnProcess()
        holder = "avf"
        avf.port.connects = false
        nextProcess()
        avf.later.elapse(HostedEngine.CONNECT_MS)
        rig.await("its giving up") { rig.vm.state.value is VmState.Failed }
        discard()
        assertNotNull(state.failure)
        assertNotNull(state.taken)
        assertEquals(NEW, disk.readText())

        avf.port.connects = true
        start()
        rig.await("the VM there was") { rig.vm.state.value == VmState.Running }
        discard()
        assertNull("it can be stopped now", state.failure)
        assertEquals(OLD, disk.readText())
    }

    /** [aVmTheAppCantReachRefusesIt], when that comes out only as it's being stopped. */
    @Test
    fun aVmLostOnItsWayDownKeepsItsDisk() {
        takeThenChange()
        runInItsOwnProcess()
        holder = "avf"
        avf.port.connects = false
        nextProcess()
        rig.onMain { checkpoints.discard() }
        rig.await("the hold") { rig.vm.active.diskHeld.value }
        // For the start after it.
        avf.port.connects = true
        avf.later.elapse(HostedEngine.CONNECT_MS)
        awaitIdle()
        assertNotNull(state.failure)
        assertNotNull(state.taken)
        assertEquals(NEW, disk.readText())
        rig.await("the VM there was") { rig.vm.state.value == VmState.Running }
        assertEquals(1, avf.engine.starts)
    }

    /** The disk's lock may name its holder only after the app has looked. */
    @Test
    fun aVmFoundOnlyWhenItsDiskIsWantedIsStopped() {
        takeThenChange()
        nextProcess()
        runInItsOwnProcess()
        holder = "avf"
        discard()
        assertNull(state.failure)
        assertEquals(OLD, disk.readText())
        rig.await("that VM again") { avf.engine.starts == 2 }
    }

    /** Both would make the disk. */
    @Test
    fun aSetupUnderWayRefusesIt() {
        take()
        disk.delete()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            val managed = rig.vm.features.requireFeature<ManagedFeature>()
            rig.onMain {
                setKnob(rig.vm.settings, rig.vm.knobs, "releaseUrl", "http://127.0.0.1:${silent.localPort}")
                managed.install(ALICE) {}
                checkpoints.discard()
            }
            assertTrue(managed.setup.value is ManagedFeature.Setup.Working)
            assertNull(state.work)
            assertNotNull(state.failure)
            assertTrue(copy.exists())
        }
    }

    private companion object {
        const val OLD = "the guest's disk"
        const val NEW = "the guest's disk after a bad idea"
        val ALICE = Selections("alice", setOf("ssh"))
        val BOB = Selections("bob", setOf("podman"))
    }
}
