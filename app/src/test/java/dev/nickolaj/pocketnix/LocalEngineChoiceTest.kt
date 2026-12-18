package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.qemu.QemuEngine
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What runs the local guest, whichever engine its record names, and what the first screen and the tile make of that (D7, D13). */
class LocalEngineChoiceTest {
    private val root = Files.createTempDirectory("local-engine").toFile()

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun rig(vararg engines: String, qemuLateMs: Long = VmEngine.AGENT_LATE_MS) = VmRig(root, NO_AGENT, engines.toSet(), otherLateMs = qemuLateMs)

    private fun VmRig.recordEngine() = JSONObject(File(root, "guests.json").readText()).getJSONArray("guests").getJSONObject(0).getString("engine")

    @Test
    fun aRecordNamingAvfOnAPhoneWithoutItRunsQemuAndStaysAsItIs() = rig("qemu").use { rig ->
        assertEquals("qemu", rig.vm.engine.value.id)
        rig.onMain { rig.vm.start() }
        rig.await("QEMU") { rig.other.state.value == VmState.Running }
        assertEquals(VmState.Stopped, rig.local.state.value)
        assertEquals("avf", rig.recordEngine())
    }

    @Test
    fun aPhoneWithAvfKeepsItsEngineThroughAnUpgrade() {
        // What a phone's list holds from before there was a choice.
        File(root, "guests.json").writeText("""{"version":1,"active":"local","guests":[{"id":"local","name":"Phone","kind":"local","engine":"avf"}]}""")
        rig("avf", "qemu").use { rig ->
            assertEquals("avf", rig.vm.engine.value.id)
            rig.onMain { rig.vm.start() }
            rig.await("AVF") { rig.local.state.value == VmState.Running }
            assertEquals("avf", rig.recordEngine())
        }
    }

    @Test
    fun aPhoneThatCanRunNoneGetsTheNamedEngineWhoseRequirementsSayWhy() = rig().use { rig ->
        assertEquals("avf", rig.vm.engine.value.id)
        rig.local.unmet = listOf("avf.feature")
        assertEquals(listOf("avf.feature"), (rig.onMain { rig.vm.readiness.check() } as Verdict.CantRunHere).unmet.map { it.id })
    }

    @Test
    fun aRecordNamingQemuOnAPhoneWithOnlyAvfRunsAvf() {
        GuestStore(root, "avf").let { it.put(it.local.copy(engineId = "qemu")) }
        rig("avf").use { rig -> assertEquals("avf", rig.vm.engine.value.id) }
    }

    @Test
    fun forceNoAvfHidesAvfAndComesBack() = rig("avf", "qemu").use { rig ->
        rig.local.unmet = listOf("avf.grant.manage", DiskImage.REQUIREMENT)
        rig.other.unmet = listOf(DiskImage.REQUIREMENT)
        rig.onMain { rig.vm.readiness.check() }
        rig.await("AVF's grants") { rig.vm.ui.requirements.value.any { it.requirement.id == "avf.grant.manage" } }

        rig.onMain { setKnob(rig.vm.settings, rig.vm.knobs, "forceNoAvf", "true") }
        rig.await("the grants gone") { rig.vm.ui.requirements.value.map { it.requirement.id } == listOf(DiskImage.REQUIREMENT) }
        assertEquals("qemu", rig.vm.engine.value.id)
        assertFalse("the engine knob's choice is gone", rig.vm.settings.visible(rig.vm.knobs.first { it.id == "engine" }))
        assertEquals("avf", rig.recordEngine())

        rig.onMain { setKnob(rig.vm.settings, rig.vm.knobs, "forceNoAvf", "false") }
        rig.await("the grants back") { rig.vm.ui.requirements.value.any { it.requirement.id == "avf.grant.manage" } }
        assertEquals("avf", rig.vm.engine.value.id)
        assertTrue(rig.vm.settings.visible(rig.vm.knobs.first { it.id == "engine" }))
    }

