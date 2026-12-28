package dev.nickolaj.pocketnix.ui.shell

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nickolaj.pocketnix.KnobRegistry
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.UndoOffer
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.WindowIcons
import dev.nickolaj.pocketnix.gui.GuiWindowIcons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** Connects `:shell`'s [ShellRoot] to [vm] and the app's feature UI contributions. */
internal class AppShellHost(private val vm: Vm, scope: CoroutineScope, icons: WindowIcons) : ShellHost {
    override val strip: StripStore get() = vm.strip
    override val activeStrip: StateFlow<StripStore> get() = vm.activeStrip
    override val workspaces: StateFlow<List<WorkspaceSummary>> get() = vm.workspaces
    override val icons: WindowIcons = icons
    override val shellEdges: StateFlow<Boolean> = vm.settings.flow(KnobRegistry.shellEdges)
    override val dialogs: StateFlow<List<FeatureDialog>> get() = vm.ui.dialogs
    override val menuEntries: StateFlow<List<MenuEntry>> get() = vm.ui.menuEntries
    override val undo: StateFlow<UndoOffer?> get() = vm.ui.undo
    override val guestName: StateFlow<String> = vm.active.guest
        .map { it.name }
        .stateIn(scope, SharingStarted.Eagerly, vm.active.guest.value.name)
    override val guestStatus: StateFlow<GuestStatus> get() = vm.status
    override val noHost: Boolean get() = vm.noHost.value
    override val canNewTerminal: StateFlow<Boolean> = vm.status
        .map { it.phase is VmPhase.Running }
        .stateIn(scope, SharingStarted.Eagerly, vm.status.value.phase is VmPhase.Running)

    @OptIn(ExperimentalCoroutinesApi::class)
    override val endedTerminals: StateFlow<Int> = vm.currentSession
        .flatMapLatest { it.parts.terminal.endedTabs }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    override fun startEndedTerminals() = vm.currentSession.value.parts.terminal.reopenEndedTabs()

    override fun closeEndedTerminals() = vm.currentSession.value.parts.terminal.closeEndedTabs()

    override fun newTerminal(): Boolean = vm.currentSession.value.parts.terminal.openTabToType() != null

    override fun stripOf(id: String): StripStore? = vm.sessionOf(id)?.strip

    override fun switchWorkspace(id: String, connect: Boolean): Boolean = vm.appUi.switchTo(id, connect)

    override fun connect(id: String) {
        if (id != GuestRecord.LOCAL_ID) vm.startGuest(id)
    }

    override fun openHosts() = vm.appUi.showGuests()

    override fun openHost() = vm.appUi.showHost()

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
        @OptIn(ExperimentalCoroutinesApi::class)
        fun of(context: Context, vm: Vm, scope: CoroutineScope): AppShellHost {
            val appContext = context.applicationContext
            val dynamicIcons = object : WindowIcons {
                private fun current(): WindowIcons = GuiWindowIcons(appContext, vm.currentSession.value.parts.gui.session)

                override val revision: StateFlow<Int> = vm.currentSession
                    .flatMapLatest { it.parts.gui.session.catalog.revision }
                    .stateIn(scope, SharingStarted.Eagerly, vm.currentSession.value.parts.gui.session.catalog.revision.value)

                override fun loadBitmap(app: String): Bitmap? = current().loadBitmap(app)

                override fun fallbackDrawable(): Drawable? = current().fallbackDrawable()
            }
            return AppShellHost(vm, scope, dynamicIcons)
        }
    }
}
