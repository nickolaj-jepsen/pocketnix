package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.UndoOffer
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import dev.nickolaj.pocketnix.coreui.WindowIcons
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the `:shell` windowing engine needs from the host app. */
interface ShellHost {
    val strip: StripStore

    /** Reactive flow of the focused workspace's [StripStore]; defaults to [strip]. */
    val activeStrip: StateFlow<StripStore> get() = MutableStateFlow(strip)

    /** Every known guest workspace in vertical stack order, for the overview and host switcher. */
    val workspaces: StateFlow<List<WorkspaceSummary>> get() = MutableStateFlow(emptyList())

    val icons: WindowIcons
    val shellEdges: StateFlow<Boolean>
    val dialogs: StateFlow<List<FeatureDialog>>
    val menuEntries: StateFlow<List<MenuEntry>>

    /** What the person can take back now, shown over the bar. */
    val undo: StateFlow<UndoOffer?>
    val guestName: StateFlow<String>
    val guestStatus: StateFlow<GuestStatus>

    /** There's nothing to say of the guest in front: it's a VM this phone can't run, and no machine was added yet. */
    val noHost: Boolean get() = false
    val canNewTerminal: StateFlow<Boolean>

    /** How many of the active host's terminals have ended for good, not counting one that may still run there. */
    val endedTerminals: StateFlow<Int> get() = MutableStateFlow(0)

    /** Starts every terminal of the active host that isn't running again, in its place. */
    fun startEndedTerminals() {}

    /** Closes the [endedTerminals]. */
    fun closeEndedTerminals() {}

    /** Opens a new terminal; returns true if one opened. */
    fun newTerminal(): Boolean

    /** The strip of host [id], which lives on while another host is in front; null for a host that never was. */
    fun stripOf(id: String): StripStore? = strip.takeIf { it.host == id }

    /** Brings host [id] to the front, and with [connect] connects a machine that isn't. False when that can't be now, which the person is told. */
    fun switchWorkspace(id: String, connect: Boolean = true): Boolean = false

    /** Connects host [id] if it's a machine that isn't. Starts no VM on this phone. */
    fun connect(id: String) {}

    /** Opens the full hosts management sheet. */
    fun openHosts() {}

    /** Opens the page of the host in front. */
    fun openHost() {}

    /** Called just before the bar's menu opens. */
    fun menuOpens()

    @Composable
    fun LauncherContent(modifier: Modifier)

    @Composable
    fun OverviewPaneContent(open: Boolean, close: () -> Unit, modifier: Modifier)

    @Composable
    fun BannerOverlayContent(modifier: Modifier)
}
