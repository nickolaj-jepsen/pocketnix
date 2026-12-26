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
    val canNewTerminal: StateFlow<Boolean>

    /** Opens a new terminal; returns true if one opened. */
    fun newTerminal(): Boolean

    /** Switches focus to workspace [id], connecting a remote if needed. Returns true when switched. */
    fun switchWorkspace(id: String): Boolean = false

    /** Opens the full hosts management sheet. */
    fun openHosts() {}

    /** Called just before the bar's menu opens. */
    fun menuOpens()

    @Composable
    fun LauncherContent(modifier: Modifier)

    @Composable
    fun OverviewPaneContent(open: Boolean, close: () -> Unit, modifier: Modifier)

    @Composable
    fun BannerOverlayContent(modifier: Modifier)
}
