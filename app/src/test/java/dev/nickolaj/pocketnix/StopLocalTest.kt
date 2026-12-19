package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ActiveGuest.stopLocal]: it ends the VM that was up, and neither loses a start nor undoes one. */
class StopLocalTest {
    private val files = Files.createTempDirectory("stop-local").toFile()
    private val phone = RigAgent()
    private val desk = RigAgent()
    private val rig = GuestRig(files, phone.dialer)
    private var boots = 0

    init {
        rig.local.onStart = { boots++ }
    }

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        desk.close()
        files.deleteRecursively()
    }

    /** A stopLocal under way, whose ask waits for [answer]. */
    private inner class Stop {
        private val asked = CompletableDeferred<Unit>()
        private val answer = CompletableDeferred<Boolean>()
        private val done = CompletableDeferred<Unit>()
        val wasAsked get() = asked.isCompleted
        val ended get() = done.isCompleted

        init {
            rig.onHost {
                rig.launch {
                    rig.active.stopLocal {
                        asked.complete(Unit)
                        answer.await()
                    }
                    done.complete(Unit)
                }
            }
        }

        fun awaitAsked() = rig.await("the ask") { wasAsked }

        fun answer(can: Boolean) {
            rig.onHost { answer.complete(can) }
        }

        fun awaitEnd() = rig.await("the stop's end") { ended }
    }

    private fun down() = rig.onHost { rig.local.state.value = VmState.Stopped }

    private fun boot() {
        rig.onHost { rig.active.start() }
        rig.await("the link") { rig.control.link.value is ControlChannel.Link.Up }
    }

    private fun toDesk() {
        rig.onHost { rig.active.tcpExtra("127.0.0.1:${desk.port}") }
        rig.await("the remote") { desk.controlOpened.get() == 1 }
    }

    @Test
    fun aStartWaitsForItAndBootsAgain() {
        boot()
        val stop = Stop()
        stop.awaitAsked()
        assertTrue("shown as the active guest's", rig.active.stopping.value)
        rig.onHost { rig.active.start() }
        stop.answer(true)
        assertEquals(1, boots)
        assertFalse("not before it's down", stop.ended)
        down()
        stop.awaitEnd()
        rig.await("the boot after it") { rig.local.state.value == VmState.Running }
        assertEquals(2, boots)
        assertFalse(rig.active.stopping.value)
        assertEquals("no hard stop", 0, rig.local.forceStops)
    }

    @Test
    fun aSwitchToItShowsTheStopAndAStartWaits() {
        boot()
        toDesk()
        val stop = Stop()
        stop.awaitAsked()
        assertFalse("the remote isn't stopping", rig.active.stopping.value)
        rig.onHost { rig.active.activate(GuestRecord.LOCAL_ID) }
        assertTrue(rig.active.stopping.value)
        rig.onHost { rig.active.start() }
        stop.answer(true)
        down()
        stop.awaitEnd()
        rig.await("the boot after it") { boots == 2 && rig.local.state.value == VmState.Running }
        assertFalse(rig.active.stopping.value)
    }

    /** The VM ended before its agent's answer: what boots next isn't the one to stop hard. */
    @Test
    fun aStartBehindARemoteIsntStoppedInItsPlace() {
        boot()
        toDesk()
        val stop = Stop()
        stop.awaitAsked()
        down()
        assertTrue(rig.onHost { rig.active.startLocal() })
        stop.answer(false)
        stop.awaitEnd()
        rig.await("the boot after it") { boots == 2 }
        assertEquals(VmState.Running, rig.onHost { rig.local.state.value })
        assertEquals(0, rig.local.forceStops)
    }

    /** The start was asked for before this, and has its VM up by the time this sees the first one down. */
    @Test
    fun aStopUnderWayIsWaitedForAndItsNextBootLeftAlone() {
        boot()
        rig.onHost { rig.active.stop() }
        rig.onHost { rig.active.start() }
        val stop = Stop()
        rig.await("the poweroff") { "poweroff" in phone.asked }
        assertFalse(stop.ended)
        down()
        stop.awaitEnd()
        rig.await("the boot after it") { boots == 2 }
        assertEquals(VmState.Running, rig.onHost { rig.local.state.value })
        assertFalse("one poweroff is enough", stop.wasAsked)
        assertEquals(0, rig.local.forceStops)
    }

    @Test
    fun aStopOfTheRemoteInFrontLeavesItToItself() {
        boot()
        toDesk()
        val stop = Stop()
        stop.awaitAsked()
        rig.onHost { rig.active.stop() }
        rig.await("the remote's stop") { rig.active.engine.value.state.value == VmState.Stopped && !rig.active.stopping.value }
        assertFalse(stop.ended)
        assertEquals(VmState.Running, rig.local.state.value)
        stop.answer(true)
        down()
        stop.awaitEnd()
    }

    @Test
    fun aDiskHeldThenLeavesItOff() {
        boot()
        val free = CompletableDeferred<Unit>()
        var working = false
        rig.launch {
            rig.active.holdDisk(claim = false) {
                working = true
                free.await()
                true
            }
        }
        rig.await("the hold") { rig.active.diskHeld.value }
        val stop = Stop()
        assertFalse("the hold's stop is under way", stop.ended)
        down()
        stop.awaitEnd()
        rig.await("the work") { working }
        rig.onHost { free.complete(Unit) }
        rig.await("the hold's end") { !rig.active.diskHeld.value }
        assertEquals("no restart", 1, boots)
        assertFalse(stop.wasAsked)

        rig.onHost { rig.active.start() }
        assertEquals("a start after it is another matter", 2, boots)
    }

    /** Whatever the hold was for is over, and the VM was never stopped for it. */
    @Test
    fun aHoldCutShortLeavesTheStopToThis() {
        boot()
        val hold = Job()
        rig.launch { withContext(hold) { rig.active.holdDisk(claim = false) { true } } }
        rig.await("the poweroff") { "poweroff" in phone.asked }
        // Answered after the poweroff, which a cancel before its answer would turn into a hard stop.
        assertTrue(rig.onHost { rig.control.request(Wire.TYPE_HISTORY) })
        val stop = Stop()
        assertFalse(stop.wasAsked)
        rig.onHost { hold.cancel() }
        stop.awaitAsked()
        stop.answer(true)
        down()
        stop.awaitEnd()
        assertEquals(1, boots)
    }

    @Test
    fun aHardStopIsWaitedForToo() {
        boot()
        rig.local.slowToStop = true
        val stop = Stop()
        stop.answer(false)
        rig.await("the hard stop") { rig.local.forceStops == 1 }
        rig.onHost { rig.active.start() }
        assertFalse(stop.ended)
        assertTrue(rig.active.stopping.value)
        down()
        stop.awaitEnd()
        rig.await("the boot after it") { boots == 2 }
    }

    @Test
    fun aVmThatsDownIsntAsked() {
        val stop = Stop()
        stop.awaitEnd()
        assertFalse(stop.wasAsked)
        assertEquals(0, rig.local.forceStops)
    }
}
