package dev.nickolaj.pocketnix.engine.qemu

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.MemoryLimit
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineCapabilitiesTest {
    private val settings = { VmSettings(memoryMb = 512, cpus = 1, network = false) }

    @Test
    fun qemuHasPowerBootMenuLocalDiskAndGuestRamAtTheVirtBoardsBaseButNoGpuSoundOrSecondCore() {
        val c = QemuEngine(ContextWrapper(null), diskReserve = 0).capabilities
        assertTrue(c.power)
        assertTrue(c.bootMenu)
        assertTrue(c.localDisk)
        assertTrue(c.console)
        assertTrue(c.reclaim)
        assertEquals(0x4000_0000L, c.guestRam?.base)
        assertFalse(c.gpu)
        assertFalse(c.sound)
        assertFalse(c.allCores)
    }

    @Test
    fun aSlowBootUnderTcgIsntCalledLate() {
        assertEquals(600_000L, QemuEngine(ContextWrapper(null), diskReserve = 0).agentLateMs)
    }

    @Test
    fun aVmThatFitsAndroidsLimitUnderAvfMayNotUnderQemu() {
        val limit = MemoryLimit(notVisibleMib = 3072, notVisibleSwapMib = 3072)
        assertNull(limit.warning(2800))
        assertNotNull(limit.warning(2800, QemuEngine(ContextWrapper(null), diskReserve = 0).memoryBesideRamMib))
    }

    @Test
    fun qemuIsStartingWhenStartReturns() {
        // Holds the launch until the state has been read: it reads the files dir first.
        val launch = CountDownLatch(1)
        val dir = Files.createTempDirectory("pocketnix-engine").toFile()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File {
                launch.await()
                return dir
            }
        }
        try {
            val e = QemuEngine(context, diskReserve = 0)
            e.start(settings, ConsoleLog())
            assertEquals(VmState.Starting, e.state.value)
            launch.countDown()
            // No disk image in dir.
            runBlocking { withTimeout(10_000) { e.state.first { it is VmState.Failed } } }
        } finally {
            launch.countDown()
            dir.deleteRecursively()
        }
    }
}
