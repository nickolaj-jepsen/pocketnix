package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.audio.AudioFeature
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.files.FilesFeature
import dev.nickolaj.pocketnix.forward.ForwardFeature
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.host.HostFeature
import dev.nickolaj.pocketnix.hostfs.HostFsFeature
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import java.nio.file.Files
import kotlin.reflect.KClass
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
}
