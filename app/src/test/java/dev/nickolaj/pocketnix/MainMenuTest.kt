package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.MenuPlacement
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.TabEntry
import dev.nickolaj.pocketnix.gui.WindowTab
import dev.nickolaj.pocketnix.gui.guiMenuEntries
import dev.nickolaj.pocketnix.gui.showsApps
import dev.nickolaj.pocketnix.gui.windowTabEntry
import dev.nickolaj.pocketnix.managed.BANNER_UPDATES
import dev.nickolaj.pocketnix.managed.managedMenuEntries
import dev.nickolaj.pocketnix.terminal.TAB_NEW
import dev.nickolaj.pocketnix.terminal.terminalMenuEntries
import dev.nickolaj.pocketnix.terminal.terminalTabEntry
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

/** The ⋮ menu, the status bar and the banners, as the VM and the features contribute them in [mainUiOrder]. */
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
        apps: Boolean = false,
        windowShown: Boolean = false,
        managed: Boolean = false,
        updateAvailable: Boolean = false,
        agentUp: Boolean = true,
        endedTabs: Boolean = true,
        keepScreenOn: Boolean = false,
        composerOpen: Boolean = false,
        running: Boolean = true,
        bootMenu: Boolean = true,
        canStart: Boolean = true,
        checkpoint: String? = null
    ) = MainUi(
        scope,
        contributing(
            appMenuEntries(agentUp, running, bootMenu, canStart, checkpoint = checkpoint),
            terminalMenuEntries(endedTabs, agentUp, keepScreenOn, composerOpen),
            managedMenuEntries(managed, agentUp, updateAvailable),
            guiMenuEntries(apps, windowShown)
        ),
        mainUiOrder()
    )

    private fun MainUi.labels() = menuEntries.value.map { it.label }

    private fun MainUi.entry(label: String) = menuEntries.value.single { it.label == label }

    @Test
    fun theMenuKeepsItsOrderOnScreen() {
        assertEquals(
            listOf("Apps", "Move to its own window", "Reopen ended tabs", "Commands", "Configure", "System and updates", "Checkpoint", "Guests", "Settings", "Keep screen on", "Reboot", "Restart with boot menu", "About"),
            menu(apps = true, windowShown = true, managed = true, checkpoint = "Checkpoint").labels()
        )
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

    @Test
    fun theStatusBarHoldsUpdateThenTheComposerAndNotTheMenu() {
        val ui = menu(updateAvailable = true)
        assertEquals(listOf("Update", "Compose"), ui.statusEntries.value.map { it.label })
        assertEquals(emptyList<String>(), ui.labels().filter { it == "Update" || it == "Compose" })
        assertEquals(true, ui.statusEntries.value.all { it.placement == MenuPlacement.STATUS_BAR })
        assertEquals(listOf("Keys"), menu(composerOpen = true).statusEntries.value.map { it.label })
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

    @Test
    fun aManagedGuestWithoutGuiStillReachesTheLauncher() {
        val apps = showsApps(guiEnabled = false, listed = false, managed = true)
        assertEquals(true, "Apps" in menu(apps = apps).labels())
        assertEquals(false, showsApps(guiEnabled = false, listed = false, managed = false))
    }

    @Test
    fun keepScreenOnShowsItsState() {
        assertEquals(true, "✓ Keep screen on" in menu(keepScreenOn = true).labels())
    }

    @Test
    fun aChoiceRunsInsideTheGuard() {
        val chosen = mutableListOf<String>()
        val ui = menu()
        ui.menu { chosen += it.label }.single { it.label == "Settings" }.run()
        assertEquals(listOf("Settings"), chosen)
        ui.menu { throw IllegalStateException("boom") }.single { it.label == "Settings" }.run()
    }

    @Test
    fun aWindowFollowsItsTerminalInTheStripAndTheNewTabControlComesLast() {
        val content = object : FeatureContent {}
        fun tab(id: String) = TabEntry(id, id, content, select = {})
        val contributed = listOf(terminalTabEntry(0), terminalTabEntry(1), terminalTabEntry(2), TAB_NEW, windowTabEntry(7), windowTabEntry(8)).map(::tab)
        val strip = tabStripOrder(contributed, listOf(0 to "", 1 to "agent-1", 2 to "agent-2"), listOf(WindowTab(7, "agent-gone", "orphan"), WindowTab(8, "agent-1", "follows")))
        assertEquals(listOf(terminalTabEntry(0), terminalTabEntry(1), windowTabEntry(8), terminalTabEntry(2), windowTabEntry(7), TAB_NEW), strip.map { it.id })
    }

    @Test
    fun theBannersKeepTheirOrderOnScreen() {
        val ui = MainUi(
            scope,
            listOf(BANNER_JOBS, BANNER_UPDATES, BANNER_CHECKPOINT, BANNER_AGENT_LATE, BANNER_SERVICE_REFUSED, "forward error b", "forward error a").map { id ->
                object : NoFeatureUi() {
                    override val banners: StateFlow<List<Banner>> = MutableStateFlow(listOf(Banner(id, id)))
                }
            },
            mainUiOrder()
        )
        assertEquals(listOf("forward error b", "forward error a", BANNER_SERVICE_REFUSED, BANNER_AGENT_LATE, BANNER_CHECKPOINT, BANNER_UPDATES, BANNER_JOBS), ui.banners.value.map { it.id })
    }
}
