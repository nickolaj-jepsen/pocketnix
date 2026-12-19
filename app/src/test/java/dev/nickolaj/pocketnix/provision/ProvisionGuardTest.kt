package dev.nickolaj.pocketnix.provision

import android.content.Context
import dev.nickolaj.pocketnix.NioDiskFs
import dev.nickolaj.pocketnix.VmRig
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.OtherProcess
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.engine.remote.TcpEngine
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.managed.Selections
import dev.nickolaj.pocketnix.setKnob
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Another process of the app's, with the disk. */
object DiskHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        DiskLock.take(FakeContext(File(args[0])), AvfEngine.ID)
        OtherProcess.serve()
    }
}

class ProvisionGuardTest {
    /** An engine with a disk image, in [state]. */
    private class LocalDisk(override val state: MutableStateFlow<VmState>) : VmEngine {
        override val id = "local-disk"
        override val capabilities = AvfEngine.CAPABILITIES
        override val dialer: AgentDialer? = null

        override fun requirements(context: Context) = emptyList<Requirement>()

        override fun start(settings: () -> VmSettings, console: ConsoleLog) {
            state.value = VmState.Starting
        }

        override fun forceStop() {
            state.value = VmState.Stopped
        }
    }

    @Test
    fun writesAreRefusedWhileALocalDiskEngineRuns() {
        for (s in listOf(VmState.Starting, VmState.Running)) assertTrue("$s", diskInUse(LocalDisk(MutableStateFlow(s))))
        for (s in listOf(VmState.Stopped, VmState.Failed("no disk"))) assertFalse("$s", diskInUse(LocalDisk(MutableStateFlow(s))))
    }

    private val dir = Files.createTempDirectory("provision").toFile()
    private val disk = File(dir, "disk.img")
    private val part = File(dir, "disk.img.part")
    private val fs = NioDiskFs()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** The image over [engine], as the provider has it. */
    private fun image(engine: VmEngine) = ProvisionedImage(disk, fs) { "the VM is running".takeIf { diskTaken(FakeContext(dir), engine) } }

    private fun assertEveryStepIsRefused(image: ProvisionedImage) {
        assertThrows(IllegalStateException::class.java) { image.begin("10") }
        assertThrows(IllegalStateException::class.java) { image.partToWrite() }
        assertThrows(IllegalStateException::class.java) { image.commit(replace = true, sha256 = null) }
    }

    /** A running VM's disk is what these guards keep whole: no step may touch it or the part file. */
    @Test
    fun everyStepIsRefusedWhileTheLocalVmRuns() {
        disk.writeText("the guest's disk")
        part.writeText("an earlier part")
        val image = image(LocalDisk(MutableStateFlow(VmState.Running)))

        assertEveryStepIsRefused(image)

        assertEquals("the guest's disk", disk.readText())
        assertEquals("an earlier part", part.readText())
    }

    /** The app's process may have started afresh, knowing of no VM, while the one that runs it goes on. */
    @Test
    fun everyStepIsRefusedWhileAnotherProcessHoldsTheDisk() {
        disk.writeText("the guest's disk")
        part.writeText("an earlier part")
        val image = image(LocalDisk(MutableStateFlow(VmState.Stopped)))

        OtherProcess(DiskHolder::class.java, dir.path).use {
            assertNotNull(image.inUse())
            assertEveryStepIsRefused(image)
        }

        assertEquals("the guest's disk", disk.readText())
        assertEquals("an earlier part", part.readText())
        assertNull("gone with its process", image.inUse())
    }

    @Test
    fun aStoppedVmsImageGoesThroughEveryStep() {
        val image = image(LocalDisk(MutableStateFlow(VmState.Stopped)))
        image.begin("3")
        assertEquals(part, image.partToWrite())
        image.partToWrite().writeText("abc")
        image.commit(replace = false, sha256 = ABC_SHA256)
        assertEquals("abc", disk.readText())
        assertFalse(part.exists())
    }

    @Test
    fun aCommitKeepsTheDiskWithoutReplaceOrARightHash() {
        disk.writeText("the guest's disk")
        val image = image(LocalDisk(MutableStateFlow(VmState.Stopped)))
        image.begin("3")
        assertThrows(IllegalStateException::class.java) { image.commit(replace = false, sha256 = null) }
        assertThrows(IllegalStateException::class.java) { image.commit(replace = true, sha256 = "00") }
        assertEquals("the guest's disk", disk.readText())
    }

