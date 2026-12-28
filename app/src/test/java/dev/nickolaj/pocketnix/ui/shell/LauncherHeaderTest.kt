package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.BANNER_AGENT_LATE
import dev.nickolaj.pocketnix.BANNER_FAILED
import dev.nickolaj.pocketnix.BANNER_HOST_KEY
import dev.nickolaj.pocketnix.BANNER_NOT_CONNECTED
import dev.nickolaj.pocketnix.BANNER_SLOW_BOOT
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Light
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.gui.AppEntry
import dev.nickolaj.pocketnix.gui.DesktopApps
import dev.nickolaj.pocketnix.gui.LaunchState
import dev.nickolaj.pocketnix.gui.SplashStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherHeaderTest {
    private val disk = Requirement("disk", satisfied = false, fix = "Push a disk image")

    private fun header(
        phase: VmPhase,
        boots: Boolean = true,
        missing: List<Requirement> = emptyList(),
        apps: DesktopApps? = DesktopApps.ON,
        guiReady: Boolean = true,
        managed: Boolean = false,
        listed: Boolean = true,
        desktopOnly: Boolean = false,
        banners: List<Banner> = emptyList(),
        openSwitch: UiAction? = UiAction("The sheet") {},
        launch: LaunchState? = null
    ) = launcherHeader(
        "laptop",
        GuestStatus(phase, boots),
        missing,
        apps,
        guiReady,
        managed,
        openSwitch,
        listed,
        desktopOnly,
        banners,
        listOfNotNull(launch).map { Opening("l1", AppEntry("foot", "Foot"), "", false, it) }
    )

    @Test
    fun aStoppedGuestCanBeStarted() {
        val h = header(VmPhase.Stopped)
        assertEquals("Stopped. Tapping an app starts it.", h.status)
        assertEquals(Light.OFF, h.light)
        assertEquals("Start", h.start)
        assertNull(h.stop)
        assertFalse(h.terminals)
    }

    @Test
    fun aMachineIsConnectedToAndNotStarted() {
        val h = header(VmPhase.Stopped, boots = false)
        assertEquals("Disconnected. Tapping an app connects.", h.status)
        assertEquals("Connect", h.start)
        assertEquals("Disconnect", header(VmPhase.Running("box"), boots = false).stop)
    }

    @Test
    fun aStartingGuestCanBeStopped() {
        for (phase in listOf(VmPhase.Starting, VmPhase.Booting, VmPhase.Lost, VmPhase.AgentLate)) {
            val h = header(phase)
            assertEquals("$phase", "Stop", h.stop)
            assertNull("$phase", h.start)
            assertFalse("$phase", h.terminals)
        }
    }

    @Test
    fun aStoppingGuestOffersNeither() {
        val h = header(VmPhase.Stopping)
        assertNull(h.start)
        assertNull(h.stop)
    }

    @Test
    fun aRunningGuestOpensTerminals() {
        val h = header(VmPhase.Running("nixos"))
        assertEquals("Running · nixos", h.status)
        assertEquals("the name is above it", "Running", header(VmPhase.Running("laptop")).status)
        assertEquals(Light.ON, h.light)
        assertEquals("Stop", h.stop)
        assertNull(h.start)
        assertTrue(h.terminals)
        assertNull(h.note)
    }

    @Test
    fun whatIsMissingTakesThePlaceOfStart() {
        for (phase in listOf(VmPhase.Stopped, VmPhase.Failed("no disk"))) {
            val h = header(phase, missing = listOf(disk), listed = false)
            assertTrue("$phase", h.needs)
            assertNull("$phase", h.start)
            assertNull("$phase", h.note)
        }
    }

    @Test
    fun whatIsMissingWaitsWhileTheGuestRuns() {
        assertFalse(header(VmPhase.Running(null), missing = listOf(disk)).needs)
    }

    @Test
    fun aFailedStartSaysWhyAndCanBeTriedAgain() {
        val h = header(VmPhase.Failed("out of memory"))
        assertEquals("the word of every surface", "Failed", h.status)
        assertEquals("out of memory", h.failure)
        assertEquals("Try again", h.start)
        assertEquals(Light.FAILED, h.light)
        assertEquals("Failed", header(VmPhase.Failed("no route"), boots = false).status)
    }

    @Test
    fun anEmptyListSaysWhenItFills() {
        for (phase in listOf(VmPhase.Stopped, VmPhase.Failed("no disk"), VmPhase.Booting)) {
            assertEquals("$phase", "No apps yet. They show here when the VM runs with desktop apps on.", header(phase, apps = null, listed = false).note)
            assertEquals("$phase", "No apps yet. They show here while you're connected, if desktop apps are on there.", header(phase, boots = false, apps = null, listed = false).note)
        }
    }

    /** Another run brings it no apps. */
    @Test
    fun aVmKnownToHaveDesktopAppsOffSaysSoWhileItIsOff() {
        for (phase in listOf(VmPhase.Stopped, VmPhase.Failed("no disk"), VmPhase.AgentLate)) {
            assertEquals("$phase", "Desktop apps are off. pocketnix.guest.gui.enable turns them on.", header(phase, apps = DesktopApps.OFF, listed = false).note)
            val managed = header(phase, apps = DesktopApps.OFF, managed = true, listed = false, openSwitch = null)
            assertEquals("$phase", "Desktop apps are off. Packages and services turns them on while the VM runs.", managed.note)
            assertNull("$phase", managed.noteAction)
        }
    }

    @Test
    fun aVmThatIsToTurnDesktopAppsOnIsntToldThatTheyAreOff() {
        for (phase in listOf(VmPhase.Stopped, VmPhase.Running("nixos"))) {
            val h = header(phase, apps = DesktopApps.COMING, guiReady = false, managed = true, listed = false)
            assertEquals("$phase", "Desktop apps aren't on yet. The VM has to finish a rebuild first.", h.note)
            assertNull("$phase: the switch is on", h.noteAction)
        }
    }

    @Test
    fun aHostThatIsUpIsntToldToStart() {
        val up = VmPhase.Running("nixos")
        assertEquals("No desktop apps are installed.", header(up, listed = false).note)
        assertEquals("the search is right there", "No desktop apps are installed. Search below to add one.", header(up, managed = true, listed = false).note)
        assertEquals("its list is on its way", "Getting the list of apps…", header(up, guiReady = false, listed = false).note)
    }

    @Test
    fun aGuestWithADesktopAloneHasNoAppsToWaitFor() {
        for (phase in listOf(VmPhase.Stopped, VmPhase.Running("nixos"))) assertNull("$phase", header(phase, listed = false, desktopOnly = true).note)
    }

    @Test
    fun aFailureIsSaidOnceAndKeepsWhatIsToDoAboutIt() {
        val h = header(VmPhase.Failed("refused"), banners = listOf(Banner(BANNER_FAILED, "refused", listOf("Try again", "Console", "Copy key").map { UiAction(it) {} }), Banner("other", "other")))
        assertEquals("refused", h.failure)
        assertEquals(listOf("Copy key"), h.failureActions.map { it.label })
        assertEquals(listOf("other"), h.banners.map { it.id })
    }

    /** Its fingerprint is in the question that Review opens. */
    @Test
    fun anUnconfirmedHostKeyIsToldByItsBannerAlone() {
        val review = Banner(BANNER_HOST_KEY, "This machine's host key needs your confirmation.", listOf(UiAction("Review") {}))
        val h = header(VmPhase.Failed("10.0.0.2's host key needs confirming: SHA256:abc"), boots = false, banners = listOf(review))
        assertNull(h.failure)
        assertEquals(listOf(review), h.banners)
        assertEquals("Try again", h.start)
    }

    @Test
    fun theConsolesPageShowsNeitherTheFailureNorTheWayToItself() {
        val late = Banner(BANNER_AGENT_LATE, "late", listOf("Console", "Boot menu").map { UiAction(it) {} })
        val shown = overConsole(listOf(Banner(BANNER_FAILED, "refused"), late))
        assertEquals(listOf(BANNER_AGENT_LATE to listOf("Boot menu")), shown.map { b -> b.id to b.actions.map { it.label } })
    }

    /** It takes the room of the first lines of the boot that the page is there to show. */
    @Test
    fun theConsolesPageHasNoNoteAboutASlowBoot() = assertEquals(emptyList<Banner>(), overConsole(listOf(Banner(BANNER_SLOW_BOOT, "slow"))))

    @Test
    fun noBannerOffersWhatThePageHasAButtonFor() {
        val h = header(VmPhase.AgentLate, banners = listOf(Banner(BANNER_AGENT_LATE, "late", listOf("Console", "Boot menu").map { UiAction(it) {} })))
        assertEquals(listOf("Boot menu"), h.banners.single().actions.map { it.label })
        val off = header(VmPhase.Stopped, boots = false, banners = listOf(Banner(BANNER_NOT_CONNECTED, "off", listOf(UiAction("Connect") {}))))
        assertEquals("Connect", off.start)
        assertEquals("the page says it all", emptyList<Banner>(), off.banners)
    }

    /** The page has no button of its own then. */
    @Test
    fun aMachineThatDoesntAnswerKeepsItsTryAgain() {
        val h = header(VmPhase.AgentLate, boots = false, banners = listOf(Banner(BANNER_AGENT_LATE, "late", listOf(UiAction("Try again") {}))))
        assertNull(h.start)
        assertEquals(listOf("Try again"), h.banners.single().actions.map { it.label })
    }

    @Test
    fun aGuestWithoutDesktopAppsSaysWhatTurnsThemOnThoughItsAppsAreKnown() {
        val up = VmPhase.Running("nixos")
        val own = header(up, apps = DesktopApps.OFF)
        assertEquals("Desktop apps are off. pocketnix.guest.gui.enable turns them on.", own.note)
        assertNull(own.noteAction)
        val machine = header(up, boots = false, apps = DesktopApps.OFF)
        assertEquals("Desktop apps are off. pocketnix.remote.gui.enable turns them on.", machine.note)
        assertNull(machine.noteAction)
        val managed = header(up, apps = DesktopApps.OFF, managed = true)
        assertEquals("Desktop apps are off.", managed.note)
        assertEquals("The sheet", managed.noteAction?.label)
    }

    @Test
    fun onlyDesktopAppsThatAreOffLeadToTheirSwitch() {
        for (h in listOf(header(VmPhase.Stopped, managed = true, listed = false), header(VmPhase.Running("nixos"), managed = true, listed = false))) assertNull(h.note, h.noteAction)
    }

    @Test
    fun aLaunchSaysHowFarItIs() {
        assertEquals(LaunchLine("l1", "Foot", SplashStatus("Starting the VM…")), header(VmPhase.Booting, launch = LaunchState.Pending).launches.single())
        assertEquals("Starting Foot…", header(VmPhase.Running("nixos"), launch = LaunchState.Started).launches.single().status.text)
    }

    @Test
    fun anAppWaitsForAGuestThatIsOffWithoutRepeatingWhyItIs() {
        for (phase in listOf(VmPhase.Stopped, VmPhase.Failed("out of memory"))) {
            assertEquals("$phase", LaunchLine("l1", "Foot", SplashStatus("Opens once the VM runs."), waits = true), header(phase, launch = LaunchState.Pending).launches.single())
            assertEquals("$phase", "Opens once you've connected.", header(phase, boots = false, launch = LaunchState.Pending).launches.single().status.text)
        }
    }

    @Test
    fun anAppThatFailedSaysSoThoughItsGuestIsOffSince() {
        val status = header(VmPhase.Stopped, launch = LaunchState.Failed(LaunchState.UNKNOWN, "")).launches.single().status
        assertEquals(SplashStatus("Foot is no longer on laptop.", failed = true), status)
    }

    @Test
    fun aFailedLaunchCanBeTriedAgain() {
        val status = header(VmPhase.Running("nixos"), launch = LaunchState.Failed(LaunchState.EXEC, "no such file")).launches.single().status
        assertTrue(status.failed)
        assertTrue(status.canRetry)
    }
}
