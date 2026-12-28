package dev.nickolaj.pocketnix.vmproc

import android.os.ParcelFileDescriptor
import dev.nickolaj.pocketnix.FakeLocalEngine
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The engine in the app's process against a real [VmHost], with no binder and no phone between them. */
class HostedEngineTest {
    private val crossing = JvmCrossing()

    /** The agent's end of each stream dialled. */
    private val agents = CopyOnWriteArrayList<AgentStream>()

    @Volatile private var dialFails: String? = null

    private val engine = HostEngine(
        crossing.handingOver {
            dialFails?.let { throw IOException(it) }
            val (guest, app) = crossing.socketPair()
            agents += crossing.stream(guest)
            crossing.stream(app)
        }
    )

    @Volatile private var host = VmHost(listOf(engine), crossing, FakeLater(), PID)
    private val port = FakePort { host }
    private val later = FakeLater()
    private val killed = CopyOnWriteArrayList<Int>()
    private val local = FakeLocalEngine(AgentDialer { throw IOException("the app's own engine") })
    private val hosted = HostedEngine(local, port, crossing, later) { killed += it }

    @Volatile private var settings = VmSettings(memoryMb = 1024, cpus = 1, network = true)
    private val console = ConsoleLog()

    private fun start() = hosted.start({ settings }, console)

    private fun adopt() = hosted.adopt({ settings }, console)

    private fun awaitState(state: VmState) = await("$state") { hosted.state.value == state }

    private fun running() {
        start()
        awaitState(VmState.Running)
    }

    private fun said(text: String) = text in String(console.snapshot())

    @Test
    fun startLeavesStoppedBeforeItReturns() {
        port.connects = false
        start()
        assertEquals(VmState.Starting, hosted.state.value)
        assertNull(hosted.dialer)
        start()
        await("the binding") { port.binds.get() == 1 }
        port.connect()
        awaitState(VmState.Running)
        assertEquals(1, engine.starts)
        assertEquals("never started", VmState.Stopped, local.state.value)
    }

    @Test
    fun whatALaunchGotIsTold() {
        engine.launched = Launched(gpu = "gfxstream", gpuAsked = true, gpuRefused = false, guestRam = true, virtioSnd = false, memoryMb = 1024, cpus = 1)
        running()
        assertEquals(engine.launched, hosted.launched)
        engine.reboot()
        await("the reboot") { hosted.guestReboots == 1 && hosted.state.value == VmState.Running }
    }

    @Test
    fun aStartThatNeverGetsToTheHostHasNothingOfTheBootBefore() {
        engine.launched = Launched(gpu = "gfxstream", gpuAsked = true, gpuRefused = false, guestRam = true, virtioSnd = false, memoryMb = 1024, cpus = 1)
        running()
        hosted.forceStop()
        awaitState(VmState.Stopped)
        port.connects = false
        start()
        assertNull(hosted.launched)
    }

    @Test
    fun aRebootReadsTheSettingsAfresh() {
        running()
        settings = settings.copy(memoryMb = 2048)
        engine.reboot()
        assertEquals(2048, engine.given.last().memoryMb)
    }

    @Test
    fun guestRamIsMappedBeforeRunningShows() {
        val memory = ParcelFileDescriptor(null as ParcelFileDescriptor?)
        crossing.shared = memory
        val stateThen = CopyOnWriteArrayList<VmState>()
        crossing.onAdopt = { stateThen += hosted.state.value }
        running()
        assertEquals(listOf(VmState.Starting), stateThen)
        val mapped = crossing.mapped!!
        assertSame(memory, mapped.memory)
        assertEquals(0x8000_0000L, mapped.base)
        assertEquals(0x4000_0000L, mapped.bytes)
        engine.reboot()
        await("the next boot's RAM") { stateThen.size == 2 && crossing.mapped != null }
        hosted.forceStop()
        awaitState(VmState.Stopped)
        assertNull(crossing.mapped)
    }

