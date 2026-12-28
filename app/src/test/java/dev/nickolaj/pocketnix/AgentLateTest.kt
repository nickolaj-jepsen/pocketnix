package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** When the real [Vm] calls a silent agent late: by the engine that runs the guest. */
class AgentLateTest {
    private val root = Files.createTempDirectory("agent-late").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun rig(localLateMs: Long, otherLateMs: Long = HOUR_MS) = VmRig(File(root, "vm").apply { mkdirs() }, NO_AGENT, setOf("avf", "qemu"), localLateMs, otherLateMs)

    private fun VmRig.awaitLate() = await("the agent to be late") { vm.agentLate.value }

    private fun VmRig.staysOnTime() = assertNull(runBlocking { withTimeoutOrNull(WAIT_MS) { vm.agentLate.first { it } } })

    private fun VmRig.bootSilently() {
        onMain { vm.start() }
        await("the guest") { vm.state.value == VmState.Running }
    }

    @Test
    fun itsLateAfterTheEnginesTime() {
        rig(localLateMs = SHORT_MS).use { rig ->
            rig.bootSilently()
            rig.awaitLate()
            rig.await("the phase") { rig.vm.status.value.phase == VmPhase.AgentLate }
        }
    }

    @Test
    fun anEngineThatTakesLongerIsntLateMeanwhile() {
        rig(localLateMs = HOUR_MS).use { rig ->
            rig.bootSilently()
            rig.staysOnTime()
            assertEquals(VmPhase.Booting, rig.onMain { rig.vm.status.value.phase })
        }
    }

    @Test
    fun itGoesByTheEngineThatRunsTheGuestNow() {
        rig(localLateMs = HOUR_MS, otherLateMs = SHORT_MS).use { rig ->
            rig.onMain { setKnob(rig.vm.settings, rig.vm.knobs, "engine", "qemu") }
            rig.bootSilently()
            rig.awaitLate()

            rig.onMain { rig.other.forceStop() }
            rig.await("the stop") { !rig.vm.agentLate.value }
            rig.onMain { setKnob(rig.vm.settings, rig.vm.knobs, "engine", "avf") }
            rig.bootSilently()
            rig.staysOnTime()
            assertFalse(rig.vm.agentLate.value)
        }
    }

    @Test
    fun aGuestThatLosesItsAgentIsntBootingAgain() {
        val end = CountDownLatch(1)
        FakeAgent { end.await() }.use { agent ->
            VmRig(File(root, "vm").apply { mkdirs() }, agent.dialer).use { rig ->
                rig.boot()
                agent.close()
                end.countDown()
                rig.await("the loss") { rig.vm.status.value.phase == VmPhase.Lost }

                rig.onMain { rig.local.forceStop() }
                rig.await("the stop") { rig.vm.status.value.phase == VmPhase.Stopped }
                rig.bootSilently()
                rig.await("the next boot") { rig.vm.status.value.phase == VmPhase.Booting }
            }
        }
    }

    /** All a busy main thread sees of it is a link that is down. */
    @Test
    fun anAgentThatCameAndWentUnseenIsLostToo() {
        val (held, gone) = CountDownLatch(1) to CountDownLatch(1)
        val dials = AtomicInteger()
        lateinit var rig: VmRig
        FakeAgent {}.use { agent ->
            val once = AgentDialer {
                if (dials.getAndIncrement() > 0) {
                    gone.countDown()
                    throw IOException("gone")
                }
                thread(isDaemon = true) {
                    rig.onMain {
                        held.countDown()
                        gone.await()
                    }
                }
                held.await()
                agent.dialer.dial()
            }
            rig = VmRig(File(root, "vm").apply { mkdirs() }, once)
            rig.use {
                rig.bootSilently()
                rig.await("the loss") { rig.vm.status.value.phase == VmPhase.Lost }
            }
        }
    }

    private companion object {
        val NO_AGENT = AgentDialer { throw IOException("no agent") }
        const val SHORT_MS = 20L
        const val WAIT_MS = 300L
        const val HOUR_MS = 3_600_000L
    }
}
