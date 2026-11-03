package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.ui.showsRequirements
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a first screen offers: without AVF no adb, and a machine to connect to (D7). */
class SetupOptionsTest {
    private val files = Files.createTempDirectory("setup-options").toFile()
    private val phone = RigAgent()

    @After
    fun tearDown() {
        phone.close()
        files.deleteRecursively()
    }

    private fun unmet(id: String) = Requirement(id, false, "fix $id")
    private val avf = unmet("avf.feature")
    private val grant = unmet("avf.grant.manage")
    private val disk = unmet(DiskImage.REQUIREMENT)

    private fun VmRig.prompts(vararg ids: String): List<RequirementPrompt> {
        local.unmet = ids.toList()
        onMain { vm.appUi.checkRequirements() }
        await("the prompts for ${ids.toList()}") { vm.ui.requirements.value.map { it.requirement.id }.toSet() == ids.toSet() }
        return vm.ui.requirements.value
    }

    @Test
    fun noAvfAsksForNoGrantNoDiskAndOffersAMachine() {
        val o = setupOptions(listOf(avf, grant, disk), local = true, runnable = false)
        assertEquals(emptyList<Requirement>(), o.listed)
        assertNull(o.disk)
        assertTrue(o.remote)
        assertEquals("they still keep Start off", listOf(avf, grant, disk), o.moot)
    }

    @Test
    fun withAvfTheGrantsAndTheDiskAreAskedForAndAMachineOffered() {
        val o = setupOptions(listOf(avf.copy(satisfied = true), grant, disk).filter { !it.satisfied }, local = true, runnable = true)
        assertEquals(listOf(grant), o.listed)
        assertEquals(disk, o.disk)
        assertTrue(o.remote)
    }

    @Test
    fun nothingUnmetOffersNothing() {
        assertEquals(SetupOptions(), setupOptions(emptyList(), local = true, runnable = false))
    }

    @Test
    fun aRemoteThisBuildCantReachSaysSoAndOffersNoSetup() {
        val tcp = unmet("remote.tcp")
        assertEquals(SetupOptions(listed = listOf(tcp)), setupOptions(listOf(tcp), local = false, runnable = true))
    }

    /** The screen itself, with the real features: only the card shows, and Start stays off. */
    @Test
    fun aPhoneWithoutAvfShowsOnlyTheCard() = VmRig(files, phone.dialer, engines = emptySet()).use { rig ->
        val prompts = rig.prompts("avf.feature", "avf.grant.manage", DiskImage.REQUIREMENT)
        assertEquals("no prompt lists a fix", emptyList<String>(), prompts.map { it.text }.filter { it.isNotEmpty() })
        assertEquals("the card alone, and no setup form", listOf(rig.vm.appUi.noVmCard), prompts.mapNotNull { it.content })
        assertTrue(showsRequirements(VmPhase.Stopped, prompts.map { it.requirement }))
    }

    @Test
    fun aPhoneWithAvfListsTheGrantsAndKeepsTheForm() = VmRig(files, phone.dialer).use { rig ->
        val prompts = rig.prompts("avf.grant.manage", DiskImage.REQUIREMENT)
        assertEquals(listOf("fix avf.grant.manage"), prompts.map { it.text }.filter { it.isNotEmpty() })
        assertEquals("the setup form alone: it offers the machine itself", listOf(rig.vm.setupForm), prompts.mapNotNull { it.content })
    }

    @Test
    fun grantsMissingWithADiskStillOfferAMachine() = VmRig(files, phone.dialer).use { rig ->
        val prompts = rig.prompts("avf.grant.manage")
        assertEquals(listOf(rig.vm.appUi.orConnectCard), prompts.mapNotNull { it.content })
    }

    /** On the main thread a flow runs as it's made, so the first screen's prompts come before the app has finished starting. */
    @Test
    fun theCardIsThereFromTheFirstPrompts() {
        val local = FakeLocalEngine(phone.dialer).apply { unmet = listOf("avf.feature") }
        val vm = Vm(FakeContext(files), Dispatchers.Unconfined, AppEngines(listOf(local), emptySet(), debug = true) { error("this test has no SSH key") })
        assertEquals(listOf(vm.appUi.noVmCard), vm.ui.requirements.value.mapNotNull { it.content })
        vm.debugScope.cancel()
    }

    /** What both cards' button does, and the form's. */
    @Test
    fun connectingOpensTheFormThatAddsAMachine() = VmRig(files, phone.dialer).use { rig ->
        rig.onMain { rig.vm.appUi.addMachine() }
        rig.await("the form") { rig.vm.ui.dialogs.value.any { it.id == "app.add-machine" } }
    }
}
