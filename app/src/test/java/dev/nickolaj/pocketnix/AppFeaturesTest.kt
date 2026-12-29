package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.audio.AudioFeature
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.files.FilesFeature
import dev.nickolaj.pocketnix.forward.ForwardFeature
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.host.HostFeature
import dev.nickolaj.pocketnix.hostfs.HostFsFeature
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.TerminalUi
import dev.nickolaj.pocketnix.terminal.termux.TermuxModel
import java.nio.file.Files
import kotlin.reflect.KClass
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the rest of the app and the CLI count on from the real [Vm] and its feature list. */
class AppFeaturesTest {
    private val root = Files.createTempDirectory("app-features").toFile()
    private val phone = RigAgent()
    private val rig = VmRig(root, phone.dialer)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        root.deleteRecursively()
    }

    /** `requireFeature` throws for what isn't listed, and a tap on a notification would then kill the VM. */
    @Test
    fun theAppListsEveryFeature() {
        val features = rig.vm.features
        val classes: List<KClass<out Feature>> = listOf(
            AudioFeature::class,
            ClipboardFeature::class,
            FilesFeature::class,
            ForwardFeature::class,
            GuiFeature::class,
            HostFeature::class,
            HostFsFeature::class,
            ManagedFeature::class,
            NotifyFeature::class,
            TerminalFeature::class
        )
        for (c in classes) assertNotNull(c.simpleName, features.feature(c))
    }

    /** The CLI reads these (`vmStateField`, `vmPhaseRunning`, `guiUp`): a reworded line reads as a VM that's down. */
    @Test
    fun theDumpKeepsTheLinesTheCliReads() {
        fun dump() = rig.onMain { rig.vm.debugDump(null, 1) }
        assertEquals("Stopped", Regex("^state=(\\w+)").find(dump().first())?.groupValues?.get(1))

        rig.boot()
        rig.await("the phase") { rig.vm.status.value.phase is VmPhase.Running }

        val running = dump()
        assertEquals("Running", Regex("^state=(\\w+)").find(running.first())?.groupValues?.get(1))
        assertTrue(running.first(), Regex("^state=\\S+ phase=Running").containsMatchIn(running.first()))
        assertTrue(running.toString(), "vm process=app" in running)
        assertTrue(running.toString(), running.any { Regex("^gui connected=(true|false) ready=(true|false)").containsMatchIn(it) })
    }

    /** Loses the streams of the active guest's terminals, once one runs there, and waits for their end, which the JVM's Handler never delivers. */
    private fun loseTerminals() {
        // Its notifications need a manager, which the JVM has none of.
        val tabs = rig.vm.features.requireFeature<TerminalFeature>().tabs.apply { alerts = null }
        fun ptys() = tabs.all().filter { it.kind is Tab.Kind.Pty }
        rig.await("a terminal") { ptys().any { it.agentId.isNotEmpty() } }
        rig.onMain { tabs.disconnectAll() }
        rig.await("the terminals' end") { ptys().onEach { (it.model as TermuxModel).drainOutput() }.all { it.ended } }
    }

    @Test
    fun aStopAsksAboutATerminalWhoseStreamWasLost() {
        rig.boot()
        loseTerminals()
        assertNotNull(rig.onMain { rig.vm.stopQuestion() })
        rig.onMain { rig.local.state.value = VmState.Stopped }
        rig.await("the stop") { rig.vm.stopQuestion() == null }
    }

    /** The next start may be hours later, and for something else. */
    @Test
    fun aTerminalAskedForIsNoLongerOnceItsHostIsStopped() {
        val terminal = rig.vm.features.requireFeature<TerminalFeature>()
        rig.boot()
        loseTerminals()
        val asked = checkNotNull(rig.onMain { terminal.openTab(command = "/bin/deploy") })
        loseTerminals()
        rig.onMain { rig.local.state.value = VmState.Stopped }
        rig.await("its end") { asked.over }
        rig.onMain {
            (terminal.ui as TerminalUi).reopen(asked.id)
            assertEquals("the VM starts for it", VmState.Running, rig.local.state.value)
            rig.vm.stop()
        }
        rig.await("the stop") { rig.local.state.value == VmState.Stopped }
        val before = phone.tabsOpened.get()
        rig.boot()
        rig.await("a terminal") { phone.tabsOpened.get() > before }
        assertFalse(asked.model.running)
    }

    /** It goes on there whether this disconnects or not. */
    @Test
    fun aDisconnectDoesNotAskAboutATerminalWhoseStreamWasLost() {
        val desk = RigAgent()
        try {
            rig.vm.features.requireFeature<TerminalFeature>().tabs.alerts = null
            rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
            rig.awaitUp()
            loseTerminals()
            assertNull(rig.onMain { rig.vm.stopQuestion() })
        } finally {
            desk.close()
        }
    }
}
