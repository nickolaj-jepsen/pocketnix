package dev.nickolaj.pocketnix.engine.qemu

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.disk.DiskBusy
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.engine.disk.LifecycleTimings
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The engine's lifecycle over a [QemuBooter] that starts nothing: what QEMU's exit means, and what it does next. */
class QemuEngineTest {
    private val dir = Files.createTempDirectory("pocketnix-qemu-engine").toFile()
    private val phone = object : ContextWrapper(null) {
        override fun getFilesDir(): File = dir
    }

    private inner class FakeBoot(val settings: VmSettings, val onExit: (QemuExit) -> Unit) : QemuBoot {
        override val dialer = AgentDialer { throw IOException("no agent") }
        override val guestRam = settings.guestRam
        override val cpus = 3
        var quits = 0
        var kills = 0
        var released = false

        override fun quit() {
            quits++
            if (exitOnQuit) onExit(QemuExit("host-qmp-quit", "asked"))
        }

        override fun kill() {
            kills++
            if (exitOnKill) onExit(QemuExit(null, "QEMU stopped: signal 9"))
        }

        override fun release() {
            released = true
        }
    }

    private var exitOnQuit = true
    private var exitOnKill = true
    private var refuse: String? = null
    private val boots = CopyOnWriteArrayList<FakeBoot>()
    private var memoryMb = 1024
    private val console = ConsoleLog()
    private val engine = QemuEngine(
        phone,
        diskReserve = 0,
        QemuBooter { settings, _, onExit ->
            refuse?.let { throw IOException(it) }
            FakeBoot(settings, onExit).also { boots += it }
        },
        LifecycleTimings(killAfterMs = 100, stopGiveUpMs = 300)
    )

    private fun awaitState(wanted: (VmState) -> Boolean) = runBlocking { withTimeout(TIMEOUT_MS) { engine.state.first(wanted) } }

    private fun started(): FakeBoot {
        engine.start({ VmSettings(memoryMb = memoryMb, cpus = 1, network = false) }, console)
        awaitState { it == VmState.Running }
        return boots.last()
    }

    private fun awaitBoots(n: Int) {
        val end = System.currentTimeMillis() + TIMEOUT_MS
        while (boots.size < n) {
            check(System.currentTimeMillis() < end) { "no boot $n" }
            Thread.sleep(POLL_MS)
        }
    }

    init {
        File(dir, "disk.img").writeText("")
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun aRunningGuestHasADialerAndWhatTheLaunchGaveIt() {
        val boot = started()
        assertNotNull(engine.dialer)
        assertEquals("none", engine.launched?.gpu)
        assertEquals(boot.guestRam, engine.launched?.guestRam)
        assertEquals(false, engine.launched?.virtioSnd)
        assertEquals(boot.settings.memoryMb, engine.launched?.memoryMb)
        assertEquals("what it runs on, not what was asked for", 3, engine.launched?.cpus)
    }

    @Test
    fun aGuestRebootBootsItAgainWithTheSettingsOfThen() {
        val first = started()
        memoryMb = 2048
        first.onExit(QemuExit("guest-reset", "exit status 0"))
        awaitBoots(2)
        awaitState { it == VmState.Running }
        assertEquals(1, engine.guestReboots)
        assertEquals(2048, boots.last().settings.memoryMb)
        assertTrue("the first boot's memory and sockets went", first.released)
    }

    @Test
    fun aGuestPoweroffStopsIt() {
        val boot = started()
        boot.onExit(QemuExit("guest-shutdown", "exit status 0"))
        awaitState { it == VmState.Stopped }
        assertEquals(1, boots.size)
        assertNull(engine.dialer)
        assertTrue(boot.released)
    }

    @Test
    fun aChildThatDiesFailsTheGuestAndNamesIt() {
        started().onExit(QemuExit(null, "vhost-device-vsock stopped: signal 9"))
        val failed = awaitState { it is VmState.Failed } as VmState.Failed
        assertTrue(failed.message, "vhost-device-vsock" in failed.message)
        assertNull(engine.dialer)
        assertEquals(1, boots.size)
    }

    @Test
    fun aStopAsksQemuToQuitAndStopsTheGuest() {
        val boot = started()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertEquals(1, boot.quits)
        assertEquals(0, boot.kills)
    }

    @Test
    fun aQemuThatDoesntQuitIsKilled() {
        exitOnQuit = false
        val boot = started()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertEquals(1, boot.kills)
    }

    @Test
    fun aQemuThatOutlivesItsKillKeepsTheDiskTaken() {
        exitOnQuit = false
        exitOnKill = false
        val boot = started()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertEquals(1, boot.kills)
        assertThrows(DiskBusy::class.java) { DiskLock.take(phone, "checkpoint") }

        engine.start({ VmSettings(memoryMb = memoryMb, cpus = 1, network = false) }, console)
        awaitState { it is VmState.Failed }
        assertEquals("no second QEMU on the disk", 1, boots.size)

        boot.onExit(QemuExit(null, "QEMU stopped: signal 9"))
        started()
        assertEquals(2, boots.size)
    }

    @Test
    fun aStopDuringAGuestRebootDoesntBootAgain() {
        val boot = started()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        boot.onExit(QemuExit("guest-reset", "exit status 0"))
        assertEquals(1, boots.size)
        assertEquals(VmState.Stopped, engine.state.value)
    }

    @Test
    fun aBootThatCantStartFailsWithItsReason() {
        refuse = "QEMU didn't start: bad flag"
        engine.start({ VmSettings(memoryMb = 512, cpus = 1, network = false) }, console)
        val failed = awaitState { it is VmState.Failed } as VmState.Failed
        assertEquals("QEMU didn't start: bad flag", failed.message)
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
    }
}
