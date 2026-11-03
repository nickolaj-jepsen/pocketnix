package dev.nickolaj.pocketnix.engine

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.VmState
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineCapabilitiesTest {
    private val settings = { VmSettings(memoryMb = 512, cpus = 1, network = false) }

    @Test
    fun aTcpAgentHasNoPowerBootMenuOrLocalDisk() {
        val c = TcpEngine("127.0.0.1", 9100).capabilities
        assertFalse(c.power)
        assertFalse(c.bootMenu)
        assertFalse(c.localDisk)
    }

    @Test
    fun avfHasPowerBootMenuLocalDiskAndGuestRamAtCrosvmsBase() {
        val c = AvfEngine(ContextWrapper(null), diskReserve = 0).capabilities
        assertTrue(c.power)
        assertTrue(c.bootMenu)
        assertTrue(c.localDisk)
        assertEquals(0x8000_0000L, c.guestRam?.base)
    }

    @Test
    fun avfIsStartingWhenStartReturns() {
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
            val e = AvfEngine(context, diskReserve = 0)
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

    @Test
    fun aTcpAgentIsUpWhenStartReturns() {
        val e = TcpEngine("127.0.0.1", 9100)
        e.start(settings, ConsoleLog())
        assertEquals(VmState.Running, e.state.value)
    }
}
