package dev.nickolaj.pocketnix.engine.avf

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.disk.LifecycleTimings
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P5LifecycleTest {
    private val dir = Files.createTempDirectory("p5").toFile()
    private val phone = object : ContextWrapper(null) {
        override fun getFilesDir(): File = dir
    }
    private val platform = FakePlatform()
    private val ram = FakeRam()
    private val console = ConsoleLog()
    private var settings = VmSettings(memoryMb = 1024, cpus = 0, network = false, guestRam = false)
    private fun engine(t: LifecycleTimings) = AvfEngine(phone, 0, { platform }, ram, t)
    private val slowStop = LifecycleTimings(launchMs = 20_000, killAfterMs = 4_000, stopGiveUpMs = 8_000, releaseMs = 1_000)
    init {
        File(dir, "disk.img").writeText("")
    }

    @After fun cleanUp() {
        dir.deleteRecursively()
    }
    private fun AvfEngine.await(ms: Long = 15_000, w: (VmState) -> Boolean) = runBlocking { withTimeout(ms) { state.first(w) } }

    /** S1: a stop arrives while run() is in the platform, run() returns promptly, and the VM's end is reported. */
    @Test fun aStopDuringRunWithAPromptEndReachesStoppedPromptly() {
        val e = engine(slowStop)
        val inRun = CountDownLatch(1)
        val go = CountDownLatch(1)
        platform.onRun = { _, _ ->
            inRun.countDown()
            go.await()
        }
        e.start({ settings }, console)
        assertTrue(inRun.await(5, TimeUnit.SECONDS))
        e.forceStop()
        go.countDown()
        val t0 = System.currentTimeMillis()
        e.await { it == VmState.Stopped }
        val took = System.currentTimeMillis() - t0
        assertFalse("console says unconfirmed though onStopped came: " + String(console.snapshot()), String(console.snapshot()).contains("didn't confirm"))
        assertTrue("took $took ms; the VM's onStopped came at once", took < 2_000)
    }

    /** S1b: the same, on a GPU launch: the GPU is ruled out as avf-engine.md says. */
    @Test fun aStopDuringRunOfAGpuLaunchRulesItOut() {
        settings = settings.copy(gpu = true)
        val e = engine(slowStop.copy(killAfterMs = 100, stopGiveUpMs = 300))
        val inRun = CountDownLatch(1)
        val go = CountDownLatch(1)
        platform.onRun = { _, _ ->
            inRun.countDown()
            go.await()
        }
        e.start({ settings }, console)
        assertTrue(inRun.await(5, TimeUnit.SECONDS))
        e.forceStop()
        go.countDown()
        e.await { it == VmState.Stopped }
        platform.onRun = { _, _ -> }
        e.start({ settings }, console)
        e.await { it == VmState.Running }
        assertEquals("none", e.launched!!.gpu)
    }

    /** S2: a run that throws after AVF has the VM (start() fails after createVm), whose onDied comes late, during the fallback. */
    @Test fun aLateEndFromTheAttemptAFallbackReplacedChangesNothing() {
        settings = settings.copy(gpu = true)
        val e = engine(slowStop)
        var n = 0
        platform.onRun = { vm, _ ->
            n++
            if (n == 1) throw IllegalStateException("crosvm wouldn't start")
            // The first attempt's VM says its end now, through the callback it was given.
            platform.vms.first().callbacks.onStopped(6)
        }
        e.start({ settings }, console)
        e.await { it == VmState.Running || it is VmState.Failed }
        Thread.sleep(300)
        assertEquals(VmState.Running, e.state.value)
        assertEquals(2, platform.vms.size)
    }

    /** S3: a reader who sees Running also sees a non-null dialer, also while a boot's release is under way. */
    @Test fun runningAlwaysHasADialer() {
        val e = engine(slowStop)
        val releasing = CountDownLatch(1)
        val go = CountDownLatch(1)
        val slowRam = object : GuestRamSource by ram {
            override fun release() {
                releasing.countDown()
                go.await(3, TimeUnit.SECONDS)
                ram.release()
            }
        }
        val e2 = AvfEngine(phone, 0, { platform }, slowRam, slowStop)
        e2.start({ settings }, console)
        e2.await { it == VmState.Running }
        val vm = platform.vms.last()
        vm.callbacks.onStopped(5)
        assertTrue(releasing.await(5, TimeUnit.SECONDS))
        val s = e2.state.value
        val d = e2.dialer
        go.countDown()
        assertTrue("state=$s dialer=$d", s != VmState.Running || d != null)
    }

    /** S4: a slow tab mustn't hold up the state on an unanswered stop. */
    @Test fun aSlowTabDoesntHoldTheStopDeadline() {
        val t = LifecycleTimings(launchMs = 20_000, killAfterMs = 100, stopGiveUpMs = 300, releaseMs = 300)
        val e = engine(t)
        val stuck = CountDownLatch(1)
        console.listen(
            ConsoleLog.Sink { _, _, _ ->
                stuck.await()
                true
            }
        )
        e.start({ settings }, console)
        e.await { it == VmState.Running }
        val vm = platform.vms.last()
        vm.onStop = {} // no answer from the platform
        vm.consoleOut.lines.add("x".toByteArray()) // the pump is now stuck in the tab, holding the log's lock
        Thread.sleep(400)
        e.forceStop()
        try {
            e.await(5_000) { it == VmState.Stopped }
        } finally {
            stuck.countDown()
        }
    }

    /** S4b: nor a guest reboot. */
    @Test fun aSlowTabDoesntHoldAReboot() {
        val t = LifecycleTimings(launchMs = 20_000, killAfterMs = 100, stopGiveUpMs = 300, releaseMs = 300)
        val e = engine(t)
        val stuck = CountDownLatch(1)
        console.listen(
            ConsoleLog.Sink { _, _, _ ->
                stuck.await()
                true
            }
        )
        e.start({ settings }, console)
        e.await { it == VmState.Running }
        val vm = platform.vms.last()
        vm.consoleOut.lines.add("x".toByteArray())
        Thread.sleep(400)
        vm.callbacks.onStopped(5)
        try {
            runBlocking { withTimeout(5_000) { while (platform.vms.size < 2) kotlinx.coroutines.delay(20) } }
        } finally {
            stuck.countDown()
        }
    }

    /** S5: what the console sink throws stays out of the uncaught handler. */
    @Test fun aThrowingSinkDoesntReachTheUncaughtHandler() {
        val seen = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, ex -> seen.set(ex) }
        try {
            val e = engine(slowStop)
            console.listen(ConsoleLog.Sink { _, _, _ -> throw IllegalStateException("tab gone") })
            e.start({ settings }, console)
            e.await { it == VmState.Running }
            platform.vms.last().consoleOut.lines.add("x".toByteArray())
            Thread.sleep(600)
            assertEquals(null, seen.get())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(old)
        }
    }

    /** S6: a Failed outcome's message and a stop in the release gap. */
    @Test fun aStopDuringAFailedEndStillStops() {
        val t = LifecycleTimings(launchMs = 20_000, killAfterMs = 100, stopGiveUpMs = 300, releaseMs = 2_000)
        val releasing = CountDownLatch(1)
        val go = CountDownLatch(1)
        val slowRam = object : GuestRamSource by ram {
            override fun release() {
                releasing.countDown()
                go.await(3, TimeUnit.SECONDS)
                ram.release()
            }
        }
        val e = AvfEngine(phone, 0, { platform }, slowRam, t)
        e.start({ settings }, console)
        e.await { it == VmState.Running }
        platform.vms.last().callbacks.onStopped(6)
        assertTrue(releasing.await(5, TimeUnit.SECONDS))
        e.forceStop()
        go.countDown()
        e.await { it == VmState.Stopped || it is VmState.Failed }
        Thread.sleep(200)
        e.forceStop()
        e.await(1_000) { it == VmState.Stopped }
    }
}

