package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.GuestConfig
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.avf.AvfEngine
import dev.nickolaj.pocketnix.managed.MENU_UPDATES
import dev.nickolaj.pocketnix.service.notificationText
import dev.nickolaj.pocketnix.service.tileLine
import dev.nickolaj.pocketnix.service.tileOpensApp
import dev.nickolaj.pocketnix.service.vmNotice
import dev.nickolaj.pocketnix.terminal.MENU_COMMANDS
import dev.nickolaj.pocketnix.terminal.MENU_KEEP_SCREEN_ON
import dev.nickolaj.pocketnix.terminal.STATUS_COMPOSER
import dev.nickolaj.pocketnix.terminal.terminalMenuEntries
import dev.nickolaj.pocketnix.terminal.terminalTabEntry
import dev.nickolaj.pocketnix.ui.showsHostFolders
import dev.nickolaj.pocketnix.ui.statusText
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
    private val console = terminalTabEntry(0)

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

    private fun tabIds() = rig.vm.ui.tabEntries.value.map { it.id }

    @Test
    fun theConsoleTabIsThePhonesOnly() {
        rig.await("the phone's console tab") { console in tabIds() }
        toDesk()
        rig.await("it gone on the remote") { console !in tabIds() }
        rig.onMain { rig.vm.activate(GuestRecord.LOCAL_ID) }
        rig.await("it back") { console in tabIds() }
    }

    @Test
    fun systemAndUpdatesIsThePhonesOnlyThoughTheAgentAdvertisesManaged() {
        rig.boot()
        rig.await("the local guest's entry") { MENU_UPDATES in menuIds() }
        toDesk()
        assertTrue(Protocol.FEATURES.containsKey(Wire.FEATURE_MANAGED))
        rig.await("it gone on the remote") { MENU_UPDATES !in menuIds() }
    }

    @Test
    fun guestsIsAlwaysOnTheMenuToAddAMachineFrom() {
        rig.await("the entry") { MENU_GUESTS in menuIds() }
    }

    private val remote = EngineCapabilities.REMOTE
    private val local = AvfEngine.CAPABILITIES

    private fun banners(phase: VmPhase, capabilities: EngineCapabilities, link: RemoteSignals = RemoteSignals()) = appBanners(false, true, phase, capabilities, link)

    @Test
    fun aLateAgentOnARemoteGetsNoBootAdvice() {
        val b = banners(VmPhase.AgentLate, remote).single { it.id == BANNER_AGENT_LATE }
        assertTrue(b.actions.isEmpty())
        assertFalse(b.text, b.text.contains("console"))
        assertEquals(listOf("Boot menu"), banners(VmPhase.AgentLate, local).single { it.id == BANNER_AGENT_LATE }.actions.map { it.label })
    }

    /** A drop looks the same as an agent that never ran, and neither is "connected". */
    @Test
    fun aLateAgentNamesWhatTheDialFound() {
        val plain = banners(VmPhase.AgentLate, remote).single { it.id == BANNER_AGENT_LATE }.text
        assertFalse(plain, plain.contains("Connected"))
        assertEquals("the engine's reason", banners(VmPhase.AgentLate, remote, RemoteSignals(dialFailure = "the reason")).single { it.id == BANNER_AGENT_LATE }.text, "the reason")
    }

    @Test
    fun aRemoteNotConnectedSaysSoOverItsEmptyScreen() {
        assertEquals(listOf(BANNER_NOT_CONNECTED), banners(VmPhase.Stopped, remote).map { it.id })
        assertTrue("the phone's VM has its Start", banners(VmPhase.Stopped, local).isEmpty())
    }

    @Test
    fun aPhoneThatCantRunItsVmOpensTheAppFromTheTile() {
        val phone = GuestRecord.Local("Phone", "avf")
        assertTrue(tileOpensApp(phone, localStartable = false))
        assertFalse(tileOpensApp(phone, localStartable = true))
        assertFalse("a remote doesn't care", tileOpensApp(GuestRecord.Remote("d", "Desk", GuestRecord.Transport.SSH, "h", 22, "u", "", null), localStartable = false))
    }

    @Test
    fun theNotificationsActionSaysDisconnectOnARemote() {
        val desk = GuestRecord.Remote("d", "Desk", GuestRecord.Transport.SSH, "h", 22, "u", "", null)
        assertEquals("Disconnect", vmNotice(desk, VmPhase.Running("box"), VmState.Stopped, "Phone").stopLabel)
        assertEquals("Stop", vmNotice(GuestRecord.Local("Phone", "avf"), VmPhase.Running("box"), VmState.Running, "Phone").stopLabel)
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

    @Test
    fun theSurfacesSayConnectingNotBootingOnARemote() {
        assertFalse(notificationText(VmPhase.AgentLate, boots = false).contains("console"))
        assertTrue(notificationText(VmPhase.AgentLate, boots = true).contains("console"))
        for (phase in listOf(VmPhase.Starting, VmPhase.Booting, VmPhase.AgentLate)) {
            assertFalse(statusText(phase, boots = false).contains("Boot"))
            assertFalse(notificationText(phase, boots = false).contains("Boot"))
        }
        assertFalse(tileLine(GuestRecord.Remote("d", "Desk", GuestRecord.Transport.SSH, "h", 22, "u", "", null), VmPhase.Booting).contains("Boot"))
    }

    @Test
    fun aRefusedHostKeyOutlastsItsDialogInABanner() {
        val refusal = HostKeyRefusal("desk", "h", 22, null, "SHA256:x")
        val b = banners(VmPhase.Failed("needs confirming"), remote, RemoteSignals(hostKey = refusal))
        assertEquals(listOf(BANNER_HOST_KEY), b.map { it.id })
        assertEquals(listOf("Review"), b.single().actions.map { it.label })
    }

    @Test
    fun aRemotesFailureGetsABannerAndOffersTheKeyOnlyWhenItWasRefused() {
        val refused = banners(VmPhase.Failed("x"), remote, RemoteSignals(keyRefused = true)).single()
        assertEquals(BANNER_REMOTE_FAILED, refused.id)
        assertEquals(listOf("Copy key"), refused.actions.map { it.label })
        assertTrue("an unreachable machine has no use for it", banners(VmPhase.Failed("x"), remote).single().actions.isEmpty())
        assertTrue("the phone's VM keeps to its status line", banners(VmPhase.Failed("x"), local).isEmpty())
    }

    @Test
    fun withoutTheTerminalFeatureOnlyWhatIsntAboutOneStays() {
        val ids = terminalMenuEntries(endedTabs = true, agentUp = true, keepScreenOn = false, composerOpen = false, terminal = false).map { it.id }
        assertEquals(listOf(MENU_KEEP_SCREEN_ON), ids)
        val all = terminalMenuEntries(endedTabs = true, agentUp = true, keepScreenOn = false, composerOpen = false).map { it.id }
        assertTrue(MENU_COMMANDS in all && STATUS_COMPOSER in all)
    }

    @Test
    fun sharedFoldersFollowARemotesFeaturesMap() {
        assertTrue("a local guest's say so", showsHostFolders(true, null))
        assertFalse("a remote not seen yet", showsHostFolders(false, null))
        assertFalse("a remote's build leaves them out", showsHostFolders(false, mapOf(Wire.FEATURE_TERMINAL to 1)))
        assertTrue(showsHostFolders(false, mapOf(Wire.FEATURE_HOST_FS to 1)))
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
        val launched = statsJson(JSONObject(), Launched("gfxstream", gpuAsked = true, gpuRefused = false, guestRam = true, virtioSnd = false))
        assertEquals(true, launched.getBoolean("guestRam"))
        assertEquals("gfxstream", launched.getString("gpu"))
    }
}