    @Test
    fun aStartRightAfterForceNoAvfUsesQemu() = rig("avf", "qemu").use { rig ->
        rig.onMain {
            setKnob(rig.vm.settings, rig.vm.knobs, "forceNoAvf", "true")
            rig.vm.start()
        }
        rig.await("QEMU") { rig.other.state.value == VmState.Running }
        assertEquals(VmState.Stopped, rig.local.state.value)
    }

    @Test
    fun anEngineThatsUpStaysThroughForceNoAvfUntilItStops() = rig("avf", "qemu").use { rig ->
        rig.onMain { rig.vm.start() }
        rig.await("AVF") { rig.local.state.value == VmState.Running }
        rig.onMain { setKnob(rig.vm.settings, rig.vm.knobs, "forceNoAvf", "true") }
        rig.await("the knob seen") { rig.vm.settings[KnobRegistry.forceNoAvf] }
        assertEquals("avf", rig.onMain { rig.vm.engine.value.id })
        assertEquals("avf", rig.onMain { rig.vm.active.local.id })
        assertEquals("its tile can stop it", Verdict.Ready, rig.onMain { rig.vm.readiness.check() })

        rig.onMain { rig.local.forceStop() }
        rig.onMain { rig.vm.start() }
        rig.await("QEMU") { rig.other.state.value == VmState.Running }
    }

    @Test
    fun forceNoAvfIsOnlyADebugKnob() {
        val settings = Settings(FakeContext(root), GuestStore(root, "avf").active.value, KnobInputs(AppInfo("1.0", false), setOf("avf", "qemu")))
        assertFalse(settings.visible(KnobRegistry.forceNoAvf))
        assertFalse(settings[KnobRegistry.forceNoAvf])
    }

    @Test
    fun onlyWhatHasNothingLeftToSetUpIsReady() = rig("qemu").use { rig ->
        rig.other.unmet = listOf(DiskImage.REQUIREMENT)
        assertTrue("no disk yet: the app's first screen sets it up", rig.onMain { rig.vm.readiness.check() } is Verdict.NeedsSetup)
        rig.other.unmet = emptyList()
        assertEquals(Verdict.Ready, rig.onMain { rig.vm.readiness.check() })
    }

    @Test
    fun aSlowEnginesFirstRunSaysWhatItTakes() = rig("qemu", qemuLateMs = LATE).use { rig ->
        assertNotNull(rig.onMain { rig.vm.appUi.setupNote() })
    }

    @Test
    fun hardwareVirtualisationHasNoSuchNote() = rig("avf").use { rig ->
        assertNull(rig.onMain { rig.vm.appUi.setupNote() })
    }

    private fun banners(phase: VmPhase, slowBoot: Boolean) = appBanners(false, true, phase, QemuEngine.CAPABILITIES, slowBoot = slowBoot).map { it.id }

    @Test
    fun aSlowBootSaysSoUntilTheAgentAnswers() {
        assertTrue(BANNER_SLOW_BOOT in banners(VmPhase.Starting, slowBoot = true))
        assertTrue(BANNER_SLOW_BOOT in banners(VmPhase.Booting, slowBoot = true))
        assertFalse(BANNER_SLOW_BOOT in banners(VmPhase.Running("guest"), slowBoot = true))
        assertFalse(BANNER_SLOW_BOOT in banners(VmPhase.Booting, slowBoot = false))
    }

    @Test
    fun aLateAgentUnderQemuStillOffersTheBootMenuAndOnlyThat() {
        val late = appBanners(false, true, VmPhase.AgentLate, QemuEngine.CAPABILITIES, slowBoot = true)
        assertEquals(listOf(BANNER_AGENT_LATE), late.map { it.id })
        assertEquals(listOf("Boot menu"), late.single().actions.map { it.label })
    }

    @Test
    fun onlyAnEngineThatBootsCountsAsSlowToBoot() = rig("qemu", qemuLateMs = LATE).use { rig ->
        assertTrue(slowToBoot(rig.other))
        assertFalse(slowToBoot(rig.local))
    }

    private companion object {
        const val LATE = 600_000L
        val NO_AGENT = AgentDialer { throw IOException("no agent") }
    }
}