    @Test
    fun unmappableGuestRamStillRuns() {
        crossing.shared = ParcelFileDescriptor(null as ParcelFileDescriptor?)
        crossing.onAdopt = { throw UnsatisfiedLinkError("refused") }
        running()
        assertNull(crossing.mapped)
        assertNotNull(hosted.dialer)
    }

    @Test
    fun theHostsDeathIsFailedAndUnbinds() {
        crossing.shared = ParcelFileDescriptor(null as ParcelFileDescriptor?)
        running()
        port.events!!.onDown()
        awaitState(VmState.Failed(HostedEngine.DIED))
        assertEquals(1, port.unbinds.get())
        assertNull(hosted.dialer)
        assertNull(crossing.mapped)
        assertNull(console.input)
        await("the death to count") { hosted.deaths.value == 1 }
    }

    @Test
    fun aStopBeforeTheConnectionStartsNoVm() {
        port.connects = false
        start()
        await("the binding") { port.binds.get() == 1 }
        hosted.forceStop()
        awaitState(VmState.Stopped)
        assertEquals(1, port.unbinds.get())
        port.connect()
        // A later start's turn on the worker comes after the late connection's.
        port.connects = true
        running()
        assertEquals(1, engine.starts)
    }

    @Test
    fun aStopEndsTheVmAndUnbinds() {
        running()
        hosted.forceStop()
        awaitState(VmState.Stopped)
        assertEquals(VmState.Stopped, engine.state.value)
        assertEquals(1, port.unbinds.get())
        later.pass(HostedEngine.STOP_WAIT_MS)
        assertTrue("an answered stop kills nothing", killed.isEmpty())
    }

    @Test
    fun anUnansweredStopKillsTheProcess() {
        running()
        engine.hung = true
        hosted.forceStop()
        later.elapse(HostedEngine.STOP_WAIT_MS)
        assertEquals(listOf(PID), killed)
        assertEquals("until its end is heard", VmState.Running, hosted.state.value)
        port.events!!.onDown()
        awaitState(VmState.Stopped)
        assertEquals("the user's doing", 0, hosted.deaths.value)
    }

    @Test
    fun aProcessThatNeverComesIsFailed() {
        port.connects = false
        start()
        later.elapse(HostedEngine.CONNECT_MS)
        await("the failure") { hosted.state.value is VmState.Failed }
        assertEquals(1, port.unbinds.get())
        assertEquals("no VM died", 0, hosted.deaths.value)
    }

    @Test
    fun aStartThatMeetsAnEndingProcessGoesToTheNext() {
        val ending = host
        assertTrue(ending.retire())
        start()
        await("the binding to be let go") { port.unbinds.get() == 1 }
        host = VmHost(listOf(engine), crossing, FakeLater(), PID + 1)
        later.elapse(HostedEngine.AGAIN_MS)
        awaitState(VmState.Running)
        assertEquals(2, port.binds.get())
    }

    @Test
    fun aProcessLostBeforeTheStartIsBoundAgain() {
        port.connects = false
        start()
        await("the binding") { port.binds.get() == 1 }
        port.events!!.onDown()
        later.elapse(HostedEngine.AGAIN_MS)
        await("the next binding") { port.binds.get() == 2 }
        assertEquals(VmState.Starting, hosted.state.value)
        port.connect()
        awaitState(VmState.Running)
    }

    @Test
    fun aLaunchsFailureKeepsItsWords() {
        engine.startFails = IOException("no disk")
        start()
        awaitState(VmState.Failed("no disk"))
        engine.startFails = null
        running()
        engine.state.value = VmState.Failed("crosvm died")
        awaitState(VmState.Failed("crosvm died"))
        assertEquals("the process is fine", 0, hosted.deaths.value)
    }

    @Test
    fun adoptingIsStartingUntilTheHostAnswers() {
        host.start(engine.id, settings.parcel())
        engine.console.append("booted before")
        port.connects = false
        adopt()
        assertEquals(VmState.Starting, hosted.state.value)
        await("the binding") { port.binds.get() == 1 }
        assertEquals(VmState.Starting, hosted.state.value)
        port.connect()
        awaitState(VmState.Running)
        assertEquals("the VM there was", 1, engine.starts)
        await("its console") { said("booted before") }
    }

