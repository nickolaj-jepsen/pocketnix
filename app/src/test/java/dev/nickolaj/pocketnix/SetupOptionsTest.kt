package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.terminal.TAB_NEW
import dev.nickolaj.pocketnix.ui.showsRequirements
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a first screen offers: without AVF no adb, and a machine to connect to (D7). */
class SetupOptionsTest {
    private val files = Files.createTempDirectory("setup-options").toFile()
    private val phone = RigAgent()
    private val started = mutableListOf<Vm>()

    @After
    fun tearDown() {
        started.forEach { it.debugScope.cancel() }
        phone.close()
        files.deleteRecursively()
    }

    private fun VmRig.prompts(vararg ids: String): List<RequirementPrompt> {
        local.unmet = ids.toList()
        onMain { vm.readiness.check() }
        await("the prompts for ${ids.toList()}") { vm.ui.requirements.value.map { it.requirement.id }.toSet() == ids.toSet() }
        return vm.ui.requirements.value
    }

    /** The screen itself, with the real features: only the card shows, and Start stays off. */
    @Test
    fun aPhoneWithoutAvfShowsOnlyTheCard() = VmRig(files, phone.dialer, engines = emptySet()).use { rig ->
        val prompts = rig.prompts("avf.feature", "avf.grant.manage", DiskImage.REQUIREMENT)
        assertEquals("no prompt lists a fix", emptyList<String>(), prompts.map { it.text }.filter { it.isNotEmpty() })
        assertEquals("the card alone, and no setup form", listOf(rig.vm.appUi.noVmCard), prompts.mapNotNull { it.content })
        assertTrue(showsRequirements(VmPhase.Stopped, prompts.map { it.requirement }))
    }

    /** The screen on a phone with QEMU and no AVF, whose local record says avf as every record does: its engine's disk and nothing of AVF's. */
    @Test
    fun aPhoneWithQemuAndNoAvfOffersTheFormAndAMachineWithNoGrant() = VmRig(files, phone.dialer, engines = setOf("qemu")).use { rig ->
        rig.local.unmet = listOf("avf.feature", "avf.grant.manage", DiskImage.REQUIREMENT)
        rig.other.unmet = listOf(DiskImage.REQUIREMENT)
        rig.onMain { rig.vm.readiness.check() }
        rig.await("the disk's prompt") { rig.vm.ui.requirements.value.map { it.requirement.id } == listOf(DiskImage.REQUIREMENT) }
        val prompts = rig.vm.ui.requirements.value
        assertEquals("nothing listed: no grant, no adb", emptyList<String>(), prompts.map { it.text }.filter { it.isNotEmpty() })
        assertEquals("the setup form, which offers the machine itself", listOf(rig.vm.setupForm), prompts.mapNotNull { it.content })
        assertTrue(rig.vm.readiness.verdict.value is Verdict.NeedsSetup)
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

    /**
     * A Vm whose flows run as they're made, as they do on the main thread, so the first screen
     * comes before the app has finished starting: an ordering mistake there kills that flow
     * silently, which [VmRig]'s dispatcher can't show.
     */
    private fun startingVm(engines: Set<String>, vararg unmet: String, debug: Boolean = true, before: (File) -> Unit = {}): Pair<Vm, FakeLocalEngine> {
        val dir = Files.createTempDirectory(files.toPath(), "starting").toFile()
        before(dir)
        val local = FakeLocalEngine(phone.dialer).apply { this.unmet = unmet.toList() }
        val vm = Vm(FakeContext(dir), Dispatchers.Unconfined, AppEngines(listOf(local), engines, debug) { error("this test has no SSH key") })
        started += vm
        return vm to local
    }

    private fun Vm.contents() = ui.requirements.value.mapNotNull { it.content }

    private fun assertAllThere(vm: Vm) {
        val menu = vm.ui.menuEntries.value.map { it.id }
        assertTrue(menu.toString(), MENU_SETTINGS in menu && MENU_GUESTS in menu)
        assertTrue("the new-tab control", vm.ui.tabEntries.value.any { it.id == TAB_NEW })
    }

    @Test
    fun everyFirstScreenIsThereFromItsFirstPrompts() {
        startingVm(emptySet(), "avf.feature", "avf.grant.manage", DiskImage.REQUIREMENT).first.let {
            assertEquals(listOf(it.appUi.noVmCard), it.contents())
            assertAllThere(it)
        }
        startingVm(setOf("avf"), "avf.grant.manage", DiskImage.REQUIREMENT).first.let {
            assertEquals(listOf(it.setupForm), it.contents())
            assertAllThere(it)
        }
        startingVm(setOf("avf"), DiskImage.REQUIREMENT).first.let { assertEquals(listOf(it.setupForm), it.contents()) }
        startingVm(setOf("avf"), "avf.grant.manage").first.let { assertEquals(listOf(it.appUi.orConnectCard), it.contents()) }
        startingVm(setOf("avf")).first.let {
            assertEquals(emptyList<Any>(), it.contents())
            assertAllThere(it)
        }
    }

    @Test
    fun aRemoteActiveAtLaunchSaysItIsNotConnected() {
        val (vm, _) = startingVm(setOf("avf"), "avf.grant.manage") { dir ->
            val store = GuestStore(dir, "avf")
            store.put(GuestStore.sshRecord("desk.lan", 22, "me"))
            store.activate(GuestStore.idFrom("desk.lan"))
        }
        assertEquals(emptyList<Any>(), vm.contents())
        assertEquals(listOf(BANNER_NOT_CONNECTED), vm.ui.banners.value.map { it.id })
        assertAllThere(vm)
    }

    /** Plain TCP is a debug build's, so a release build's record of one says so, and has nothing to set up. */
    @Test
    fun aRemoteThisBuildCantReachSaysWhyAndOffersNoSetup() {
        val (vm, _) = startingVm(setOf("avf"), "avf.grant.manage", DiskImage.REQUIREMENT, debug = false) { dir ->
            val store = GuestStore(dir, "avf")
            val tcp = GuestStore.tcpRecord("desk.lan", 9100)
            store.put(tcp)
            store.activate(tcp.id)
        }
        val prompt = vm.ui.requirements.value.single()
        assertEquals("remote.tcp", prompt.requirement.id)
        assertEquals(prompt.requirement.fix, prompt.text)
        assertEquals(emptyList<Any>(), vm.contents())
    }

    @Test
    fun thePromptsFollowWhatsMetAfterStarting() {
        val (vm, local) = startingVm(setOf("avf"), "avf.grant.manage")
        assertEquals(1, vm.ui.requirements.value.size)
        local.unmet = emptyList()
        vm.readiness.check()
        assertEquals(emptyList<Any>(), vm.ui.requirements.value)
    }

    /** What both cards' button does, and the form's. */
    @Test
    fun connectingOpensTheFormThatAddsAMachine() = VmRig(files, phone.dialer).use { rig ->
        rig.onMain { rig.vm.appUi.addMachine() }
        rig.await("the form") { rig.vm.ui.dialogs.value.any { it.id == "app.add-machine" } }
    }
}
