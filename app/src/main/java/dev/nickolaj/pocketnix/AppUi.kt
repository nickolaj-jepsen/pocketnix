package dev.nickolaj.pocketnix

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.HostKeyRefusal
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
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.gui.closingWindows
import dev.nickolaj.pocketnix.gui.stopOrAsk
import dev.nickolaj.pocketnix.gui.stopQuestion
import dev.nickolaj.pocketnix.ui.AboutDialog
import dev.nickolaj.pocketnix.ui.AddMachineDialog
import dev.nickolaj.pocketnix.ui.ConnectCard
import dev.nickolaj.pocketnix.ui.GuestsDialog
import dev.nickolaj.pocketnix.ui.HostKeyDialog
import dev.nickolaj.pocketnix.ui.HostKeyPrompt
import dev.nickolaj.pocketnix.ui.SettingsDialog
import dev.nickolaj.pocketnix.ui.StatusDialog
import dev.nickolaj.pocketnix.ui.StatusFacts
import dev.nickolaj.pocketnix.ui.hostKeyAddress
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
const val MENU_ABOUT = "app.about"
const val BANNER_SERVICE_REFUSED = "app.service-refused"
const val BANNER_AGENT_LATE = "app.agent-late"
const val BANNER_HOST_KEY = "app.host-key"
const val BANNER_REMOTE_FAILED = "app.remote-failed"
const val BANNER_NOT_CONNECTED = "app.not-connected"
const val BANNER_SLOW_BOOT = "app.slow-boot"

/** What the first boot of an emulated guest takes, for whoever is about to wait on one: measured with a fast phone's QEMU. */
internal const val EMULATED_GUEST_NOTE = "This phone runs the guest emulated, without hardware virtualisation, and everything in it is far slower. A boot takes about 2 minutes with the app in front and 5 behind it, a first one longer; logins open a few minutes after that."

/** The ⋮ entries that are the VM's own, whatever features there are. */
fun appMenuEntries(
    agentUp: Boolean,
    running: Boolean,
    bootMenu: Boolean,
    canStart: Boolean,
    power: Boolean = true,
    guests: () -> Unit = {},
    settings: () -> Unit = {},
    about: () -> Unit = {},
    reboot: () -> Unit = {},
    restartBootMenu: () -> Unit = {},
    startBootMenu: () -> Unit = {}
): List<MenuEntry> = buildList {
    add(MenuEntry(MENU_GUESTS, "Guests", run = guests))
    add(MenuEntry(MENU_SETTINGS, "Settings", run = settings))
    if (running) {
        if (power) add(MenuEntry(MENU_REBOOT, "Reboot", enabled = agentUp, run = reboot))
        if (bootMenu) add(MenuEntry(MENU_RESTART_BOOT_MENU, "Restart with boot menu", run = restartBootMenu))
    } else if (bootMenu) {
        add(MenuEntry(MENU_START_BOOT_MENU, "Start with boot menu", enabled = canStart, run = startBootMenu))
    }
    add(MenuEntry(MENU_ABOUT, "About", run = about))
}

