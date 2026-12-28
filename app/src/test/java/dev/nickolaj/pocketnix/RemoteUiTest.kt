package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.GuestConfig
import dev.nickolaj.pocketnix.agent.GuestJob
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.managed.MENU_UPDATES
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.terminalMenuEntries
import dev.nickolaj.pocketnix.ui.showsHostFolders
import java.nio.file.Files
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A remote's user reads about that machine, not about the phone's VM behind it. */
class RemoteUiTest {
    private val files = Files.createTempDirectory("remote-ui").toFile()
    private val phone = RigAgent()
    private val desk = RigAgent()
    private val rig = VmRig(files, phone.dialer)

    @After
    fun tearDown() {
        rig.close()
        phone.close()
        desk.close()
        files.deleteRecursively()
    }

    private fun toDesk() {
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${desk.port}") }
        rig.awaitUp()
    }

    private fun menuIds() = rig.vm.ui.menuEntries.value.map { it.id }

    private fun showsConsole() = rig.vm.strip.strip.value.focusedKey?.kind == WindowKind.CONSOLE

    @Test
    fun theConsoleIsThePhonesOnly() {
        // They need a notification manager, which the JVM has none of.
        rig.vm.features.requireFeature<TerminalFeature>().tabs.alerts = null
        rig.onMain { rig.vm.appUi.showConsole() }
        rig.await("the phone's console") { showsConsole() }
        toDesk()
        rig.onMain { rig.vm.appUi.showConsole() }
        assertFalse("a remote has none", rig.vm.ui.windows.any { list -> list.value.entries.any { it.key.kind == WindowKind.CONSOLE } })
        rig.onMain { rig.vm.activate(GuestRecord.LOCAL_ID) }
        rig.onMain { rig.vm.appUi.showConsole() }
        rig.await("it on the phone again") { showsConsole() }
    }

    @Test
    fun systemAndUpdatesIsThePhonesOnlyThoughTheAgentAdvertisesManaged() {
        rig.boot()
        rig.await("the local guest's entry") { MENU_UPDATES in menuIds() }
        toDesk()
        assertTrue(Protocol.FEATURES.containsKey(Wire.FEATURE_MANAGED))
        rig.await("it gone on the remote") { MENU_UPDATES !in menuIds() }
    }

    /** The notice about the VM's memory comes whichever machine is in front, whose page has none to change. */
    @Test
    fun theVmsSettingsOpenOverTheMachineInFront() {
        toDesk()
        val machine = rig.vm.active.guest.value.id
        rig.onMain {
            rig.vm.appUi.showGuests()
            rig.vm.appUi.showVmSettings()
        }
        rig.await("the VM's page, over nothing else") { rig.vm.ui.dialogs.value.map { it.id } == listOf(DIALOG_HOST) }
        assertEquals(machine, rig.vm.active.guest.value.id)
        assertEquals("nothing starts it", VmState.Stopped, rig.local.state.value)
    }

    private fun asksForJobs() = rig.vm.ui.banners.value.singleOrNull { it.id == BANNER_JOBS }

    private fun declare(vararg names: String) = rig.onMain { rig.vm.jobs.declared(names.map { GuestJob(it, charging = true, unmetered = false, intervalMs = 86_400_000, limitMs = 3_600_000) }) }

    @Test
    fun theJobsOfThePhonesGuestAskForTheirExemptionThereOnly() {
        rig.jobs.allowed = false
        declare("backup")
        rig.await("the question") { "backup" in asksForJobs()?.text.orEmpty() }
        toDesk()
        rig.await("it gone on the remote") { asksForJobs() == null }
        rig.onMain { rig.vm.activate(GuestRecord.LOCAL_ID) }
        rig.await("it back") { asksForJobs() != null }

        rig.jobs.allowed = true
        rig.onMain { rig.vm.jobs.repair() }
        rig.await("it gone once allowed") { asksForJobs() == null }
    }

    @Test
    fun aNoToTheExemptionHoldsForTheJobsThereWere() {
        rig.jobs.allowed = false
        declare("backup")
        rig.await("the question") { asksForJobs() != null }
        rig.onMain { asksForJobs()!!.actions.first { it.label == "Don't run them" }.run() }
        rig.await("the answer taken") { asksForJobs() == null }
        rig.onMain { rig.vm.jobs.repair() }
        assertEquals(null, rig.onMain { asksForJobs() })
        assertEquals("the VM's page still says it", JobRunner.Standing(listOf("backup"), JobRunner.Lack.UNRESTRICTED_BATTERY), rig.vm.jobs.standing.value)
        declare("backup", "sync")
        rig.await("the question for another") { "sync" in asksForJobs()?.text.orEmpty() }
    }

