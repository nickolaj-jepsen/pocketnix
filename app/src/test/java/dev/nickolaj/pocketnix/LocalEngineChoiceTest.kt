package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.qemu.QemuEngine
import dev.nickolaj.pocketnix.vmproc.HostedVm
import dev.nickolaj.pocketnix.vmproc.await
import dev.nickolaj.pocketnix.vmproc.parcel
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
    fun aVmThePhoneCantRunIsAHostOnlyWhileItsInFront() = rig().use { rig ->
        rig.local.unmet = listOf("avf.feature")
        rig.onMain { rig.vm.readiness.check() }
        fun hosts() = rig.vm.workspaces.value.map { it.id }
        rig.await("the verdict") { rig.vm.noHost.value }
        assertEquals("in front", listOf(GuestRecord.LOCAL_ID), hosts())

        val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "127.0.0.1", 1, "", "", null)
        rig.onMain { rig.vm.active.add(desk) }
        rig.await("a machine beside it") { hosts() == listOf(GuestRecord.LOCAL_ID, "desk") && !rig.vm.noHost.value }
        rig.onMain { rig.vm.activate("desk", connect = false) }
        rig.await("the machine alone") { hosts() == listOf("desk") && rig.vm.hosts.value.map { it.id } == listOf("desk") }
        assertEquals("nothing to tell it from", emptyMap<String, String>(), rig.vm.hostNames.value)

        rig.onMain { rig.vm.active.remove("desk") }
        rig.await("back on the VM") { hosts() == listOf(GuestRecord.LOCAL_ID) && rig.vm.noHost.value }
    }

    /** The VM's page would only say that this phone can't run one. */
    @Test
    fun removingTheMachineInFrontLeadsToAnotherOneWhereNoVmCanRun() = rig().use { rig ->
        rig.local.unmet = listOf("avf.feature")
        fun remove(id: String) = rig.onMain { rig.vm.active.remove(id) }
        fun front() = rig.vm.active.guest.value.id
        rig.onMain {
            rig.vm.readiness.check()
            for (id in listOf("desk", "lab")) rig.vm.active.add(GuestRecord.Remote(id, id, GuestRecord.Transport.TCP, "127.0.0.1", 1, "", "", null))
            rig.vm.activate("desk", connect = false)
        }
        assertTrue(remove("desk"))
        assertEquals("lab", front())
        assertEquals("which isn't connected to for it", VmState.Stopped, rig.vm.state.value)
        assertTrue(remove("lab"))
        assertEquals("with no other left", GuestRecord.LOCAL_ID, front())
    }

    /** One that is only dialled is up as well. */
    @Test
    fun removingTheMachineInFrontLeadsToOneThatIsConnected() = RigAgent().use { agent ->
        rig().use { rig ->
            rig.local.unmet = listOf("avf.feature")
            rig.onMain {
                rig.vm.readiness.check()
                for ((id, port) in listOf("desk" to 1, "away" to 1, "lab" to agent.port)) rig.vm.active.add(GuestRecord.Remote(id, id, GuestRecord.Transport.TCP, "127.0.0.1", port, "", "", null))
                rig.vm.activate("away")
                rig.vm.activate("lab")
            }
            rig.awaitUp()
            rig.onMain {
                rig.vm.activate("desk", connect = false)
                rig.vm.active.remove("desk")
            }
            assertEquals("lab", rig.vm.active.guest.value.id)
        }
    }

    /** Any app can ask for its page. */
    @Test
    fun aVmThePhoneCantRunHasNoSettingsToOpen() = rig().use { rig ->
        rig.local.unmet = listOf("avf.feature")
        rig.onMain {
            rig.vm.readiness.checkLocal()
            rig.vm.appUi.showGuests()
            assertFalse(rig.vm.appUi.showVmSettings())
        }
        rig.await("what was open") { rig.vm.ui.dialogs.value.map { it.id } == listOf(MENU_GUESTS) }
    }

    @Test
    fun aVmThePhoneCanRunStaysAHostWhileItsNotSetUp() = rig("avf").use { rig ->
        rig.local.unmet = listOf("avf.grant.manage", DiskImage.REQUIREMENT)
        rig.onMain {
            rig.vm.active.add(GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "127.0.0.1", 1, "", "", null))
            rig.vm.activate("desk", connect = false)
            rig.vm.readiness.check()
        }
        rig.await("both") { rig.vm.workspaces.value.map { it.id to it.status.short } == listOf(GuestRecord.LOCAL_ID to "Not set up", "desk" to "Disconnected") }
        assertFalse(rig.vm.noHost.value)
        assertEquals("Desk", rig.vm.hostNames.value["desk"])
        assertEquals(setOf(GuestRecord.LOCAL_ID, "desk"), rig.vm.hostNames.value.keys)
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

    private val avf = HostedVm("avf")
    private val qemu = HostedVm("qemu")

    /** The disk's holder in another process, as its lock says. */
    @Volatile private var holder: String? = null

    /** A phone whose local VMs can have a process of their own. */
    private fun hostingRig() = VmRig(root, NO_AGENT, setOf("avf", "qemu"), hosted = listOf(avf.hosted, qemu.hosted), diskHeldElsewhere = { holder })

    private fun VmRig.vmProcess(on: Boolean) = onMain { setKnob(vm.settings, vm.knobs, "vmProcess", "$on") }

    /** Whether [VmRig]'s dump says the VM has its own process. */
    private fun VmRig.saysOwnProcess() = "vm process=own" in onMain { vm.debugDump(null, 1) }

    @Test
    fun theKnobOffRunsInTheAppsProcess() = hostingRig().use { rig ->
        rig.onMain { rig.vm.start() }
        rig.await("the VM") { rig.local.state.value == VmState.Running }
        assertEquals(0, avf.port.binds.get())
        assertFalse(rig.saysOwnProcess())
    }

    @Test
    fun theKnobOnRunsInItsOwn() = hostingRig().use { rig ->
        rig.vmProcess(true)
        rig.onMain { rig.vm.start() }
        rig.await("the VM") { rig.vm.state.value == VmState.Running }
        assertEquals(VmState.Running, avf.engine.state.value)
        assertEquals("never in the app's", VmState.Stopped, rig.local.state.value)
        assertTrue(rig.saysOwnProcess())
    }

    @Test
    fun theKnobWaitsForTheNextStart() = hostingRig().use { rig ->
        rig.onMain { rig.vm.start() }
        rig.await("the VM") { rig.vm.state.value == VmState.Running }
        rig.vmProcess(true)
        assertFalse(rig.saysOwnProcess())
        rig.onMain { rig.local.forceStop() }
        rig.onMain { rig.vm.start() }
        rig.await("the VM in its own process") { avf.engine.state.value == VmState.Running }

        rig.vmProcess(false)
        assertTrue("until it stops", rig.saysOwnProcess())
        rig.await("the app to know it runs") { rig.vm.state.value == VmState.Running }
        rig.onMain { avf.hosted.forceStop() }
        rig.await("its stop") { avf.hosted.state.value == VmState.Stopped }
        rig.onMain { rig.vm.start() }
        rig.await("the VM back in the app's") { rig.local.state.value == VmState.Running }
        assertEquals(1, avf.engine.starts)
    }

    /** The app's process starts while the VM's runs on, with a knob, a record and a phone that all say otherwise. */
    @Test
    fun aDiskHeldElsewhereIsAdoptedWhateverTheKnobSays() {
        qemu.host.start("qemu", VmSettings(memoryMb = 1024, cpus = 1, network = true).parcel())
        qemu.port.connects = false
        holder = "qemu"
        hostingRig().use { rig ->
            assertEquals("not known yet, so not Stopped", VmState.Starting, rig.vm.state.value)
            assertEquals("qemu", rig.vm.engine.value.id)
            await("the binding") { qemu.port.binds.get() == 1 }
            qemu.port.connect()
            rig.await("the VM there was") { rig.vm.state.value == VmState.Running }
            assertEquals(1, qemu.engine.starts)

            rig.onMain { qemu.hosted.forceStop() }
            rig.await("its stop") { rig.vm.state.value == VmState.Stopped }
            assertEquals("the disk's holder is the engine, until it lets go", "qemu", rig.onMain { rig.vm.active.local.id })
            assertEquals("and isn't adopted again", VmState.Stopped, rig.onMain { rig.vm.active.local.state.value })
            holder = null
            rig.onMain { rig.vm.start() }
            rig.await("AVF in the app's process") { rig.local.state.value == VmState.Running }
        }
    }

    @Test
    fun aHolderThatIsNoEngineIsNeverAdopted() {
        for (other in listOf("", "checkpoint")) {
            holder = other
            hostingRig().use { rig ->
                assertEquals(VmState.Stopped, rig.vm.state.value)
                assertFalse("'$other'", rig.saysOwnProcess())
            }
        }
        assertEquals(0, avf.port.binds.get() + qemu.port.binds.get())
    }

    @Test
    fun vmProcessIsOnlyADebugKnob() {
        val context = FakeContext(root)
        val settings = Settings(context, GuestStore(root, "avf").active.value, KnobInputs(AppInfo("1.0", false), setOf("avf")))
        // As a debug build may have left it.
        settings[KnobRegistry.vmProcess] = true
        assertFalse(settings.visible(KnobRegistry.vmProcess))
        assertFalse(settings[KnobRegistry.vmProcess])
        assertFalse(vmProcessKnob(context, debug = false)())
        assertTrue(vmProcessKnob(context, debug = true)())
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

    private fun banners(phase: VmPhase, slowBoot: Boolean) = appBanners("phone", false, true, phase, QemuEngine.CAPABILITIES, slowBoot = slowBoot).map { it.id }

    @Test
    fun aSlowBootSaysSoUntilTheAgentAnswers() {
        assertTrue(BANNER_SLOW_BOOT in banners(VmPhase.Starting, slowBoot = true))
        assertTrue(BANNER_SLOW_BOOT in banners(VmPhase.Booting, slowBoot = true))
        assertFalse(BANNER_SLOW_BOOT in banners(VmPhase.Running("guest"), slowBoot = true))
        assertFalse(BANNER_SLOW_BOOT in banners(VmPhase.Booting, slowBoot = false))
    }

    @Test
    fun aLateAgentUnderQemuStillOffersTheConsoleAndTheBootMenuAndOnlyThose() {
        val late = appBanners("phone", false, true, VmPhase.AgentLate, QemuEngine.CAPABILITIES, slowBoot = true)
        assertEquals(listOf(BANNER_AGENT_LATE), late.map { it.id })
        assertEquals(listOf("Console", "Boot menu"), late.single().actions.map { it.label })
    }

    /** Going back works without the guest, whatever keeps it from answering. */
    @Test
    fun aLateAgentOffersTheCheckpointThereIs() {
        val late = appBanners("phone", false, true, VmPhase.AgentLate, QemuEngine.CAPABILITIES, checkpoint = {})
        assertEquals(listOf("Console", "Boot menu", "Checkpoint"), late.single().actions.map { it.label })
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