    @Test
    fun adoptingAVmThatEndedIsStopped() {
        adopt()
        awaitState(VmState.Stopped)
        assertEquals(1, port.unbinds.get())
        assertEquals(0, engine.starts)
    }

    @Test
    fun aStopWhileAdoptingIsOnlyStoppedOnceTheVmIs() {
        host.start(engine.id, settings.parcel())
        port.connects = false
        adopt()
        await("the binding") { port.binds.get() == 1 }
        hosted.forceStop()
        assertEquals("it may well run", VmState.Starting, hosted.state.value)
        port.connect()
        awaitState(VmState.Stopped)
        assertEquals(VmState.Stopped, engine.state.value)
    }

    /** The process took too long to answer, and the VM it has runs on. */
    private fun unanswered() {
        host.start(engine.id, settings.parcel())
        engine.console.append("booted before")
        port.connects = false
        adopt()
        later.elapse(HostedEngine.CONNECT_MS)
        await("the failure") { hosted.state.value is VmState.Failed }
    }

    @Test
    fun aVmThatNeverAnsweredIsOnlyStoppedOnceItIs() {
        unanswered()
        hosted.forceStop()
        assertTrue("it may well run", hosted.state.value is VmState.Failed)
        start()
        await("the binding") { port.binds.get() == 2 }
        hosted.forceStop()
        later.elapse(HostedEngine.CONNECT_MS)
        await("the next failure") { hosted.state.value is VmState.Failed }
        start()
        await("the binding after that") { port.binds.get() == 3 }
        hosted.forceStop()
        port.connect()
        awaitState(VmState.Stopped)
        assertEquals(VmState.Stopped, engine.state.value)
        assertEquals("none was started for it", 1, engine.starts)
    }

    @Test
    fun aStartFindsTheVmThatNeverAnswered() {
        unanswered()
        port.connects = true
        running()
        assertEquals("the VM there was", 1, engine.starts)
        await("its console") { said("booted before") }
    }

    @Test
    fun aDialReachesTheAgent() {
        running()
        hosted.dialer!!.dial().use { app ->
            app.output.write("hello".toByteArray())
            assertEquals("hello", String(agents.single().input.readNBytes(5)))
            agents.single().output.write("there".toByteArray())
            assertEquals("there", String(app.input.readNBytes(5)))
        }
    }

    @Test
    fun aFailedDialIsAnIOException() {
        running()
        dialFails = "the guest isn't listening"
        assertEquals(dialFails, assertThrows(IOException::class.java) { hosted.dialer!!.dial() }.message)
    }

    @Test
    fun theConsoleGoesBothWays() {
        running()
        val guest = ByteArrayOutputStream()
        engine.console.input = guest
        engine.console.append("login: ")
        await("the output") { said("login: ") }
        console.input!!.write("root\n".toByteArray())
        await("the input") { guest.toString() == "root\n" }
        hosted.forceStop()
        awaitState(VmState.Stopped)
        assertNull(console.input)
    }

    @Test
    fun aConsoleThatFellBehindIsTakenUpAgain() {
        running()
        val before = crossing.opened.toList()
        before.forEach { it.close() }
        later.elapse(HostedEngine.AGAIN_MS)
        await("a word on what's missing") { said("skipped") }
        engine.console.append("and on")
        await("the output since") { said("and on") }
        assertEquals(VmState.Running, hosted.state.value)
    }

    @Test
    fun theNoticeReachesEachProcess() {
        val notice = HostNoticeParcel().also {
            it.title = "VM booting"
            it.text = "Phone: booting"
            it.name = "Phone"
        }
        hosted.setNotice(notice)
        running()
        await("the notice") { host.notice.value == notice }
        hosted.forceStop()
        awaitState(VmState.Stopped)
        host = VmHost(listOf(engine), crossing, FakeLater(), PID)
        running()
        await("the notice there") { host.notice.value == notice }
    }

    private companion object {
        const val PID = 4242
    }
}