    /** The guest names them, and the banner covers the page. */
    @Test
    fun aGuestWithManyJobsLeavesRoomForTheRest() {
        val text = jobsBanner("Pixel", List(5_000) { "job-$it" }).single().text
        assertTrue("${text.length}", text.length < 400)
        assertTrue(text, text.startsWith("Pixel ") && text.endsWith("unrestricted battery use."))
    }

    @Test
    fun jobsThatMayNotKeepThePhoneAwakeAskForNothing() {
        rig.jobs.allowed = false
        declare("backup")
        rig.await("the question") { asksForJobs() != null }
        rig.onMain { rig.vm.settings[KnobRegistry.wakeLocks] = false }
        rig.await("it gone") { asksForJobs() == null }
        assertEquals("not for Android to allow", JobRunner.Lack.WAKE_LOCKS, rig.vm.jobs.standing.value.lacks)
    }

    @Test
    fun guestsIsAlwaysOnTheMenuToAddAMachineFrom() {
        rig.await("the entry") { MENU_GUESTS in menuIds() }
    }

    private val remote = EngineCapabilities.REMOTE
    private val local = AvfEngine.CAPABILITIES

    private fun banners(phase: VmPhase, capabilities: EngineCapabilities, link: RemoteSignals = RemoteSignals(), start: (() -> Unit)? = null, retry: () -> Unit = {}) = appBanners("desk", false, true, phase, capabilities, link, start = start, retry = retry)

    private fun Banner.labels() = actions.map { it.label }

    @Test
    fun aLateAgentOnARemoteGetsNoBootAdvice() {
        val b = banners(VmPhase.AgentLate, remote).single { it.id == BANNER_AGENT_LATE }
        assertEquals(listOf("Try again"), b.labels())
        assertFalse(b.text, b.text.contains("console"))
        assertEquals(listOf("Console", "Boot menu"), banners(VmPhase.AgentLate, local).single { it.id == BANNER_AGENT_LATE }.actions.map { it.label })
    }

    /** Its owner put an agent on a machine, and none in the VM. */
    @Test
    fun aVmThatDoesntAnswerIsntToldOfAsAnAgent() {
        val b = banners(VmPhase.AgentLate, local).single { it.id == BANNER_AGENT_LATE }
        assertFalse(b.text, "agent" in b.text)
        assertTrue(b.text, "console" in b.text && "boot menu" in b.text)
    }

    @Test
    fun aRefusedServiceNamesWhatMayEnd() {
        fun refused(capabilities: EngineCapabilities) = appBanners("desk", true, true, VmPhase.Running("box"), capabilities).single { it.id == BANNER_SERVICE_REFUSED }.text
        assertTrue(refused(local), "the VM" in refused(local))
        assertTrue(refused(remote), "connection" in refused(remote) && "VM" !in refused(remote))
    }

    /** A drop looks the same as an agent that never ran, and neither is "connected". */
    @Test
    fun aLateAgentNamesWhatTheDialFound() {
        val plain = banners(VmPhase.AgentLate, remote).single { it.id == BANNER_AGENT_LATE }.text
        assertFalse(plain, plain.contains("Connected"))
        assertEquals("the engine's reason", banners(VmPhase.AgentLate, remote, RemoteSignals(dialFailure = LinkFailure("the reason", "why"))).single { it.id == BANNER_AGENT_LATE }.text, "the reason")
    }

    @Test
    fun aRemoteNotConnectedSaysSoOverItsEmptyScreen() {
        assertEquals(listOf(BANNER_NOT_CONNECTED), banners(VmPhase.Stopped, remote).map { it.id })
        assertTrue("the phone's VM has its Start", banners(VmPhase.Stopped, local).isEmpty())
    }

    /** They lie over a terminal, where nothing else says whose it is. */
    @Test
    fun aMachineThatIsNotThereIsNamed() {
        for (phase in listOf(VmPhase.Stopped, VmPhase.AgentLate)) assertTrue("$phase", "desk" in banners(phase, remote).single().text)
    }

    @Test
    fun aBannerHasTheButtonForWhatItSays() {
        val pressed = ArrayList<String>()
        fun press(phase: VmPhase, label: String) = banners(phase, remote, start = { pressed += "start" }, retry = { pressed += "retry" }).single().actions.single { it.label == label }.run()
        press(VmPhase.Stopped, "Connect")
        press(VmPhase.Failed("x"), "Try again")
        press(VmPhase.AgentLate, "Try again")
        assertEquals(listOf("start", "start", "retry"), pressed)
    }

    @Test
    fun aGuestThatLacksSomethingIsNotStartedFromABanner() {
        for (phase in listOf(VmPhase.Stopped, VmPhase.Failed("x"))) assertEquals("$phase", emptyList<String>(), banners(phase, remote, start = null).single().labels())
    }

