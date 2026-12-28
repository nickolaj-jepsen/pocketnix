package dev.nickolaj.pocketnix.engine.disk

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the lifecycle takes its claim on the disk and when it lets go, over a claim that tells. */
class LifecycleClaimTest {
    private class Boot(private val context: LaunchContext) : LocalBoot {
        override val dialer = AgentDialer { throw IOException("no agent") }
        override val launched = Launched(gpu = "none", gpuAsked = false, gpuRefused = false, guestRam = false, virtioSnd = false, memoryMb = 1024, cpus = 1)
        var quits = true
        var dies = true
        val stopped = CountDownLatch(1)
        val killed = CountDownLatch(1)
        var outcome: BootOutcome = BootOutcome.Stopped

        @Volatile private var ended = false

        fun end() {
            ended = true
            context.exited()
        }

        override fun stop() {
            stopped.countDown()
            if (quits) end()
        }

        override fun kill() {
            killed.countDown()
            if (dies) end()
        }

        override fun outcome(stopRequested: Boolean) = if (stopRequested) BootOutcome.Stopped else outcome

        override fun stillAlive() = !ended

        override fun release() = Unit
    }

    /** Each take and let-go that changed something, with the state it came in. */
    private inner class TellingClaim : DiskClaim {
        val told = CopyOnWriteArrayList<Pair<String, VmState>>()

        @Volatile var held = false
        var refusal: Exception? = null

        override fun take() {
            refusal?.let { throw it }
            if (!held) told += "take" to lifecycle.state.value
            held = true
        }

        override fun letGo() {
            if (held) told += "letGo" to lifecycle.state.value
            held = false
        }
    }

    private val claim = TellingClaim()
    private val boots = CopyOnWriteArrayList<Boot>()
    private var onLaunch: (Boot) -> Unit = {}
    private val launcher = LocalLauncher { _, _, context -> Boot(context).also { boots += it }.also { onLaunch(it) } }
    private val timings = LifecycleTimings(launchMs = 300, killAfterMs = 100, stopGiveUpMs = 300, releaseMs = 1_000)
    private val lifecycle: LocalVmLifecycle = LocalVmLifecycle("test", launcher, timings, claim)

    private fun LocalVmLifecycle.boot() = start({ VmSettings(memoryMb = 512, cpus = 1, network = false) }, ConsoleLog())

    private fun LocalVmLifecycle.awaitState(wanted: (VmState) -> Boolean) = runBlocking { withTimeout(TIMEOUT_MS) { state.first(wanted) } }

    private fun awaitFree() {
        val end = System.currentTimeMillis() + TIMEOUT_MS
        while (claim.held) {
            check(System.currentTimeMillis() < end) { "the disk was never let go of" }
            Thread.sleep(POLL_MS)
        }
    }

    @Test
    fun theDiskIsTakenBeforeALaunchAndLetGoBeforeAnEndShows() {
        onLaunch = { assertTrue(claim.held) }
        lifecycle.boot()
        lifecycle.awaitState { it == VmState.Running }
        lifecycle.forceStop()
        lifecycle.awaitState { it == VmState.Stopped }
        onLaunch = { throw IOException("no") }
        lifecycle.boot()
        lifecycle.awaitState { it is VmState.Failed }
        assertEquals(listOf("take" to VmState.Starting, "letGo" to VmState.Running, "take" to VmState.Starting, "letGo" to VmState.Starting), claim.told)
    }

    @Test
    fun aLaunchReturningAfterItWasGivenUpOnKeepsTheDiskUntilItsVmEnds() {
        val gate = CountDownLatch(1)
        onLaunch = {
            it.quits = false
            gate.await()
        }
        lifecycle.boot()
        lifecycle.awaitState { it is VmState.Failed }
        assertTrue("stuck in a launch", claim.held)
        gate.countDown()
        // Nobody else would end a VM that ignores its stop.
        assertTrue(boots.single().killed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        awaitFree()
    }

    /** A slow tab holds up the line a stop writes as it gives up, and the launch returns meanwhile. */
    @Test
    fun aLaunchReturningBeforeItsEndShowsKeepsTheDiskUntilItsVmEnds() {
        val launched = CountDownLatch(1)
        val gate = CountDownLatch(1)
        onLaunch = {
            it.quits = false
            it.dies = false
            launched.countDown()
            gate.await()
        }
        val launching = LocalVmLifecycle("test", launcher, timings.copy(launchMs = TIMEOUT_MS, noteWaitMs = TIMEOUT_MS), claim)
        val console = ConsoleLog()
        console.listen { _, _, _ ->
            gate.countDown()
            boots.single().stopped.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        launching.start({ VmSettings(memoryMb = 512, cpus = 1, network = false) }, console)
        assertTrue(launched.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        launching.forceStop()
        launching.awaitState { it == VmState.Stopped }
        val boot = boots.single()
        assertTrue("a stop it ignores is followed up", boot.killed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertTrue("its VM is still there", claim.held)
        boot.end()
        awaitFree()
    }

    @Test
    fun aGivenUpLaunchThatComesToNothingFreesTheDisk() {
        val gate = CountDownLatch(1)
        onLaunch = {
            gate.await()
            throw IOException("no")
        }
        lifecycle.boot()
        lifecycle.awaitState { it is VmState.Failed }
        assertTrue(claim.held)
        gate.countDown()
        awaitFree()
    }

    @Test
    fun aBootLoopFreesTheDisk() {
        onLaunch = {
            it.outcome = BootOutcome.BootAgain("again", guestReboot = true)
            it.end()
        }
        lifecycle.boot()
        lifecycle.awaitState { it is VmState.Failed }
        assertEquals("held through every reboot", listOf("take", "letGo"), claim.told.map { it.first })
    }

    @Test
    fun anUnusableClaimStopsNoLaunch() {
        claim.refusal = IOException("no such file")
        lifecycle.boot()
        lifecycle.awaitState { it == VmState.Running }
    }

    private val dir = Files.createTempDirectory("lifecycle-claim").toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun anUnusableLockFileStopsNoLaunch() {
        File(dir, "disk.lock").mkdir()
        val real = LocalVmLifecycle("test", launcher, timings, DiskLock.claim(FakeContext(dir), "avf"))
        real.boot()
        real.awaitState { it == VmState.Running }
        real.forceStop()
        real.awaitState { it == VmState.Stopped }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 5L
    }
}
