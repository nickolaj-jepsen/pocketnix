package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.VmState
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineKnobTest {
    private val root = Files.createTempDirectory("engine-knob").toFile()
    private val store = GuestStore(root, "avf")

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun settings(debug: Boolean, engines: Set<String>) = Settings(FakeContext(root), store.active.value, KnobInputs(AppInfo("1.0", debug), engines))

    private val knob = engineKnob(store)

    @Test
    fun itsVisibleOnlyInDebugBuildsWithBothEnginesAvailable() {
        assertTrue(settings(debug = true, setOf("avf", "qemu")).visible(knob))
        assertFalse("release", settings(debug = false, setOf("avf", "qemu")).visible(knob))
        assertFalse("no QEMU", settings(debug = true, setOf("avf")).visible(knob))
        assertFalse("no AVF", settings(debug = true, setOf("qemu")).visible(knob))
    }

    @Test
    fun itWritesTheLocalRecordsEngineId() {
        val s = settings(debug = true, setOf("avf", "qemu"))
        s[knob] = "qemu"
        assertEquals("qemu", store.local.engineId)
        assertEquals("qemu", s[knob])
        assertEquals("what the list keeps", "qemu", GuestStore(root, "avf").local.engineId)
    }

    @Test
    fun itTakesOnlyTheEnginesThereAre() {
        val s = settings(debug = true, setOf("avf", "qemu"))
        assertThrows(IllegalStateException::class.java) { setKnob(s, listOf(knob), "engine", "crosvm") }
        assertEquals("avf", store.local.engineId)
        assertEquals("qemu", setKnob(s, listOf(knob), "engine", "qemu"))
    }

    private fun rig(): VmRig = VmRig(File(root, "vm").apply { mkdirs() }, NO_AGENT, setOf("avf", "qemu"))

    @Test
    fun theNextStartRunsTheEngineTheRecordNames() {
        rig().use { rig ->
            assertEquals("qemu", rig.onMain { setKnob(rig.vm.settings, rig.vm.knobs, "engine", "qemu") })
            rig.onMain { rig.vm.start() }
            rig.await("the QEMU engine") { rig.other.state.value == VmState.Running }
            assertEquals(VmState.Stopped, rig.local.state.value)
            assertEquals("qemu", rig.vm.engine.value.id)
            assertEquals("qemu", rig.vm.active.local.id)
        }
    }

    @Test
    fun aRunningEngineStaysUntilItStops() {
        rig().use { rig ->
            rig.onMain { rig.vm.start() }
            rig.await("AVF") { rig.local.state.value == VmState.Running }
            rig.onMain { setKnob(rig.vm.settings, rig.vm.knobs, "engine", "qemu") }

            assertEquals("the VM up is the one to manage", "avf", rig.vm.active.local.id)
            assertTrue(rig.onMain { rig.vm.active.anyUp() })

            rig.onMain { rig.local.forceStop() }
            rig.await("the switch") { rig.vm.active.local.id == "qemu" }
            rig.onMain { rig.vm.start() }
            rig.await("the QEMU engine") { rig.other.state.value == VmState.Running }
            assertEquals(VmState.Stopped, rig.local.state.value)
        }
    }

    @Test
    fun anEngineThisBuildDoesntHaveFallsBackToTheDefault() {
        val engines = AppEngines(listOf(FakeLocalEngine(NO_AGENT)), setOf("avf"), debug = true) { error("no SSH key here") }
        assertEquals("avf", engines.local("gone").id)
    }

    private companion object {
        val NO_AGENT = AgentDialer { throw IOException("no agent") }
    }
}