    private fun withVm(block: (VmRig, ProvisionedImage) -> Unit) = VmRig(dir, AgentDialer { throw IOException("no agent") }, diskFs = fs).use { rig ->
        block(rig, ProvisionedImage(disk, fs) { whyDiskInUse(rig.context, rig.vm) })
    }

    /** The VM is off then, and a checkpoint reads or replaces the disk. */
    @Test
    fun everyStepIsRefusedWhileTheDiskIsHeld() = withVm { rig, image ->
        disk.writeText("the guest's disk")
        part.writeText("an earlier part")
        val free = CompletableDeferred<Unit>()
        rig.onMain {
            rig.vm.debugScope.launch {
                rig.vm.active.holdDisk(claim = true) {
                    free.await()
                    true
                }
            }
        }
        rig.await("the hold") { rig.vm.active.diskHeld.value }
        assertEveryStepIsRefused(image)
        assertEquals("the guest's disk", disk.readText())
        assertEquals("an earlier part", part.readText())
        free.complete(Unit)
        rig.await("its end") { !rig.vm.active.diskHeld.value }
        assertNull(image.inUse())
    }

    /** It makes a disk of its own, and an install of the app would end it. */
    @Test
    fun everyStepIsRefusedWhileASetupIsUnderWay() = withVm { rig, image ->
        part.writeText("an earlier part")
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { silent ->
            rig.onMain {
                setKnob(rig.vm.settings, rig.vm.knobs, "releaseUrl", "http://127.0.0.1:${silent.localPort}")
                rig.vm.features.requireFeature<ManagedFeature>().install(Selections("alice", emptySet())) {}
            }
            assertNotNull(image.inUse())
            assertEveryStepIsRefused(image)
        }
    }

    /** The hash and the sync take minutes, in which the app goes on. */
    @Test
    fun aVmStartedDuringTheHashStopsTheCommit() = withVm { rig, image ->
        disk.writeText("the guest's disk")
        part.writeText("abc")
        fs.before = { call, _ -> if (call == "sync") rig.onMain { rig.vm.start() } }
        assertThrows(IllegalStateException::class.java) { image.commit(replace = true, sha256 = ABC_SHA256) }
        assertEquals("the guest's disk", disk.readText())
    }

    @Test
    fun aDiskThatCameDuringTheHashIsKept() {
        part.writeText("abc")
        fs.before = { call, _ -> if (call == "sync") disk.writeText("the guest's disk") }
        assertThrows(IllegalStateException::class.java) { image(LocalDisk(MutableStateFlow(VmState.Stopped))).commit(replace = false, sha256 = ABC_SHA256) }
        assertEquals("the guest's disk", disk.readText())
    }

    /** A power cut mustn't leave half an image with the disk's name, nor a checkpoint be copied from one. */
    @Test
    fun theImageIsDurableBeforeItIsTheDisk() {
        val calls = mutableListOf<String>()
        fs.before = { call, _ -> calls += call }
        part.writeText("abc")
        image(LocalDisk(MutableStateFlow(VmState.Stopped))).commit(replace = false, sha256 = null)
        assertEquals(listOf("sync", "rename", "syncDir"), calls)
    }

    @Test
    fun aReplaceLeavesTheCheckpoint() = withVm { rig, image ->
        disk.writeText("the guest's disk")
        rig.onMain { rig.vm.checkpoints.take() }
        rig.await("the checkpoint") { rig.vm.checkpoints.state.value.run { taken != null && work == null } }
        image.begin("3")
        image.partToWrite().writeText("abc")
        image.commit(replace = true, sha256 = null)
        assertEquals("abc", disk.readText())
        rig.onMain { rig.vm.checkpoints.discard() }
        rig.await("the discard") { rig.vm.checkpoints.state.value.run { taken == null && work == null } }
        assertEquals("the guest's disk", disk.readText())
    }

    @Test
    fun writesAreAllowedWhileATcpAgentRuns() {
        val e = TcpEngine("127.0.0.1", 9100)
        e.start({ VmSettings(memoryMb = 512, cpus = 1, network = false) }, ConsoleLog())
        assertEquals(VmState.Running, e.state.value)
        assertFalse(diskInUse(e))
    }

    private companion object {
        /** sha256 of "abc". */
        const val ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }
}
