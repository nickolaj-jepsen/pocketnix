package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.gui.closingWindows
import dev.nickolaj.pocketnix.gui.stopQuestion
import dev.nickolaj.pocketnix.ui.GuestsDialog
import dev.nickolaj.pocketnix.ui.SettingsDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

const val MENU_SETTINGS = "app.settings"
const val MENU_REBOOT = "app.reboot"
const val MENU_RESTART_BOOT_MENU = "app.restart-boot-menu"
const val MENU_START_BOOT_MENU = "app.start-boot-menu"
const val MENU_GUESTS = "app.guests"
const val BANNER_SERVICE_REFUSED = "app.service-refused"
const val BANNER_AGENT_LATE = "app.agent-late"

/** The ⋮ entries that are the VM's own, whatever features there are. */
fun appMenuEntries(
    agentUp: Boolean,
    running: Boolean,
    bootMenu: Boolean,
    canStart: Boolean,
    power: Boolean = true,
    showGuests: Boolean = false,
    guests: () -> Unit = {},
    settings: () -> Unit = {},
    reboot: () -> Unit = {},
    restartBootMenu: () -> Unit = {},
    startBootMenu: () -> Unit = {}
): List<MenuEntry> = buildList {
    if (showGuests) add(MenuEntry(MENU_GUESTS, "Guests", run = guests))
    add(MenuEntry(MENU_SETTINGS, "Settings", run = settings))
    if (running) {
        if (power) add(MenuEntry(MENU_REBOOT, "Reboot", enabled = agentUp, run = reboot))
        if (bootMenu) add(MenuEntry(MENU_RESTART_BOOT_MENU, "Restart with boot menu", run = restartBootMenu))
    } else if (bootMenu) {
        add(MenuEntry(MENU_START_BOOT_MENU, "Start with boot menu", enabled = canStart, run = startBootMenu))
    }
}

/**
 * The main screen's part that's the VM's and no feature's: its entries and
 * banners, its questions, and what the engine needs from the phone, which a
 * feature may prompt for itself ([DiskImage.REQUIREMENT]: the managed setup).
 */
class AppUi(
    private val vm: Vm,
    private val app: Context,
    scope: CoroutineScope,
    private val windowTitles: () -> List<String>,
    /** A setup's progress, whose end made the disk. */
    setup: StateFlow<*>
) : NoFeatureUi() {
    private val open = OpenDialogs()
    private val _unmet = MutableStateFlow(vm.unmetRequirements())

    /** What the active engine still needs from the phone: as of the last [checkRequirements]. */
    val unmet: StateFlow<List<Requirement>> = _unmet.asStateFlow()

    init {
        scope.launch { combine(vm.engine, vm.state, setup) { _, _, _ -> }.collect { checkRequirements() } }
    }

    override val dialogs: StateFlow<List<FeatureDialog>> get() = open.list

    override val banners: StateFlow<List<Banner>> = combine(vm.serviceRefused, vm.state, vm.phase) { refused, state, phase ->
        buildList {
            if (refused && running(state)) add(Banner(BANNER_SERVICE_REFUSED, "Android refused the foreground service, so it may kill the VM with the app. Reopening the app retries."))
            if (phase == VmPhase.AgentLate) {
                add(Banner(BANNER_AGENT_LATE, "The agent hasn't answered. A generation that won't boot? The console tab shows the boot.", listOf(UiAction("Boot menu", vm::restartWithBootMenu))))
            }
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(vm.control.link, vm.state, vm.engine, unmet, vm.guests) { link, state, engine, unmet, guests ->
        appMenuEntries(
            agentUp = link is ControlChannel.Link.Up,
            running = running(state),
            bootMenu = engine.capabilities.bootMenu,
            canStart = unmet.isEmpty(),
            power = engine.capabilities.power,
            // Debug builds can add a TCP agent there; else a list of one offers nothing.
            showGuests = guests.size > 1 || BuildConfig.DEBUG,
            guests = { open.show(MENU_GUESTS) { dismiss -> ComposeContent { GuestsDialog(vm, windowTitles, dismiss) } } },
            settings = { open.show("app.settings") { dismiss -> ComposeContent { SettingsDialog(vm, dismiss) } } },
            reboot = { confirm("Reboot the guest? Every tab ends. ${closingWindows(windowTitles())}".trim(), vm::reboot) },
            restartBootMenu = { confirm("Restart into the boot menu? This stops the guest at once, without shutting it down.", vm::restartWithBootMenu) },
            startBootMenu = { vm.start(bootMenu = true) }
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val requirements: StateFlow<List<RequirementPrompt>> = unmet
        .map { unmet -> unmet.filter { it.id != DiskImage.REQUIREMENT }.map { RequirementPrompt(it, it.fix, null) } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Reads [unmet] again: `pocketnix provision` grants and pushes while the app is open, so a screen asks as it resumes. */
    fun checkRequirements() {
        _unmet.value = vm.unmetRequirements()
    }

    /** Asks whether to stop the VM, then does. */
    fun askStop() = confirm(stopQuestion(windowTitles(), vm.active.capabilities.value.power, vm.active.guest.value.name), vm::stop)

    private fun confirm(question: String, yes: () -> Unit) = open.show("app.confirm") { dismiss -> ComposeContent { ConfirmDialog(question, dismiss, yes) } }

    private fun running(state: VmState) = state == VmState.Running || state == VmState.Starting
}
