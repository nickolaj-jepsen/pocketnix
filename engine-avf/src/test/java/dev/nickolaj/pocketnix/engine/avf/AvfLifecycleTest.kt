package dev.nickolaj.pocketnix.engine.avf

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ALL_CORES_SETTING
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.disk.DiskBusy
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.engine.disk.LifecycleTimings
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The engine's lifecycle against a fake AVF: its table, by what a launch and a VM do. */
class AvfLifecycleTest {
    private val dir = Files.createTempDirectory("pocketnix-avf").toFile()
    private val phone = object : ContextWrapper(null) {
        override fun getFilesDir(): File = dir
    }
    private val platform = FakePlatform()
    private val ram = FakeRam()
    private val console = ConsoleLog()
    private var settings = VmSettings(memoryMb = 1024, cpus = 0, network = false, guestRam = false)
    private val timings = LifecycleTimings(launchMs = 2_000, killAfterMs = 100, stopGiveUpMs = 300, releaseMs = 1_000)
    private val engine = AvfEngine(phone, 0, { platform }, ram, timings)

    init {
        File(dir, "disk.img").writeText("")
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun awaitState(wanted: (VmState) -> Boolean) = runBlocking { withTimeout(TIMEOUT_MS) { engine.state.first(wanted) } }

    private fun await(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + TIMEOUT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < end) { "never: $what" }
            Thread.sleep(POLL_MS)
        }
    }

    private fun start() = engine.start({ settings }, console)

    private fun running(): FakeVm {
        start()
        awaitState { it == VmState.Running }
        return platform.vms.last()
    }

    private fun awaitVms(n: Int) = await("VM $n") { platform.vms.size >= n }

    private fun awaitFailed() = awaitState { it is VmState.Failed } as VmState.Failed

    private val logText get() = String(console.snapshot())

    private object Stream : AgentStream {
        override val input = ByteArrayInputStream(ByteArray(0))
        override val output = ByteArrayOutputStream()

        override fun shutdownOutput() = Unit

        override fun close() = Unit
    }

    private fun FakeVm.answered() {
        dial = { Stream }
        engine.dialer!!.dial()
    }

    // How a launch goes.

    @Test
    fun aReaderWhoSeesRunningSeesTheDialerAndThisLaunchesConfig() {
        settings = settings.copy(memoryMb = 2048, cpus = 0, gpu = true, network = true, audio = true)
        running()
        settings = settings.copy(memoryMb = 4096, cpus = 1)
        assertNotNull(engine.dialer)
        val l = engine.launched!!
        assertEquals("gfxstream", l.gpu)
        assertTrue(l.gpuAsked)
        assertFalse(l.gpuRefused)
        assertFalse(l.guestRam)
        assertTrue(l.virtioSnd)
        assertEquals("not what the next launch gets", 2048 to 0, l.memoryMb to l.cpus)
    }

    @Test
    fun theConfigFollowsTheSettingsAndTheConstants() {
        settings = settings.copy(memoryMb = 2048, cpus = 1, network = true)
        val spec = running().spec
        assertEquals("pocketnix", spec.name)
        assertEquals("/apex/com.android.virt/etc/u-boot.bin", spec.bootloader)
        assertEquals(File(dir, "disk.img").path, spec.disk)
        assertEquals(2048, spec.memoryMb)
        assertFalse(spec.matchHostCpus)
        assertTrue(spec.network)
    }

    @Test
    fun anyOtherCpuCountIsOnePerHostCore() {
        settings = settings.copy(cpus = 4)
        assertTrue(running().spec.matchHostCpus)
    }

    @Test
    fun theGpuColumnsOfTheTable() {
        fun launchedGpu(gpu: Boolean, network: Boolean): String {
            settings = settings.copy(gpu = gpu, network = network)
            val e = AvfEngine(phone, 0, { platform }, ram, timings)
            e.start({ settings }, console)
            runBlocking { withTimeout(TIMEOUT_MS) { e.state.first { it == VmState.Running } } }
            return e.launched!!.gpu
        }
        assertEquals("gfxstream", launchedGpu(gpu = true, network = true))
        assertEquals("gfxstream", launchedGpu(gpu = true, network = false))
        assertEquals("2d", launchedGpu(gpu = false, network = true))
        assertEquals("none", launchedGpu(gpu = false, network = false))
    }

    @Test
    fun noDiskFailsNamingBothWaysToGetOne() {
        File(dir, "disk.img").delete()
        start()
        val failed = awaitFailed()
        assertTrue(failed.message, "pocketnix provision" in failed.message && "app" in failed.message)
        assertEquals(0, platform.vms.size)
    }

    @Test
    fun noManagerFailsAndTheGpuIsntBlamed() {
        platform.hasManager = false
        settings = settings.copy(gpu = true)
        start()
        awaitFailed()
        platform.hasManager = true
        running()
        assertEquals("gfxstream", engine.launched!!.gpu)
    }

    @Test
    fun aProtectedOnlyHypervisorFailsSayingSo() {
        platform.capabilities = 1
        start()
        assertTrue(awaitFailed().message.contains("protected"))
    }

    /** What's copied after a failed start is for a bug report. */
    @Test
    fun aLaunchThatFailsHasNothingOfTheBootBefore() {
        running()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertNotNull(engine.launched)
        platform.onRun = { _, _ -> throw IOException("crosvm said no") }
        start()
        awaitFailed()
        assertNull(engine.launched)
    }

    @Test
    fun capabilitiesOfZeroMeanUnknownSoItTries() {
        platform.capabilities = 0
        running()
    }

    @Test
    fun aStoredVmThatCantTakeTheConfigGoesOnce() {
        platform.openFailures = 1
        running()
        assertEquals(listOf("pocketnix"), platform.deletes)
    }

    @Test
    fun aStoredVmThatCantTakeItTwiceFailsTheLaunchWithNoMoreDeletes() {
        settings = settings.copy(gpu = true)
        platform.openFailures = 2
        start()
        awaitFailed()
        assertEquals(1, platform.deletes.size)
        assertFalse("it isn't the GPU's fault", engine.launched?.gpuRefused == true)
    }

    @Test
    fun aDeleteThatFailsFailsTheLaunchSayingWhat() {
        platform.openFailures = 1
        platform.deleteFailure = IOException("still held")
        start()
        assertTrue(awaitFailed().message.contains("still held"))
    }

    @Test
    fun aRunThatFailsOnAGpuLaunchGoesWithoutTheGpu() {
        settings = settings.copy(gpu = true)
        platform.onRun = { vm, _ -> if (vm.spec.gpu == GpuChoice.GFXSTREAM) throw IOException("crosvm said no") }
        running()
        assertEquals("none", engine.launched!!.gpu)
        assertTrue(engine.launched!!.gpuRefused)
        assertTrue(logText, "without" in logText)
    }

    @Test
    fun aRunThatFailsWithoutAGpuFailsWithItsCause() {
        platform.onRun = { _, _ -> throw IOException("crosvm said no") }
        start()
        assertEquals("crosvm said no", awaitFailed().message)
    }

    @Test
    fun aFallbackHappensOnceAProcess() {
        settings = settings.copy(gpu = true)
        platform.onRun = { _, _ -> throw IOException("no") }
        start()
        assertEquals("no", awaitFailed().message)
        assertEquals(2, platform.vms.size)
    }

    @Test
    fun aDeadServiceSaysToRestartTheAppAndIsntTheGpus() {
        settings = settings.copy(gpu = true)
        platform.onRun = { _, _ -> throw VmServiceDied(RuntimeException("dead")) }
        start()
        assertTrue(awaitFailed().message.contains("Restart the app"))
        assertEquals("no fallback for it", 1, platform.vms.size)
    }

    @Test
    fun whatsMissingOnThePhoneIsSaidAndIsntTheGpus() {
        settings = settings.copy(gpu = true)
        platform.onRun = { _, _ -> throw AvfMissing("This phone's AVF has no VirtualMachine.run") }
        start()
        assertTrue(awaitFailed().message.contains("VirtualMachine.run"))
        assertEquals(1, platform.vms.size)
    }

    @Test
    fun aLinkageErrorEndsInAStateNotInTheUncaughtHandler() {
        var uncaught: Throwable? = null
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught = e }
        try {
            platform.onOpen = { throw NoSuchMethodError("android.system.virtualmachine.Gone") }
            start()
            val failed = awaitFailed()
            assertTrue(failed.message, "Gone" in failed.message)
            assertNull(uncaught)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun anyThrowFromTheSettingsEndsInAState() {
        engine.start({ error("no settings") }, console)
        assertTrue(awaitFailed().message.contains("no settings"))
    }

    @Test
    fun aStartHasNoEffectWhileUp() {
        running()
        start()
        assertEquals(1, platform.vms.size)
        assertEquals(VmState.Running, engine.state.value)
    }

    @Test
    fun theFirstLaunchIsntHeldByTheCallersThread() {
        val gate = CountDownLatch(1)
        platform.onRun = { _, _ -> gate.await() }
        start()
        assertEquals(VmState.Starting, engine.state.value)
        gate.countDown()
        awaitState { it == VmState.Running }
    }

    // When a running VM ends.

    @Test
    fun aGuestRebootBootsAgainCountingAndWithTheSettingsOfThen() {
        val first = running()
        settings = settings.copy(memoryMb = 4096)
        first.callbacks.onStopped(StopReasons.REBOOT)
        awaitVms(2)
        awaitState { it == VmState.Running }
        assertEquals(1, engine.guestReboots)
        assertEquals(4096, platform.vms.last().spec.memoryMb)
        assertTrue(logText, "rebooted" in logText)
    }

    @Test
    fun aGuestPoweroffStops() {
        running().callbacks.onStopped(StopReasons.SHUTDOWN)
        awaitState { it == VmState.Stopped }
        assertEquals(0, engine.guestReboots)
        assertEquals(1, platform.vms.size)
    }

    @Test
    fun anyOtherEndFailsWithTheLastErrorOrElseTheReasonsNameAndNumber() {
        val vm = running()
        vm.callbacks.onError(0, "the VM said why")
        vm.callbacks.onStopped(6)
        assertEquals("the VM said why", awaitFailed().message)

        val again = running()
        again.callbacks.onStopped(6)
        val failed = awaitFailed()
        assertTrue(failed.message, "CRASH" in failed.message && "6" in failed.message)
    }

    @Test
    fun aGpuBootDyingBeforeItsAgentAnswersBootsAgainWithoutIt() {
        settings = settings.copy(gpu = true)
        running().callbacks.onStopped(6)
        awaitVms(2)
        awaitState { it == VmState.Running }
        assertEquals(GpuChoice.NONE, platform.vms.last().spec.gpu)
        assertEquals("not a guest reboot", 0, engine.guestReboots)
        assertTrue(engine.launched!!.gpuRefused)
    }

    @Test
    fun aGpuBootDyingAfterItsAgentAnsweredFailsAndLaterLaunchesGoWithout() {
        settings = settings.copy(gpu = true)
        val vm = running()
        vm.answered()
        vm.callbacks.onStopped(6)
        awaitFailed()
        assertEquals(1, platform.vms.size)
        running()
        assertEquals(GpuChoice.NONE, platform.vms.last().spec.gpu)
    }

    @Test
    fun aStopOfAGpuLaunchBeforeItsAgentAnsweredRulesItOut() {
        settings = settings.copy(gpu = true)
        running()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertTrue(engine.launched!!.gpuRefused)
    }

    @Test
    fun aStopAfterItsAgentAnsweredDoesnt() {
        settings = settings.copy(gpu = true)
        running().answered()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertFalse(engine.launched!!.gpuRefused)
    }

    @Test
    fun aStatusThatSaysStoppedDoesntConfirmAStopWithNoEnd() {
        val vm = running()
        vm.onStop = {}
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        // The platform's `stop` has dropped the VM by now, so its status says stopped, whatever crosvm is doing.
        assertFalse(vm.running)
        start()
        assertTrue(awaitFailed().message.contains("still shutting down"))
        assertEquals(1, platform.vms.size)
    }

    @Test
    fun aLateEndOfAnEarlierVmReachesTheNewBootsCallbackAndChangesNothing() {
        val first = running()
        first.onStop = {}
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        first.callbacks.onStopped(1)
        val second = running()
        // The same again, now through the one slot the new boot holds.
        first.callbacks.onStopped(1)
        Thread.sleep(SETTLE_MS)
        assertEquals(VmState.Running, engine.state.value)
        assertTrue(second.running)
    }

    @Test
    fun aStopThatFindsTheVmGoneNeedsNoEnd() {
        val vm = running()
        vm.onStop = { throw IOException("VM is not running") }
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        running()
        assertEquals("no unconfirmed VM in the way", 2, platform.vms.size)
    }

    @Test
    fun aConfigThatCantBeBuiltIsntTheGpus() {
        settings = settings.copy(gpu = true)
        platform.onOpen = { throw AvfConfigFailed(IllegalStateException("no")) }
        start()
        awaitFailed()
        assertFalse(engine.launched?.gpuRefused == true)
        platform.onOpen = {}
        running()
        assertEquals(GpuChoice.GFXSTREAM, platform.vms.last().spec.gpu)
    }

    @Test
    fun aGuestThatAnswersBetweenRebootsNeverCounts() {
        val vm = running()
        vm.answered()
        var last = vm
        repeat(timings.maxSilentReboots * 3) { i ->
            last.callbacks.onStopped(StopReasons.REBOOT)
            awaitVms(i + 2)
            awaitState { it == VmState.Running }
            last = platform.vms.last()
            last.answered()
        }
        assertEquals(VmState.Running, engine.state.value)
        assertEquals(timings.maxSilentReboots * 3, engine.guestReboots)
    }

    private var clockMs = 0L

    private fun clockedEngine() = AvfEngine(phone, 0, { platform }, ram, timings.copy(now = { clockMs }, silentBootMs = 1_000, earlyDeathMs = 100))

    private fun rebootsLiving(ms: Long, dial: Boolean, times: Int = timings.maxSilentReboots + 3): AvfEngine {
        val e = clockedEngine()
        val before = platform.vms.size
        e.start({ settings }, console)
        repeat(times) { i ->
            runBlocking { withTimeout(TIMEOUT_MS) { e.state.first { it == VmState.Running || it is VmState.Failed } } }
            if (e.state.value is VmState.Failed) return e
            val vm = platform.vms.last()
            if (dial) runCatching { e.dialer!!.dial() }
            clockMs += ms
            vm.callbacks.onStopped(StopReasons.REBOOT)
            await("boot ${i + 2}") { platform.vms.size >= before + i + 2 || e.state.value is VmState.Failed }
        }
        runBlocking { withTimeout(TIMEOUT_MS) { e.state.first { it == VmState.Running || it is VmState.Failed } } }
        return e
    }

    @Test
    fun bootsThatDieWhileDialsGoUnansweredCount() {
        assertTrue(rebootsLiving(500, dial = true).state.value is VmState.Failed)
    }

    @Test
    fun aBootThatOutlivesAnAgentsLatenessDoesntCount() {
        assertEquals(VmState.Running, rebootsLiving(2_000, dial = true).state.value)
    }

    @Test
    fun aBootNobodyDialledOnlyCountsIfItEndedTooSoonForAnAgent() {
        assertEquals("behind a remote guest", VmState.Running, rebootsLiving(500, dial = false).state.value)
    }

    @Test
    fun aBootNobodyDialledThatEndedTooSoonForAnAgentCounts() {
        assertTrue(rebootsLiving(50, dial = false).state.value is VmState.Failed)
    }

    @Test
    fun anEarlierLaunchesCallbacksChangeNothing() {
        val first = running()
        first.callbacks.onStopped(StopReasons.REBOOT)
        awaitVms(2)
        awaitState { it == VmState.Running }
        first.callbacks.onStopped(6)
        first.callbacks.onStopped(StopReasons.SHUTDOWN)
        Thread.sleep(SETTLE_MS)
        assertEquals(VmState.Running, engine.state.value)
        assertEquals(2, platform.vms.size)
    }

    @Test
    fun aLateDialFromAnOldLaunchDoesntMarkANewOne() {
        settings = settings.copy(gpu = true)
        val first = running()
        val oldDialer = engine.dialer!!
        first.dial = { Stream }
        first.callbacks.onStopped(StopReasons.REBOOT)
        awaitVms(2)
        awaitState { it == VmState.Running }
        oldDialer.dial()
        platform.vms.last().callbacks.onStopped(6)
        // The new launch's agent never answered, so the GPU gets the blame and it boots again.
        awaitVms(3)
        assertEquals(GpuChoice.NONE, platform.vms.last().spec.gpu)
    }

    @Test
    fun anEndBeforeRunReturnsIsHeldUntilItHas() {
        platform.onRun = { vm, _ -> vm.callbacks.onStopped(StopReasons.SHUTDOWN) }
        start()
        awaitState { it == VmState.Stopped }
        assertNull(engine.dialer)
    }

    @Test
    fun rebootsWithNoAgentAnsweringAreBoundedAndSaySo() {
        platform.onRun = { vm, _ -> vm.callbacks.onStopped(StopReasons.REBOOT) }
        start()
        val failed = awaitFailed()
        assertTrue(failed.message, "rebooting" in failed.message)
        assertEquals(timings.maxSilentReboots + 1, platform.vms.size)
    }

    @Test
    fun onlyAVmOnAllCoresIsToldToRunOnFewer() {
        platform.onRun = { vm, _ -> vm.callbacks.onStopped(StopReasons.REBOOT) }
        for ((cpus, told) in listOf(0 to true, 1 to false)) {
            settings = settings.copy(cpus = cpus)
            start()
            assertEquals("cpus=$cpus", told, ALL_CORES_SETTING in awaitFailed().message)
        }
    }

    // forceStop.

    @Test
    fun aStopWhileARebootsLineIsWrittenMeansNoFurtherBoot() {
        // The wait outlasts the test's, so the stop lands in it however busy the machine is.
        val patient = AvfEngine(phone, 0, { platform }, ram, timings.copy(noteWaitMs = TIMEOUT_MS))
        val inLine = CountDownLatch(1)
        val stopAsked = CountDownLatch(1)
        console.listen { data, offset, count ->
            if ("rebooted" in String(data, offset, count)) {
                inLine.countDown()
                stopAsked.await()
            }
            true
        }
        patient.start({ settings }, console)
        runBlocking { withTimeout(TIMEOUT_MS) { patient.state.first { it == VmState.Running } } }
        platform.vms.last().callbacks.onStopped(StopReasons.REBOOT)
        assertTrue(inLine.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        patient.forceStop()
        stopAsked.countDown()
        runBlocking { withTimeout(TIMEOUT_MS) { patient.state.first { it == VmState.Stopped } } }
        assertEquals(1, platform.vms.size)
    }

    @Test
    fun aStopReachesStoppedAndReleasesEverything() {
        settings = settings.copy(guestRam = true)
        val vm = running()
        assertNotNull(console.input)
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertEquals(1, vm.stopCalls)
        assertNull(engine.dialer)
        assertNull(console.input)
        assertTrue(ram.released > 0)
        await("the console reader ended") { vm.consoleOut.closed }
    }

    @Test
    fun aStopThatGetsNoAnswerStillReachesStopped() {
        val vm = running()
        vm.onStop = {
            vm.running = true
        }
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertNull(engine.dialer)
    }

    @Test
    fun aPlatformThatHangsOnStopStillReachesStopped() {
        val gate = CountDownLatch(1)
        val vm = running()
        vm.onStop = { gate.await() }
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        gate.countDown()
    }

    @Test
    fun aStartAfterAnUnconfirmedStopSaysSoRatherThanRaceIt() {
        val vm = running()
        vm.onStop = { vm.running = true }
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        start()
        assertTrue(awaitFailed().message.contains("still shutting down"))
        assertEquals(1, platform.vms.size)
    }

    @Test
    fun aVmWhoseEndComesAfterAnUnconfirmedStopIsNoObstacle() {
        val vm = running()
        vm.onStop = { vm.running = true }
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        vm.callbacks.onStopped(1)
        running()
        assertEquals(2, platform.vms.size)
    }

    @Test
    fun aStopWithNoVmIsStoppedAndClearsAFailure() {
        engine.forceStop()
        assertEquals(VmState.Stopped, engine.state.value)
        File(dir, "disk.img").delete()
        start()
        awaitFailed()
        engine.forceStop()
        assertEquals(VmState.Stopped, engine.state.value)
    }

    @Test
    fun aStopDuringALaunchMeansNoVmRuns() {
        val gate = CountDownLatch(1)
        val opening = CountDownLatch(1)
        platform.onOpen = {
            opening.countDown()
            gate.await()
        }
        start()
        opening.await()
        engine.forceStop()
        gate.countDown()
        awaitState { it == VmState.Stopped }
        assertFalse(platform.vms.single().ran)
    }

    @Test
    fun aHungRunDoesntHoldAStopAndAVmThatLaterRunsIsStopped() {
        val gate = CountDownLatch(1)
        val inRun = CountDownLatch(1)
        platform.onRun = { _, _ ->
            inRun.countDown()
            gate.await()
        }
        start()
        inRun.await()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        gate.countDown()
        val vm = platform.vms.single()
        assertTrue("stopped once run returned", vm.stops.await(TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun aHungLaunchFailsWithACureAndTheNextStartDoesntPileOn() {
        val gate = CountDownLatch(1)
        platform.onRun = { _, _ -> gate.await() }
        start()
        assertTrue(awaitFailed().message.contains("Restart the app"))
        platform.onRun = { _, _ -> }
        start()
        assertTrue("still in there", engine.state.value is VmState.Failed)
        assertEquals(1, platform.vms.size)
        gate.countDown()
        await("the late VM is stopped") { platform.vms.single().stopCalls == 1 }
    }

    // The claim on the disk.

    private fun assertDiskTaken(why: String) {
        assertThrows(why, DiskBusy::class.java) { DiskLock.take(phone, "checkpoint") }
    }

    private fun takeFreeDisk() {
        DiskLock.take(phone, "checkpoint")
        DiskLock.letGo(phone, "checkpoint")
    }

    private fun awaitFreeDisk() = await("the disk is free") { runCatching { takeFreeDisk() }.isSuccess }

    @Test
    fun theDiskIsClaimedThroughAGuestReboot() {
        val taken = CopyOnWriteArrayList<Boolean>()
        platform.onOpen = { taken += runCatching { DiskLock.take(phone, "checkpoint") }.exceptionOrNull() is DiskBusy }
        val first = running()
        assertDiskTaken("running")
        val rebootSaid = CountDownLatch(1)
        console.listen { data, offset, count ->
            if ("rebooted" in String(data, offset, count)) {
                taken += runCatching { DiskLock.take(phone, "checkpoint") }.exceptionOrNull() is DiskBusy
                rebootSaid.countDown()
            }
            true
        }
        first.callbacks.onStopped(StopReasons.REBOOT)
        assertTrue(rebootSaid.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        awaitVms(2)
        awaitState { it == VmState.Running }
        assertDiskTaken("running again")
        assertEquals("at each launch, and between them", listOf(true, true, true), taken.toList())
    }

    @Test
    fun theClaimGoesBeforeStoppedShows() {
        running()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        takeFreeDisk()
        platform.onRun = { _, _ -> throw IOException("no") }
        start()
        awaitFailed()
        takeFreeDisk()
    }

    @Test
    fun anUnconfirmedStopKeepsTheClaim() {
        running().onStop = {}
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertDiskTaken("nobody heard the VM end")
        start()
        awaitFailed()
        assertDiskTaken("a start that found it there changes nothing")
    }

    @Test
    fun aLateEndFreesTheDisk() {
        val vm = running()
        vm.onStop = {}
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        vm.callbacks.onStopped(1)
        awaitFreeDisk()
    }

    @Test
    fun aDiskHeldElsewhereFailsTheLaunch() {
        DiskLock.take(phone, "checkpoint")
        start()
        assertTrue(awaitFailed().message.contains("checkpoint"))
        assertEquals(0, platform.vms.size)
        assertDiskStaysWithTheOther()
        DiskLock.letGo(phone, "checkpoint")
        running()
    }

    private fun assertDiskStaysWithTheOther() {
        assertThrows("the failed launch let go of nothing but its own", DiskBusy::class.java) { DiskLock.take(phone, "avf") }
    }

    @Test
    fun aGivenUpLaunchKeepsTheDiskTakenUntilItsVmEnds() {
        val gate = CountDownLatch(1)
        platform.onRun = { vm, _ ->
            vm.onStop = {}
            gate.await()
        }
        start()
        awaitFailed()
        assertDiskTaken("stuck in the platform")
        gate.countDown()
        val vm = platform.vms.single()
        assertTrue(vm.stops.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        // Its thread ends soon after, which says nothing of the VM.
        await("the launch's thread is done") {
            start()
            (awaitFailed().message).contains("still shutting down")
        }
        assertDiskTaken("stopped, as far as anyone asked")
        assertEquals(1, platform.vms.size)
        vm.callbacks.onStopped(1)
        awaitFreeDisk()
    }

    // Guest RAM.

    @Test
    fun guestRamBacksAllOfTheVmsMemoryAtCrosvmsBase() {
        settings = settings.copy(memoryMb = 2048, guestRam = true)
        val vm = running()
        val backing = vm.ramOnRun!!
        assertEquals(0x8000_0000L, backing.base)
        assertEquals(2048L shl 20, backing.bytes)
        assertEquals(2048, backing.memoryMb)
        assertTrue(engine.launched!!.guestRam)
        assertFalse("the balloon can't report pages of it", vm.spec.balloon)
    }

    @Test
    fun aGuestWithoutAGuiRunsOnCrosvmsRamWithTheBalloon() {
        settings = settings.copy(guestRam = true, gui = false)
        val vm = running()
        assertNull(vm.ramOnRun)
        assertEquals(0, ram.created)
        assertFalse(engine.launched!!.guestRam)
        assertTrue(vm.spec.balloon)
    }

    @Test
    fun whatALaunchGotStaysToldAfterItEnds() {
        settings = settings.copy(guestRam = true)
        running()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        assertFalse("released", ram.mapped())
        assertTrue(engine.launched!!.guestRam)
    }

    @Test
    fun audioWinsOverGuestRam() {
        settings = settings.copy(guestRam = true, audio = true)
        val vm = running()
        assertNull(vm.ramOnRun)
        assertTrue(vm.spec.audio)
        assertTrue("on crosvm's RAM the balloon works", vm.spec.balloon)
        assertEquals(0, ram.created)
    }

    @Test
    fun sharedMemoryThatCantBeMadeRunsOnCrosvmsRam() {
        settings = settings.copy(guestRam = true)
        ram.failCreate = true
        val vm = running()
        assertNull(vm.ramOnRun)
        assertFalse(engine.launched!!.guestRam)
        assertTrue(vm.spec.balloon)
    }

    @Test
    fun aPhoneWithNoWayToCarryItRunsOnCrosvmsRam() {
        settings = settings.copy(guestRam = true)
        platform.phone = FULL_PHONE.copy(rawConfigBinder = false)
        val vm = running()
        assertNull(vm.ramOnRun)
        assertEquals(0, ram.created)
    }

    @Test
    fun aFailedCarryLaunchesAgainOnCrosvmsRamAndTheGpuIsntBlamed() {
        settings = settings.copy(guestRam = true, gpu = true)
        platform.onRun = { _, backing -> if (backing != null) throw GuestRamNotCarried("the config isn't of the raw kind") }
        val vm = running()
        assertNull(vm.ramOnRun)
        assertEquals("the GPU stays", GpuChoice.GFXSTREAM, vm.spec.gpu)
        assertFalse(engine.launched!!.guestRam)
        assertFalse(engine.launched!!.gpuRefused)
        assertTrue(logText, "[The app's memory" in logText)
    }

    @Test
    fun theRefusalLastsForTheProcess() {
        settings = settings.copy(guestRam = true)
        platform.onRun = { _, backing -> if (backing != null) throw GuestRamNotCarried("no") }
        running()
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        platform.onRun = { _, _ -> }
        assertNull(running().ramOnRun)
    }

    @Test
    fun aDeadServiceWithGuestRamAlongLaunchesAgainWithoutIt() {
        settings = settings.copy(guestRam = true)
        platform.onRun = { _, backing -> if (backing != null) throw VmServiceDied(RuntimeException("dead")) }
        assertNull(running().ramOnRun)
    }

    @Test
    fun whatALaunchHeldGoesEvenWhenItFails() {
        settings = settings.copy(guestRam = true)
        platform.onRun = { _, _ -> throw IOException("no") }
        start()
        awaitFailed()
        assertEquals(ram.created, ram.released)
        assertNull(console.input)
    }

    // The console.

    @Test
    fun theConsoleReachesTheLogFromTheFirstLineAndItsInputIsThePlatforms() {
        val vm = running()
        vm.consoleOut.lines.add("hello".toByteArray())
        await("the line arrives") { "hello" in logText }
        assertSame(vm.consoleIn, console.input)
    }

    @Test
    fun aSlowTabHoldsUpNeitherCallbacksNorLifecycle() {
        val vm = running()
        val gate = CountDownLatch(1)
        console.attach { _, _, _ ->
            gate.await()
            true
        }
        vm.consoleOut.lines.add("blocked".toByteArray())
        await("the pump's in the tab") { vm.consoleOut.lines.isEmpty() }
        engine.forceStop()
        awaitState { it == VmState.Stopped }
        gate.countDown()
    }

    // Dialling.

    @Test
    fun aFailingDialIsAnIoExceptionWhateverThePlatformThrew() {
        val vm = running()
        vm.dial = { throw IOException("nothing accepts") }
        assertThrows(IOException::class.java) { engine.dialer!!.dial() }
        vm.dial = { throw IllegalStateException("not running") }
        assertThrows(IOException::class.java) { engine.dialer!!.dial() }
        vm.dial = { throw NoSuchMethodError("gone") }
        assertThrows(IOException::class.java) { engine.dialer!!.dial() }
    }

    @Test
    fun aPhoneBuiltWithoutNetworkingSaysSoOnTheConsole() {
        platform.networkBuiltIn = false
        settings = settings.copy(network = true)
        running()
        assertTrue(logText, "without networking" in logText)
    }

    @Test
    fun capabilitiesNarrowToWhatThePhoneHas() {
        platform.phone = FULL_PHONE.copy(audio = false, autoMemoryBalloon = false, rawConfigBinder = false)
        val c = engine.capabilities
        assertFalse(c.sound)
        assertFalse(c.reclaim)
        assertNull(c.guestRam)
        assertTrue(c.gpu)
    }

    @Test
    fun aPhoneThatCantBeReadSaysNothingAgainstThem() {
        platform.phone = AvfInspection.ABSENT
        assertEquals(AvfEngine.CAPABILITIES, engine.capabilities)
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 5L
        const val SETTLE_MS = 100L
    }
}