/** What the app says of the active guest above the tabs, beside a feature's. */
internal fun appBanners(
    serviceRefused: Boolean,
    running: Boolean,
    phase: VmPhase,
    capabilities: EngineCapabilities,
    /** What a remote's engine says of its link. */
    link: RemoteSignals = RemoteSignals(),
    /** The engine boots far slower than hardware virtualisation does ([slowToBoot]). */
    slowBoot: Boolean = false,
    bootMenu: () -> Unit = {},
    reviewHostKey: () -> Unit = {},
    copySshKey: () -> Unit = {}
): List<Banner> = buildList {
    val hostKey = link.hostKey
    if (hostKey != null) {
        add(Banner(BANNER_HOST_KEY, if (hostKey.pinned == null) "This machine's host key needs your confirmation." else "This machine's host key changed: not connecting.", listOf(UiAction("Review", reviewHostKey))))
    } else if (phase is VmPhase.Failed && !capabilities.power) {
        // The status bar cuts a line this long; on a phone's VM the console tab says more.
        add(Banner(BANNER_REMOTE_FAILED, phase.message, if (link.keyRefused) listOf(UiAction("Copy key", copySshKey)) else emptyList()))
    } else if (phase == VmPhase.Stopped && !capabilities.power) {
        add(Banner(BANNER_NOT_CONNECTED, "Not connected to this machine. Connect opens its tabs."))
    }
    if (serviceRefused && running) add(Banner(BANNER_SERVICE_REFUSED, "Android refused the foreground service, so it may kill the VM with the app. Reopening the app retries."))
    if (slowBoot && (phase == VmPhase.Starting || phase == VmPhase.Booting)) add(Banner(BANNER_SLOW_BOOT, EMULATED_GUEST_NOTE))
    if (phase == VmPhase.AgentLate) {
        if (capabilities.console && capabilities.bootMenu) {
            add(Banner(BANNER_AGENT_LATE, "The agent hasn't answered. A generation that won't boot? The console tab shows the boot.", listOf(UiAction("Boot menu", bootMenu))))
        } else {
            // The link may have dropped or the agent may not run; the engine knows when it has tried.
            add(Banner(BANNER_AGENT_LATE, link.dialFailure ?: "Can't reach the agent on that machine. Is it running there, and the network up?"))
        }
    }
}

/**
 * The first screen's numbered steps: all of [requirements], met ones too, for a [local] guest
 * this phone can run ([runnable]); none otherwise, where the screen offers a machine instead.
 */
internal fun setupSteps(requirements: List<Requirement>, local: Boolean, runnable: Boolean): List<Requirement> = if (local && runnable && requirements.any { !it.satisfied }) requirements else emptyList()

/** Whether [engine] boots a guest of its own and gives its agent longer than hardware virtualisation needs. */
internal fun slowToBoot(engine: VmEngine): Boolean = engine.capabilities.localDisk && engine.agentLateMs > VmEngine.AGENT_LATE_MS

/** What a remote's engine says of its link, for the banners. */
internal data class RemoteSignals(
    /** Its host key awaiting the user's word. */
    val hostKey: HostKeyRefusal? = null,
    /** The machine refused the app's own key. */
    val keyRefused: Boolean = false,
    /** Why the last dial failed. */
    val dialFailure: String? = null
)

/** What the first screen offers for [unmet], what the active guest's engine still needs. */
internal data class SetupOptions(
    /** To list, each with its fix. */
    val listed: List<Requirement> = emptyList(),
    /** What can't be met on this phone: it keeps Start off, and nothing asks for it. */
    val moot: List<Requirement> = emptyList(),
    /** The disk, for the form that makes one. */
    val disk: Requirement? = null,
    /** Offer a machine instead. */
    val remote: Boolean = false
)

/**
 * [SetupOptions] for [unmet], on a [local] guest or a remote; a local guest's engine
 * that isn't [runnable] on this phone asks for nothing, as no grant or disk would help (D7).
 */
internal fun setupOptions(unmet: List<Requirement>, local: Boolean, runnable: Boolean): SetupOptions = when {
    unmet.isEmpty() -> SetupOptions()
    !local -> SetupOptions(listed = unmet)
    !runnable -> SetupOptions(moot = unmet, remote = true)
    else -> SetupOptions(listed = unmet.filter { it.id != DiskImage.REQUIREMENT }, disk = unmet.firstOrNull { it.id == DiskImage.REQUIREMENT }, remote = true)
}

/**
 * The main screen's part that's the VM's and no feature's: its entries and
 * banners, its questions, and what the engine needs from the phone, which a
 * feature may prompt for itself ([DiskImage.REQUIREMENT]: the managed setup).
 */
