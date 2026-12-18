package dev.nickolaj.pocketnix.provision

import android.content.Context
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.OtherProcess
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.engine.remote.TcpEngine
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    /** The image over [engine], as the provider has it. */
    private fun image(engine: VmEngine) = ProvisionedImage(disk) { diskTaken(FakeContext(dir), engine) }

    /** A running VM's disk is what these guards keep whole: no step may touch it or the part file. */
    @Test
    fun everyStepIsRefusedWhileTheLocalVmRuns() {
        disk.writeText("the guest's disk")
        part.writeText("an earlier part")
        val image = image(LocalDisk(MutableStateFlow(VmState.Running)))

        assertThrows(IllegalStateException::class.java) { image.begin("10") }
        assertThrows(IllegalStateException::class.java) { image.partToWrite() }
        assertThrows(IllegalStateException::class.java) { image.commit(replace = true, sha256 = null) }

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
            assertTrue(image.running())
            assertThrows(IllegalStateException::class.java) { image.begin("10") }
            assertThrows(IllegalStateException::class.java) { image.partToWrite() }
            assertThrows(IllegalStateException::class.java) { image.commit(replace = true, sha256 = null) }
        }

        assertEquals("the guest's disk", disk.readText())
        assertEquals("an earlier part", part.readText())
        assertFalse("gone with its process", image.running())
    }

    @Test
    fun aStoppedVmsImageGoesThroughEveryStep() {
        val image = image(LocalDisk(MutableStateFlow(VmState.Stopped)))
        image.begin("3")
        assertEquals(part, image.partToWrite())
        image.partToWrite().writeText("abc")
        // sha256 of "abc".
        image.commit(replace = false, sha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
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

    @Test
    fun writesAreAllowedWhileATcpAgentRuns() {
        val e = TcpEngine("127.0.0.1", 9100)
        e.start({ VmSettings(memoryMb = 512, cpus = 1, network = false) }, ConsoleLog())
        assertEquals(VmState.Running, e.state.value)
        assertFalse(diskInUse(e))
    }
}