    @Test
    fun stayingAwakeIsThePhonesGuestsOnly() {
        assertTrue(KnobRegistry.rows.single { it.knob === KnobRegistry.wakeLocks }.localOnly)
    }

    @Test
    fun aPeersHostnameIsCleanedOnArrival() {
        val cfg = GuestConfig.parse(JSONObject().put("hostname", "box\u001B]0;pwn\u0007\u202E\nstate=Running"))
        assertEquals("box]0;pwnstate=Running", cfg.hostname)
    }

    /** [GuestStatusTest] has what each surface makes of this. */
    @Test
    fun theStatusSaysWhetherThePhoneBootsTheGuest() {
        assertTrue(rig.vm.status.value.boots)
        toDesk()
        rig.await("a remote's status") { !rig.vm.status.value.boots }
        rig.onMain { rig.vm.activate(GuestRecord.LOCAL_ID) }
        rig.await("the phone's again") { rig.vm.status.value.boots }
    }

    @Test
    fun aRefusedHostKeyOutlastsItsDialogInABanner() {
        val refusal = HostKeyRefusal("desk", "h", 22, null, "SHA256:x")
        val b = banners(VmPhase.Failed("needs confirming"), remote, RemoteSignals(hostKey = refusal))
        assertEquals(listOf(BANNER_HOST_KEY), b.map { it.id })
        assertEquals(listOf("Review"), b.single().actions.map { it.label })
        val changed = banners(VmPhase.Failed("changed"), remote, RemoteSignals(hostKey = refusal.copy(pinned = "SHA256:y")))
        assertTrue("it lies over a terminal: ${b + changed}", (b + changed).all { "desk" in it.text })
    }

    @Test
    fun aFailureGetsABannerThatOffersTheConsoleOnThePhone() {
        var shown = 0
        val b = appBanners("phone", false, false, VmPhase.Failed("x"), local, showConsole = { shown++ }).single()
        assertEquals("x", b.text)
        b.actions.single { it.label == "Console" }.run()
        assertEquals(1, shown)
    }

    @Test
    fun aRemotesFailureGetsABannerAndOffersTheKeyOnlyWhenItWasRefused() {
        val refused = banners(VmPhase.Failed("x"), remote, RemoteSignals(keyRefused = true)).single()
        assertEquals(BANNER_FAILED, refused.id)
        assertEquals(listOf("Copy key"), refused.actions.map { it.label })
        assertTrue("nothing else shows that it copied", refused.actions.single().copies)
        assertTrue("an unreachable machine has no use for it", banners(VmPhase.Failed("x"), remote).single().actions.isEmpty())
    }

    @Test
    fun withoutTheTerminalFeatureTheMenuHasNothingAboutOne() {
        assertEquals(emptyList<MenuEntry>(), terminalMenuEntries(endedTabs = true, agentUp = true, terminal = false))
    }

    @Test
    fun sharedFoldersFollowARemotesFeaturesMap() {
        assertTrue("a local guest's say so", showsHostFolders(SettingsPlace(local = true)))
        assertFalse("a VM that can't run", showsHostFolders(SettingsPlace(local = true, runsVms = false)))
        assertFalse("a remote not seen yet", showsHostFolders(SettingsPlace(local = false)))
        assertFalse("a remote's build leaves them out", showsHostFolders(SettingsPlace(local = false, mapOf(Wire.FEATURE_TERMINAL to 1))))
        assertTrue(showsHostFolders(SettingsPlace(local = false, mapOf(Wire.FEATURE_HOST_FS to 1))))
    }

    @Test
    fun aPortExtraIsTakenAsEitherTypeAndDefaults() {
        assertEquals(GuestStore.SSH_PORT, ControlActivity.portExtra(null))
        assertEquals(2222, ControlActivity.portExtra(2222))
        assertEquals(2222, ControlActivity.portExtra("2222"))
        assertFalse("not silently the default", GuestStore.isSshAddress("h", ControlActivity.portExtra("ssh"), "u"))
    }

    @Test
    fun statsSayGuestRamFalseWithoutALaunch() {
        val none = statsJson(JSONObject(), null)
        assertEquals(false, none.getBoolean("guestRam"))
        assertFalse(none.has("gpu"))
        val launched = statsJson(JSONObject(), Launched("gfxstream", gpuAsked = true, gpuRefused = false, guestRam = true, virtioSnd = false, memoryMb = 1024, cpus = 1))
        assertEquals(true, launched.getBoolean("guestRam"))
        assertEquals("gfxstream", launched.getString("gpu"))
    }
}
