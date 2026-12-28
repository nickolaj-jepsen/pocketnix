package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.gui.BANNER_MONITOR
import dev.nickolaj.pocketnix.gui.guiMenuEntries
import dev.nickolaj.pocketnix.managed.BANNER_UPDATES
import dev.nickolaj.pocketnix.managed.managedMenuEntries
import dev.nickolaj.pocketnix.terminal.MENU_REOPEN_ENDED
import dev.nickolaj.pocketnix.terminal.terminalMenuEntries
import dev.nickolaj.pocketnix.ui.MainUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** The ⋮ menu and the banners, as the VM and the features contribute them in [mainUiOrder]. */
class MainMenuTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() = scope.cancel()

    private fun contributing(vararg entries: List<MenuEntry>) = entries.map { list ->
        object : NoFeatureUi() {
            override val menuEntries: StateFlow<List<MenuEntry>> = MutableStateFlow(list)
        }
    }

    // In the feature list's order, which isn't the screen's.
    private fun menu(
        desktop: Boolean = false,
        managed: Boolean = false,
        updateAvailable: Boolean = false,
        agentUp: Boolean = true,
        endedTabs: Boolean = true,
        running: Boolean = true,
        bootMenu: Boolean = true,
        canStart: Boolean = true,
        checkpoint: String? = null
    ) = MainUi(
        scope,
        contributing(
            appMenuEntries(agentUp, running, bootMenu, canStart, checkpoint = checkpoint),
            terminalMenuEntries(endedTabs, agentUp),
            managedMenuEntries(managed, agentUp, updateAvailable),
            guiMenuEntries(desktop)
        ),
        mainUiOrder
    )

    private fun MainUi.labels() = menuEntries.value.map { it.label }

    private fun MainUi.entry(label: String) = menuEntries.value.single { it.label == label }

    @Test
    fun theMenuKeepsItsOrderOnScreen() {
        assertEquals(
            listOf("Status", "Console", "System and updates (update ready)", "Packages and services", "Checkpoint", "Desktop", "Reopen ended tabs", "Reboot", "Restart with boot menu", "Hosts", "Settings"),
            menu(desktop = true, managed = true, updateAvailable = true, checkpoint = "Checkpoint").labels()
        )
    }

    @Test
    fun onlyHostsAndSettingsAreTheAppsOwn() {
        assertEquals(listOf("Hosts", "Settings"), menu(desktop = true, managed = true, checkpoint = "Checkpoint").menuEntries.value.filter { it.appWide }.map { it.label })
    }

    /** Only the phone's own guest has a disk here, and one that's gone can still be gone back to. */
    @Test
    fun theCheckpointIsTheLocalGuestsOnceThereIsSomethingToCopyOrGoBackTo() {
        fun label(local: Boolean, disk: Boolean, at: Long?) = checkpointLabel(local, disk, at) { "14:02" }
        assertEquals("Checkpoint", label(local = true, disk = true, at = null))
        assertEquals("Checkpoint (14:02)", label(local = true, disk = true, at = 1))
        assertEquals("Checkpoint (14:02)", label(local = true, disk = false, at = 1))
        assertEquals(null, label(local = true, disk = false, at = null))
        assertEquals(null, label(local = false, disk = true, at = 1))
        assertEquals(false, menu().labels().any { "Checkpoint" in it })
    }

    @Test
    fun onlyACopyCanBeCancelledAndAFailureWaitsToBeRead() {
        var cancelled = 0
        var read = 0
        fun banners(state: Checkpoints.State) = checkpointBanners(state, { cancelled++ }, { read++ })
        val copying = banners(Checkpoints.State(work = Checkpoints.Work.Copying(34))).single()
        assertEquals(true, "34" in copying.text)
        copying.actions.single().run()
        assertEquals(1, cancelled)
        for (work in listOf(Checkpoints.Work.Stopping, Checkpoints.Work.Discarding, Checkpoints.Work.Deleting)) assertEquals(emptyList<String>(), banners(Checkpoints.State(work = work)).single().actions.map { it.label })
        val failed = banners(Checkpoints.State(failure = "no room")).single()
        assertEquals("no room", failed.text)
        failed.actions.single().run()
        assertEquals(1, read)
        assertEquals(emptyList<Banner>(), banners(Checkpoints.State()))
    }

    /** The person has the list of pages for it. */
    @Test
    fun reopenEndedTabsIsForScriptsAlone() {
        assertEquals(listOf(MENU_REOPEN_ENDED), menu(desktop = true, managed = true).menuEntries.value.filter { it.scripted }.map { it.id })
    }

    @Test
    fun reopenEndedTabsNeedsAnEndedTabAndTheAgent() {
        assertEquals(true, menu().entry("Reopen ended tabs").enabled)
        assertEquals(false, menu(endedTabs = false).entry("Reopen ended tabs").enabled)
        assertEquals(false, menu(agentUp = false).entry("Reopen ended tabs").enabled)
    }

    @Test
    fun theBootMenuEntryFollowsWhetherTheGuestRuns() {
        assertEquals(true, "Restart with boot menu" in menu().labels())
        val stopped = menu(running = false).labels()
        assertEquals(true, "Start with boot menu" in stopped)
        assertEquals(false, "Reboot" in stopped)
        assertEquals(false, "Start with boot menu" in menu(running = false, bootMenu = false).labels())
        assertEquals(false, menu(running = false, canStart = false).entry("Start with boot menu").enabled)
    }

    /** On the phone the console shows why a guest won't start, and a machine has none. */
    @Test
    fun theConsoleIsThereWhereTheEngineHasOne() {
        assertEquals(true, "Console" in menu(running = false).labels())
        assertEquals(false, "Console" in appMenuEntries(agentUp = true, running = true, bootMenu = false, canStart = true, console = false).map { it.label })
    }

    @Test
    fun theBannersKeepTheirOrderOnScreen() {
        val ui = MainUi(
            scope,
            listOf(BANNER_SLOW_BOOT, BANNER_JOBS, BANNER_NOTIFICATIONS_OFF, BANNER_UPDATES, BANNER_MONITOR, BANNER_CHECKPOINT, BANNER_AGENT_LATE, BANNER_SERVICE_REFUSED, "forward error b", "forward error a").map { id ->
                object : NoFeatureUi() {
                    override val banners: StateFlow<List<Banner>> = MutableStateFlow(listOf(Banner(id, id)))
                }
            },
            mainUiOrder
        )
        assertEquals(listOf("forward error b", "forward error a", BANNER_SERVICE_REFUSED, BANNER_AGENT_LATE, BANNER_CHECKPOINT, BANNER_MONITOR, BANNER_UPDATES, BANNER_NOTIFICATIONS_OFF, BANNER_JOBS, BANNER_SLOW_BOOT), ui.banners.value.map { it.id })
    }
}
