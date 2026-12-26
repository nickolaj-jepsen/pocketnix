package dev.nickolaj.pocketnix.ui.shell

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.UndoOffer
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.WindowIcons
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.GuiWindowIcons
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Connects `:shell`'s [ShellRoot] to [vm] and the app's feature UI contributions. */
internal class AppShellHost(private val vm: Vm, scope: CoroutineScope, icons: WindowIcons) : ShellHost {
    private val terminal: TerminalFeature = vm.features.requireFeature()

    override val strip: StripStore get() = vm.strip
    override val icons: WindowIcons = icons
    override val shellEdges: StateFlow<Boolean> = vm.settings.flow(KnobRegistry.shellEdges)
    override val dialogs: StateFlow<List<FeatureDialog>> get() = vm.ui.dialogs
    override val menuEntries: StateFlow<List<MenuEntry>> get() = vm.ui.menuEntries
    override val undo: StateFlow<UndoOffer?> get() = vm.ui.undo
    override val guestName: StateFlow<String> = vm.active.guest
        .map { it.name }
        .stateIn(scope, SharingStarted.Eagerly, vm.active.guest.value.name)
    override val guestStatus: StateFlow<GuestStatus> get() = vm.status
    override val canNewTerminal: StateFlow<Boolean> = vm.status
        .map { it.phase is VmPhase.Running }
        .stateIn(scope, SharingStarted.Eagerly, vm.status.value.phase is VmPhase.Running)

    override fun newTerminal(): Boolean = terminal.openTabToType() != null

    override fun menuOpens() {
        guard("shell: readiness") { vm.readiness.check() }
    }

    @Composable
    override fun LauncherContent(modifier: Modifier) = LauncherPage(vm, modifier)

    @Composable
    override fun OverviewPaneContent(open: Boolean, close: () -> Unit, modifier: Modifier) = OverviewPane(vm, open, close, modifier)

    @Composable
    override fun BannerOverlayContent(modifier: Modifier) = BannerOverlay(vm, modifier)

    companion object {
        fun of(context: android.content.Context, vm: Vm, scope: CoroutineScope): AppShellHost {
            val gui: GuiFeature = vm.features.requireFeature()
            return AppShellHost(vm, scope, GuiWindowIcons(context.applicationContext, gui.session))
        }
    }
}