class AppUi(
    private val vm: Vm,
    private val app: Context,
    private val scope: CoroutineScope,
    private val windowTitles: () -> List<String>,
    /** A setup's progress, whose end made the disk. */
    setup: StateFlow<*>,
    /** Whether this phone can run the local guest's engine. */
    private val localRunnable: () -> Boolean,
    /** Shows the console tab. */
    private val showConsole: () -> Unit = {},
    private val clock: () -> Long = SystemClock::elapsedRealtime
) : NoFeatureUi() {
    private val open = OpenDialogs()
    private val _unmet = MutableStateFlow(vm.unmetRequirements())
    private val runnable = MutableStateFlow(localRunnable())
    private val _setupSteps = MutableStateFlow(setupSteps(vm.requirements(), vm.active.guest.value is GuestRecord.Local, runnable.value))

    /** What the active engine still needs from the phone: as of the last [checkRequirements]. */
    val unmet: StateFlow<List<Requirement>> = _unmet.asStateFlow()

    /** The first screen's steps ([setupSteps]), as of the last [checkRequirements]. */
    val setupSteps: StateFlow<List<Requirement>> = _setupSteps.asStateFlow()

    /** When the agent last came up, on [clock]; null while it's down. */
    private var agentUpSince: Long? = null

    init {
        scope.launch { combine(vm.engine, vm.state, setup, vm.settings.flow(KnobRegistry.forceNoAvf)) { _, _, _, _ -> }.collect { checkRequirements() } }
        scope.launch { vm.control.link.collect { agentUpSince = if (it is ControlChannel.Link.Up) agentUpSince ?: clock() else null } }
    }

    /** What the status sheet shows of the active guest now. */
    internal fun statusFacts(): StatusFacts {
        val guest = vm.active.guest.value
        val engine = vm.engine.value
        val local = guest is GuestRecord.Local
        return StatusFacts(
            guest,
            vm.phase.value,
            engine.id,
            vm.control.link.value,
            memoryMb = if (local) vm.settings[KnobRegistry.memoryMb] else null,
            cpus = if (local) vm.settings[KnobRegistry.cpus] else null,
            launched = engine.launched,
            agentUpMs = agentUpSince?.let { clock() - it }
        )
    }

    /** Opens the active guest's state in full. */
    fun showStatus() = open.show(DIALOG_STATUS) { dismiss ->
        ComposeContent { StatusDialog(::statusFacts, showConsole.takeIf { vm.engine.value.capabilities.console }, dismiss) }
    }

    /** The active guest's refused host key, and the question about it. */
    val hostKey = HostKeyPrompt(scope, vm.active.refusedHostKey, vm.active::pinHostKey)

    override val dialogs: StateFlow<List<FeatureDialog>> = combine(open.list, hostKey.asking) { list, refusal ->
        list + listOfNotNull(refusal?.let(::hostKeyDialog))
    }.stateIn(scope, SharingStarted.Eagerly, open.list.value)

    private fun hostKeyDialog(refusal: HostKeyRefusal) = FeatureDialog(
        DIALOG_HOST_KEY,
        ComposeContent { HostKeyDialog(refusal, hostKeyAddress(vm.guests.value.firstOrNull { it.id == refusal.guest }, refusal), { hostKey.confirm(refusal) }, { hostKey.decline(refusal) }) },
        { hostKey.decline(refusal) }
    )

    private val remoteSignals = combine(hostKey.pending, vm.active.keyRefused, vm.active.dialFailure, ::RemoteSignals)

    override val banners: StateFlow<List<Banner>> = combine(vm.serviceRefused, vm.state, vm.phase, vm.engine, remoteSignals) { refused, state, phase, engine, signals ->
        appBanners(
            refused,
            running(state),
            phase,
            engine.capabilities,
            signals,
            slowBoot = slowToBoot(engine),
            bootMenu = vm::restartWithBootMenu,
            reviewHostKey = hostKey::review,
            copySshKey = ::copySshKey
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(vm.control.link, vm.state, vm.engine, unmet) { link, state, engine, unmet ->
        appMenuEntries(
            agentUp = link is ControlChannel.Link.Up,
            running = running(state),
            bootMenu = engine.capabilities.bootMenu,
            canStart = unmet.isEmpty(),
            power = engine.capabilities.power,
            guests = { open.show(MENU_GUESTS) { dismiss -> ComposeContent { GuestsDialog(vm, windowTitles, dismiss) } } },
            settings = { open.show(MENU_SETTINGS) { dismiss -> ComposeContent { SettingsDialog(vm, dismiss) } } },
            about = { open.show(MENU_ABOUT) { dismiss -> ComposeContent { AboutDialog(vm.features.app, dismiss) } } },
            reboot = { confirm("Reboot the guest? Every tab ends. ${closingWindows(windowTitles())}".trim(), vm::reboot) },
            restartBootMenu = { confirm("Restart into the boot menu? This stops the guest at once, without shutting it down.", vm::restartWithBootMenu) },
            startBootMenu = { vm.start(bootMenu = true) }
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    // Ahead of the flows that read them: on the main thread those run as they're made.

    /** A first screen's card on a phone that can't run the local guest. */
    internal val noVmCard = ComposeContent { ConnectCard(noLocalVm = true, onConnect = ::addMachine) }

    /** The same beside what's still missing for the local guest. */
    internal val orConnectCard = ComposeContent { ConnectCard(noLocalVm = false, onConnect = ::addMachine) }

    private val options: StateFlow<SetupOptions> = combine(unmet, vm.active.guest, runnable) { unmet, guest, runnable -> setupOptions(unmet, guest is GuestRecord.Local, runnable) }
        .stateIn(scope, SharingStarted.Eagerly, SetupOptions())

    /** The disk this phone can use, for the form that makes it; its form offers a machine itself. */
    val diskNeeded: StateFlow<List<Requirement>> = options.map { listOfNotNull(it.disk) }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val requirements: StateFlow<List<RequirementPrompt>> = options.map(::prompts).stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun prompts(o: SetupOptions): List<RequirementPrompt> {
        val shown = o.listed.map { RequirementPrompt(it, it.fix, null) }
        // No text of its own on a phone that can't: the card says it all.
        val moot = o.moot.map { RequirementPrompt(it, "", null) }
        val all = shown + moot
        if (!o.remote || o.disk != null || all.isEmpty()) return all
        return all.dropLast(1) + all.last().copy(content = if (o.moot.isNotEmpty()) noVmCard else orConnectCard)
    }

    /** Opens the form that adds a machine and goes to it. */
    fun addMachine() = open.show(DIALOG_ADD_MACHINE) { dismiss -> ComposeContent { AddMachineDialog(vm, dismiss) } }

    /** Puts the line that lets this app log in to a machine on the clipboard, which is how it gets there from a phone. */
    fun copySshKey() {
        scope.launch {
            val line = vm.sshAuthorizedLine() ?: return@launch
            app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("pocketnix ssh key", line))
        }
    }

    /** Reads [unmet] again: `pocketnix provision` grants and pushes while the app is open, so a screen asks as it resumes. */
    fun checkRequirements() {
        _unmet.value = vm.unmetRequirements()
        runnable.value = localRunnable()
        _setupSteps.value = setupSteps(vm.requirements(), vm.active.guest.value is GuestRecord.Local, runnable.value)
    }

    /** What the setup form tells someone about to wait on this engine's first boot and rebuild, or null. */
    fun setupNote(): String? = "$EMULATED_GUEST_NOTE The guest then takes a quarter of an hour or more to configure itself.".takeIf { slowToBoot(vm.engine.value) }

    /** Stops the VM, asking first while GUI windows are open ([stopOrAsk]). */
    fun askStop() = stopOrAsk(windowTitles(), vm::stop) { titles ->
        confirm(stopQuestion(titles, vm.active.capabilities.value.power, vm.active.guest.value.name), vm::stop)
    }

    private fun confirm(question: String, yes: () -> Unit) = open.show("app.confirm") { dismiss -> ComposeContent { ConfirmDialog(question, dismiss, yes) } }

    private fun running(state: VmState) = state == VmState.Running || state == VmState.Starting

    private companion object {
        const val DIALOG_ADD_MACHINE = "app.add-machine"
        const val DIALOG_HOST_KEY = "app.host-key"
        const val DIALOG_STATUS = "app.status"
    }
}