class P5StopGapTest {
    private val dir = java.nio.file.Files.createTempDirectory("p5b").toFile()
    private val phone = object : android.content.ContextWrapper(null) {
        override fun getFilesDir(): java.io.File = dir
    }
    private val platform = FakePlatform()
    private val console = dev.nickolaj.pocketnix.engine.ConsoleLog()
    private val settings = dev.nickolaj.pocketnix.engine.VmSettings(memoryMb = 1024, cpus = 0, network = false, guestRam = false)
    init {
        java.io.File(dir, "disk.img").writeText("")
    }

    @org.junit.After fun cleanUp() {
        dir.deleteRecursively()
    }

    /** A stop that lands while a guest reboot writes its console line: no further boot (avf-engine.md, other-engines.md). */
    @org.junit.Test fun aStopDuringARebootsConsoleLineMeansNoFurtherBoot() {
        val t = dev.nickolaj.pocketnix.engine.disk.LifecycleTimings(launchMs = 20_000, killAfterMs = 100, stopGiveUpMs = 300, releaseMs = 300)
        val e = AvfEngine(phone, 0, { platform }, FakeRam(), t)
        val stuck = java.util.concurrent.CountDownLatch(1)
        val behind = java.util.concurrent.CountDownLatch(1)
        console.listen(
            dev.nickolaj.pocketnix.engine.ConsoleLog.Sink { _, _, _ ->
                behind.countDown()
                stuck.await()
                true
            }
        )
        e.start({ settings }, console)
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(5000) { e.state.first { it == dev.nickolaj.pocketnix.core.VmState.Running } } }
        val vm = platform.vms.last()
        vm.consoleOut.lines.add("x".toByteArray()) // a tab is behind, holding the log
        org.junit.Assert.assertTrue(behind.await(5, java.util.concurrent.TimeUnit.SECONDS))
        vm.callbacks.onStopped(5) // the guest reboots
        // A tab can only hold the line up briefly, so the stop has to come while it's still being tried.
        e.forceStop()
        stuck.countDown()
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(5000) { e.state.first { it == dev.nickolaj.pocketnix.core.VmState.Stopped } } }
        Thread.sleep(200)
        org.junit.Assert.assertEquals(dev.nickolaj.pocketnix.core.VmState.Stopped, e.state.value)
        org.junit.Assert.assertEquals(1, platform.vms.size)
    }
}
