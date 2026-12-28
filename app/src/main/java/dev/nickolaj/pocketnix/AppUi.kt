package dev.nickolaj.pocketnix

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.core.net.toUri
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.FeatureSheet
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.HostKeyChecking
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.RemoteLinkStatus
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.gui.MENU_DESKTOP
import dev.nickolaj.pocketnix.gui.Question
import dev.nickolaj.pocketnix.gui.closingWindows
import dev.nickolaj.pocketnix.gui.everythingEnds
import dev.nickolaj.pocketnix.hostfs.SharedFoldersDialog
import dev.nickolaj.pocketnix.managed.MENU_CONFIGURE
import dev.nickolaj.pocketnix.managed.MENU_UPDATES
import dev.nickolaj.pocketnix.ui.AddMachineDialog
import dev.nickolaj.pocketnix.ui.CheckpointDialog
import dev.nickolaj.pocketnix.ui.ConnectCard
import dev.nickolaj.pocketnix.ui.EditHostDialog
import dev.nickolaj.pocketnix.ui.GuestsDialog
import dev.nickolaj.pocketnix.ui.HostKeyDialog
import dev.nickolaj.pocketnix.ui.HostKeyPrompt
import dev.nickolaj.pocketnix.ui.HostPage
import dev.nickolaj.pocketnix.ui.SettingsDialog
import dev.nickolaj.pocketnix.ui.StatusDialog
import dev.nickolaj.pocketnix.ui.StatusFacts
import dev.nickolaj.pocketnix.ui.checkpointTime
import dev.nickolaj.pocketnix.ui.hostKeyAddress
import dev.nickolaj.pocketnix.ui.openNotificationSettings
import dev.nickolaj.pocketnix.ui.restoreQuestion
import dev.nickolaj.pocketnix.ui.shell.By
import dev.nickolaj.pocketnix.ui.shell.StripEvent
import dev.nickolaj.pocketnix.ui.shell.Target
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

const val MENU_SETTINGS = "app.settings"
const val MENU_REBOOT = "app.reboot"
const val MENU_RESTART_BOOT_MENU = "app.restart-boot-menu"
const val MENU_START_BOOT_MENU = "app.start-boot-menu"
const val MENU_GUESTS = "app.guests"
const val MENU_STATUS = "app.status"
const val MENU_CONSOLE = "app.console"
const val MENU_CHECKPOINT = "app.checkpoint"

/** The dialog that is a host's page. */
internal const val DIALOG_HOST = "app.host"

const val BANNER_SERVICE_REFUSED = "app.service-refused"
const val BANNER_AGENT_LATE = "app.agent-late"
const val BANNER_HOST_KEY = "app.host-key"
const val BANNER_FAILED = "app.failed"
const val BANNER_NOT_CONNECTED = "app.not-connected"
const val BANNER_SLOW_BOOT = "app.slow-boot"
const val BANNER_CHECKPOINT = "app.checkpoint"
const val BANNER_JOBS = "app.jobs"
const val BANNER_NOTIFICATIONS_OFF = "app.notifications-off"

/** The label of what opens the console, in the menu and on a banner. */
internal const val ACTION_CONSOLE = "Console"

/** What starts a guest whose last start failed or dials a machine again, and what connects one. */
internal const val ACTION_TRY_AGAIN = "Try again"
internal const val ACTION_CONNECT = "Connect"

/** What the first boot of an emulated guest takes, for whoever is about to wait on one: measured with a fast phone's QEMU. */
internal const val EMULATED_GUEST_NOTE = "This phone runs the VM emulated, without hardware virtualisation, and everything in it is far slower. A boot takes about 2 minutes with the app in front and 5 behind it, a first one longer; logins open a few minutes after that."

/** The entries for a host that are no feature's, and the app's own. */
fun appMenuEntries(
    agentUp: Boolean,
    running: Boolean,
    bootMenu: Boolean,
    canStart: Boolean,
    power: Boolean = true,
    console: Boolean = true,
    /** The checkpoint entry's label ([checkpointLabel]), or null for none. */
    checkpoint: String? = null,
    /** [dev.nickolaj.pocketnix.agent.Updates.rebootCuts]. */
    rebootCuts: Boolean = false,
    status: () -> Unit = {},
    showConsole: () -> Unit = {},
    guests: () -> Unit = {},
    settings: () -> Unit = {},
    reboot: () -> Unit = {},
    restartBootMenu: () -> Unit = {},
    startBootMenu: () -> Unit = {},
    openCheckpoint: () -> Unit = {}
): List<MenuEntry> = buildList {
    add(MenuEntry(MENU_STATUS, "Status", run = status))
    if (console) add(MenuEntry(MENU_CONSOLE, ACTION_CONSOLE, run = showConsole))
    if (checkpoint != null) add(MenuEntry(MENU_CHECKPOINT, checkpoint, run = openCheckpoint))
    add(MenuEntry(MENU_GUESTS, "Hosts", appWide = true, run = guests))
    add(MenuEntry(MENU_SETTINGS, "Settings", appWide = true, run = settings))
    if (running) {
        if (power) add(MenuEntry(MENU_REBOOT, "Reboot", enabled = agentUp && !rebootCuts, run = reboot))
        if (bootMenu) add(MenuEntry(MENU_RESTART_BOOT_MENU, "Restart with boot menu", run = restartBootMenu))
    } else if (bootMenu) {
        add(MenuEntry(MENU_START_BOOT_MENU, "Start with boot menu", enabled = canStart, run = startBootMenu))
    }
}

/** The menu's way to the local guest's checkpoint, made at [takenAt] or null: none without one or a [disk] to make it of. */
internal fun checkpointLabel(local: Boolean, disk: Boolean, takenAt: Long?, time: (Long) -> String = ::checkpointTime): String? = when {
    !local -> null
    takenAt != null -> "Checkpoint (${time(takenAt)})"
    disk -> "Checkpoint"
    else -> null
}

/** Asks for a reboot of guest [name], which closes [windows]. */
internal fun rebootQuestion(name: String, windows: List<String>) = Question("Reboot $name?", everythingEnds(windows))

/** What [state] has to say: an operation under way, and one that failed until it's read. */
internal fun checkpointBanners(state: Checkpoints.State, cancel: () -> Unit = {}, dismiss: () -> Unit = {}): List<Banner> = buildList {
    val work = state.work
    if (work is Checkpoints.Work.Copying) {
        add(Banner(BANNER_CHECKPOINT, "Making a checkpoint: ${work.percent} %", listOf(UiAction("Cancel", cancel))))
    } else if (work != null) {
        add(Banner(BANNER_CHECKPOINT, workText(work)))
    } else {
        state.failure?.let { add(Banner(BANNER_CHECKPOINT, it, listOf(UiAction("OK", dismiss)), tone = BannerTone.ERROR)) }
    }
}

/** Asks for what [jobs], those of the local [guest], can't be started without; none without any. */
internal fun jobsBanner(guest: String, jobs: List<String>, allow: () -> Unit = {}, decline: () -> Unit = {}): List<Banner> = if (jobs.isEmpty()) {
    emptyList()
} else {
    listOf(
        Banner(
            BANNER_JOBS,
            "$guest has jobs to start it for: ${peerText(jobs.joinToString())}. Android allows that only with unrestricted battery use.",
            listOf(UiAction("Allow", allow), UiAction("Don't run them", decline)),
            tone = BannerTone.ACCENT
        )
    )
}

/** Says that [guest] asked something Android wouldn't show; none without a guest. */
internal fun unseenBanner(guest: String?, turnOn: () -> Unit = {}, notNow: () -> Unit = {}): List<Banner> = listOfNotNull(
    guest?.let { Banner(BANNER_NOTIFICATIONS_OFF, "Notifications are off: $it asked something you couldn't see.", listOf(UiAction("Turn on", turnOn), UiAction("Not now", notNow)), tone = BannerTone.ACCENT) }
)

/** Those of [guest]'s [banners] that wait for someone, for another host's screen: they name it, and [show] goes to it. */
internal fun bannersElsewhere(guest: String, banners: List<Banner>, show: () -> Unit): List<Banner> = banners
    .filter { it.tone != BannerTone.NEUTRAL }
    .map { it.copy(text = "$guest: ${it.text}", actions = listOf(UiAction("Show", show))) }

/** What the app says of the active guest, [name], beside a feature's. */
internal fun appBanners(
    name: String,
    serviceRefused: Boolean,
    running: Boolean,
    phase: VmPhase,
    capabilities: EngineCapabilities,
    /** What a remote's engine says of its link. */
    link: RemoteSignals = RemoteSignals(),
    /** The engine boots far slower than hardware virtualisation does ([slowToBoot]). */
    slowBoot: Boolean = false,
    /** Opens the guest's checkpoint; null without one. */
    checkpoint: (() -> Unit)? = null,
    showConsole: () -> Unit = {},
    bootMenu: () -> Unit = {},
    reviewHostKey: () -> Unit = {},
    copySshKey: () -> Unit = {},
    /** Starts the guest, or connects; null while it lacks something it needs. */
    start: (() -> Unit)? = null,
    /** Dials a machine again at once. */
    retry: () -> Unit = {}
): List<Banner> = buildList {
    val console = UiAction(ACTION_CONSOLE, showConsole).takeIf { capabilities.console }
    val hostKey = link.hostKey
    if (hostKey != null) {
        val tone = if (hostKey.pinned == null) BannerTone.ACCENT else BannerTone.ERROR
        add(Banner(BANNER_HOST_KEY, if (hostKey.pinned == null) "This machine's host key needs your confirmation." else "This machine's host key changed: not connecting.", listOf(UiAction("Review", reviewHostKey)), tone = tone))
    } else if (phase is VmPhase.Failed) {
        add(Banner(BANNER_FAILED, phase.message, listOfNotNull(start?.let { UiAction(ACTION_TRY_AGAIN, it) }, console, UiAction("Copy key", copies = true, copySshKey).takeIf { link.keyRefused }), tone = BannerTone.ERROR))
    } else if (phase == VmPhase.Stopped && !capabilities.power) {
        add(Banner(BANNER_NOT_CONNECTED, "Not connected to $name. Connect opens its terminals.", listOfNotNull(start?.let { UiAction(ACTION_CONNECT, it) })))
    }
    if (serviceRefused && running) add(Banner(BANNER_SERVICE_REFUSED, "Android may end ${if (capabilities.power) "the VM" else "this connection"} when you leave the app.", tone = BannerTone.ERROR))
    if (slowBoot && (phase == VmPhase.Starting || phase == VmPhase.Booting)) add(Banner(BANNER_SLOW_BOOT, EMULATED_GUEST_NOTE))
    if (phase == VmPhase.AgentLate) {
        if (capabilities.console && capabilities.bootMenu) {
            add(Banner(BANNER_AGENT_LATE, "The VM started but isn't answering. The console shows what it's doing. If a change broke it, the boot menu starts an older generation.", listOfNotNull(console, UiAction("Boot menu", bootMenu), checkpoint?.let { UiAction("Checkpoint", it) }), tone = BannerTone.ERROR))
        } else {
            // The link may have dropped or the agent may not run; the engine knows when it has tried.
            add(Banner(BANNER_AGENT_LATE, link.dialFailure?.message ?: "Can't reach the agent on $name. Is it running there, and the network up?", listOf(UiAction(ACTION_TRY_AGAIN, retry)), tone = BannerTone.ERROR))
        }
    }
}

/** Whether [engine] boots a guest of its own and gives its agent longer than hardware virtualisation needs. */
internal fun slowToBoot(engine: VmEngine): Boolean = engine.capabilities.localDisk && engine.agentLateMs > VmEngine.AGENT_LATE_MS

/** What a remote's engine says of its link, for the banners. */
internal data class RemoteSignals(
    /** Its host key awaiting the user's word. */
    val hostKey: HostKeyRefusal? = null,
    /** The machine refused the app's own key. */
    val keyRefused: Boolean = false,
    /** Why the last dial failed. */
    val dialFailure: LinkFailure? = null
)

/** What [engine] says of its link; nothing for one without a link of its own. */
@OptIn(ExperimentalCoroutinesApi::class)
private fun remoteSignals(engine: StateFlow<VmEngine>): Flow<RemoteSignals> = engine.flatMapLatest { e ->
    val link = e as? RemoteLinkStatus
    combine((e as? HostKeyChecking)?.refusedHostKey ?: flowOf(null), link?.keyRefused ?: flowOf(false), link?.dialFailure ?: flowOf(null), ::RemoteSignals)
}

/**
 * The main screen's part that's the VM's and no feature's: its entries and
 * banners, its questions, and the [Readiness.verdict] as cards, the disk's
 * apart ([disk]): the managed setup makes it. What is about one host takes that
 * host, by its id or session, whichever is in front.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppUi(
    private val vm: Vm,
    private val app: Context,
    private val scope: CoroutineScope,
    /** Why no checkpoint can be made or gone back to now, or null. */
    private val checkpointBlocker: () -> String? = { null },
    private val clock: () -> Long = SystemClock::elapsedRealtime
) : NoFeatureUi() {
    private val open = OpenDialogs()
    private val verdict = vm.readiness.verdict

    private val versions = listOf("pocketnix" to BuildConfig.VERSION_NAME, "Android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")

    private val front: String get() = vm.active.guest.value.id

    /** Opens [sheet] as [id]. Over another it has a way back to that one, and closing it ends them all. */
    private fun show(id: String, sheet: FeatureSheet) = open.show(id) { dismiss ->
        sheet(dismiss.takeIf { open.list.value.any { it.id != id } }, open::close)
    }

    /** [Vm.activate], which tells the person why it can't be now. */
    fun switchTo(id: String, connect: Boolean = true): Boolean {
        if (vm.activate(id, connect)) return true
        tellIfBlocked()
        return false
    }

    /** Tells the person why the app can't leave the host in front now, if it can't. */
    private fun tellIfBlocked(): Boolean {
        val why = vm.switchBlocked() ?: return false
        guard("saying why there's no switch") { Toast.makeText(app, why, Toast.LENGTH_LONG).show() }
        return true
    }

    /** Leaves the sheets for host [id], as [switchTo] does. */
    fun goTo(id: String, connect: Boolean = true): Boolean {
        if (id != front && !switchTo(id, connect)) return false
        open.close()
        return true
    }

    /** Starts or connects guest [id], or goes to its launcher, which shows what it lacks. */
    fun startOrGo(id: String) {
        if (vm.startIfReady(id).isEmpty() || !goTo(id, connect = false)) return
        vm.sessionOf(id)?.strip?.send(StripEvent.Go(Target.Launcher, By.USER))
    }

    /** Opens the console of host [id] and goes to it, whether or not its VM runs. */
    fun showConsole(id: String = front) {
        if (goTo(id, connect = false)) vm.sessionOf(id)?.parts?.showConsole()
    }

    /** Opens the hosts sheet to switch, connect, disconnect or add machines. */
    fun showGuests() = show(MENU_GUESTS) { _, close -> ComposeContent { GuestsDialog(vm, close) } }

    fun showSettings() = show(MENU_SETTINGS) { _, close -> ComposeContent { SettingsDialog(vm, close) } }

    /** Opens the page of host [id], which starts nothing, at the row of [at] if that's given. */
    fun showHost(id: String = front, at: Knob<*>? = null) {
        val s = vm.openSession(id) ?: return
        show(DIALOG_HOST) { back, close -> ComposeContent { key(id) { HostPage(vm, s, at, close, back) } } }
    }

    /**
     * Opens the page of the phone's VM at its memory, which its notice of being killed for that leads to.
     *
     * @return false where the phone can't run a VM, which has nothing to set then
     */
    fun showVmSettings(): Boolean {
        if (vm.readiness.local.value is Verdict.CantRunHere) return false
        // It comes from outside the app, whatever shows there: over a sheet it would be under it.
        open.close()
        showHost(GuestRecord.LOCAL_ID, at = KnobRegistry.memoryMb)
        return true
    }

    internal fun showFolders(s: GuestSession) = show(DIALOG_FOLDERS) { back, close -> ComposeContent { SharedFoldersDialog(s.parts.hostFs, s.record.value.name, close, back) } }

    /** Opens the form with [s]'s name, and a machine's address. */
    internal fun showEdit(s: GuestSession) = open.show(DIALOG_EDIT) { dismiss -> ComposeContent { EditHostDialog(vm, s.record.value, dismiss) } }

    /** Opens [s]'s state in full. */
    private fun showDetails(s: GuestSession) = show(MENU_STATUS) { back, close ->
        ComposeContent { StatusDialog({ statusFacts(s) }, versions, { showConsole(s.id) }.takeIf { s.capabilities.value.console }, close, back) }
    }

    /** What the status sheet shows of [s] now. */
    internal fun statusFacts(s: GuestSession): StatusFacts {
        val engine = s.engine.value
        val record = s.record.value
        return StatusFacts(record, s.status.value, engine.id, s.control.link.value, launched = engine.launched, agentUpMs = upFor(s), at = vm.active.connectedBy(s.id) ?: record)
    }

    /** How long [s]'s agent has answered, in ms; null while it doesn't. */
    internal fun upFor(s: GuestSession): Long? = s.agentUpSince?.let { clock() - it }

    /** The active guest's refused host key, and the question about it. */
    val hostKey = HostKeyPrompt(scope, vm.active.refusedHostKey, vm.active::pinHostKey)

    override val dialogs: StateFlow<List<FeatureDialog>> = combine(open.list, hostKey.asking) { list, refusal ->
        list + listOfNotNull(refusal?.let { FeatureDialog(DIALOG_HOST_KEY, hostKeyQuestion(it, { hostKey.confirm(it) }, { hostKey.decline(it) }), { hostKey.decline(it) }) })
    }.stateIn(scope, SharingStarted.Eagerly, open.list.value)

    private fun hostKeyQuestion(refusal: HostKeyRefusal, yes: () -> Unit, no: () -> Unit): Asked {
        val address = hostKeyAddress(vm.guests.value.firstOrNull { it.id == refusal.guest }, refusal)
        return Asked(address, yes) { HostKeyDialog(refusal, address, yes, no) }
    }

    /** Asks about [refusal], the key of a machine that may be behind another, where [hostKey] asks nothing. */
    private fun reviewHostKey(refusal: HostKeyRefusal) {
        if (refusal.guest == front) return hostKey.review()
        open.show(DIALOG_HOST_KEY_BEHIND) { dismiss ->
            val yes = {
                dismiss()
                if (vm.active.pinHostKey(refusal)) vm.startGuest(refusal.guest)
            }
            hostKeyQuestion(refusal, yes, dismiss)
        }
    }

    private val hasCheckpoint = vm.checkpoints.state.map { it.taken != null }.distinctUntilChanged()

    /** What the app says of [s], whose guest a tap starts with what [start] has; null while it lacks something it needs. */
    private fun bannersOf(s: GuestSession, start: Flow<(() -> Unit)?>): Flow<List<Banner>> = combine(vm.serviceRefused, s.state, combine(s.status, s.record, ::Pair), s.engine, combine(remoteSignals(s.engine), hasCheckpoint, start, ::Triple)) { refused, state, (status, record), engine, (signals, checkpoint, start) ->
        appBanners(
            record.name,
            refused,
            state.up(),
            status.phase,
            engine.capabilities,
            signals,
            slowBoot = slowToBoot(engine),
            checkpoint = if (checkpoint) ::openCheckpoint else null,
            showConsole = { showConsole(s.id) },
            bootMenu = ::askBootMenu,
            reviewHostKey = { signals.hostKey?.let(::reviewHostKey) },
            copySshKey = ::copySshKey,
            start = start,
            retry = vm::retryNow
        )
    }

    /** What the page of [s] says over its rows: [bannersOf], but for what its own buttons do. */
    internal fun pageBannersOf(s: GuestSession): Flow<List<Banner>> = bannersOf(s, flowOf { startOrGo(s.id) }).map { list -> list.filter { it.id != BANNER_NOT_CONNECTED } }

    private val ownBanners = vm.currentSession.flatMapLatest { s -> bannersOf(s, verdict.map { v -> { vm.startGuest(s.id) }.takeIf { v.unmet.isEmpty() } }) }

    private val jobsBanner = combine(vm.jobs.asking, vm.active.guest) { jobs, guest ->
        jobsBanner(guest.name, jobs.takeIf { guest is GuestRecord.Local }.orEmpty(), ::askForBattery, vm.jobs::decline)
    }

    private val unseenBanner = combine(vm.guestNotifications.unseen, vm.guests) { unseen, guests ->
        unseenBanner(
            guests.firstOrNull { it.id == unseen }?.name,
            turnOn = {
                app.openNotificationSettings()
                vm.guestNotifications.toldUnseen()
            },
            notNow = vm.guestNotifications::toldUnseen
        )
    }

    override val banners: StateFlow<List<Banner>> = combine(ownBanners, vm.checkpoints.state, unseenBanner, jobsBanner) { own, checkpoint, unseen, jobs ->
        own + checkpointBanners(checkpoint, vm.checkpoints::cancel, vm.checkpoints::dismissFailure) + unseen + jobs
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    // A disk comes with a new verdict, and a time read yesterday has no date: coming to the front reads it again.
    private val checkpointEntry = combine(vm.checkpoints.state.map { it.taken?.at }.distinctUntilChanged(), vm.readiness.local, vm.features.appForeground) { taken, _, _ ->
        checkpointLabel(true, DiskImage.file(app).exists(), taken)
    }

    /** The entries for [s] that are no feature's, and the app's own. */
    private fun appEntriesOf(s: GuestSession): Flow<List<MenuEntry>> {
        val rebootCuts = s.control.updates.map { it?.rebootCuts == true }.distinctUntilChanged()
        val checkpoint = if (s.id == GuestRecord.LOCAL_ID) checkpointEntry else flowOf(null)
        return combine(combine(s.control.link, rebootCuts, ::Pair), s.state, s.engine, vm.readiness.local, checkpoint) { (link, rebootCuts), state, engine, local, checkpoint ->
            appMenuEntries(
                agentUp = link is ControlChannel.Link.Up,
                running = state.up(),
                bootMenu = engine.capabilities.bootMenu,
                canStart = local.unmet.isEmpty(),
                power = engine.capabilities.power,
                console = engine.capabilities.console,
                checkpoint = checkpoint,
                rebootCuts = rebootCuts,
                status = { showDetails(s) },
                showConsole = { showConsole(s.id) },
                guests = ::showGuests,
                settings = ::showSettings,
                reboot = { askReboot(s) },
                restartBootMenu = ::askBootMenu,
                startBootMenu = { if (goTo(GuestRecord.LOCAL_ID)) vm.start(bootMenu = true) },
                openCheckpoint = ::openCheckpoint
            )
        }
    }

    /** Every entry there is for [s], its features' too: what its page is drawn from, on which they act on [s] behind another host as well. */
    internal fun entriesOf(s: GuestSession): Flow<List<MenuEntry>> = combine(listOf(appEntriesOf(s)) + s.featureUis.map { it.menuEntries }) { lists -> lists.flatMap { it }.map { onPage(s, it) } }

    private fun onPage(s: GuestSession, e: MenuEntry): MenuEntry {
        val managed = s.parts.managed.ui
        return when (e.id) {
            // What a feature opens itself shows on the main screen, for the host in front alone.
            MENU_UPDATES -> e.copy(run = { managed?.let { show(e.id, it.updates) } })

            MENU_CONFIGURE -> e.copy(run = { managed?.let { show(e.id, it.configure) } })

            MENU_DESKTOP -> e.copy(run = { if (goTo(s.id, connect = false)) e.run() })

            else -> e
        }
    }

    override val menuEntries: StateFlow<List<MenuEntry>> = vm.currentSession.flatMapLatest(::appEntriesOf).stateIn(scope, SharingStarted.Eagerly, emptyList())

    // Ahead of the flows that read them: on the main thread those run as they're made.

    /** A first screen's card on a phone that can't run the local guest. */
    internal val noVmCard = ComposeContent { ConnectCard(onConnect = ::addMachine) }

    /** The disk this phone can use, for the form that makes it. */
    val disk: StateFlow<List<Requirement>> = verdict.map { listOfNotNull((it as? Verdict.NeedsSetup)?.disk) }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val requirements: StateFlow<List<RequirementPrompt>> = verdict.map(::prompts).stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun prompts(v: Verdict): List<RequirementPrompt> {
        fun listed(unmet: List<Requirement>) = unmet.map { RequirementPrompt(it, it.fix, null) }
        return when (v) {
            Verdict.Ready -> emptyList()

            is Verdict.Unreachable -> listed(v.unmet)

            is Verdict.NeedsSetup -> listed(v.grants)

            // No text of its own: the card says it all.
            is Verdict.CantRunHere -> v.unmet.map { RequirementPrompt(it, "", null) }.let { it.dropLast(1) + it.last().copy(content = noVmCard) }
        }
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

    /** Has Android ask the user for the exemption; what they say is seen as the screen resumes ([JobRunner.repair]). */
    @SuppressLint("BatteryLife")
    internal fun askForBattery() {
        val ask = Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${app.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { app.startActivity(ask) }.onFailure { Log.w(TAG, "can't ask for unrestricted battery use: ${it.message}") }
    }

    /** What the setup form tells someone about to wait on this engine's first boot and rebuild, or null. */
    fun setupNote(): String? = "$EMULATED_GUEST_NOTE The VM then takes a quarter of an hour or more to configure itself.".takeIf { slowToBoot(vm.engine.value) }

    /** Opens the local guest's checkpoint, to make one or to decide on it. */
    private fun openCheckpoint() = show(MENU_CHECKPOINT) { back, close ->
        ComposeContent { CheckpointDialog(vm.checkpoints, vm.active.localState, checkpointBlocker, ::askRestore, ::askDelete, close, back) }
    }

    private fun askDelete() = askOfCheckpoint("Delete checkpoint", vm.checkpoints::keep) { at ->
        "Delete the checkpoint from $at and keep the disk as it is? You can't go back after this."
    }

    private fun askRestore() = askOfCheckpoint("Restore checkpoint", vm.checkpoints::discard) { at ->
        restoreQuestion(at, vm.checkpoints.hasChoices(), vm.active.localState.value.up(), vm.sessionOf(GuestRecord.LOCAL_ID)?.parts?.windowTitles().orEmpty())
    }

    private fun askOfCheckpoint(confirmLabel: String, yes: () -> Unit, question: (at: String) -> String) {
        val taken = vm.checkpoints.state.value.taken ?: return
        confirm(question(checkpointTime(taken.at)), confirmLabel, yes = leaving(yes))
    }

    private fun askReboot(s: GuestSession) = confirm(rebootQuestion(s.record.value.name, s.parts.windowTitles()), "Reboot", leaving { vm.reboot(s.id) })

    /** Restarts the phone's VM into its boot menu, which its console shows, once the person has said yes: it isn't shut down for that. */
    private fun askBootMenu() {
        val s = vm.localSession
        val question = Question("Restart ${s.record.value.name} with the boot menu?", "This stops it at once, without shutting it down. ${everythingEnds(s.parts.windowTitles())}")
        confirm(question, "Restart") { if (goTo(s.id)) vm.restartWithBootMenu() }
    }

    /** Stops guest [id], asking [Vm.stopQuestion] first, if there is one. */
    fun askStop(id: String = front) {
        val question = vm.stopQuestion(id) ?: return vm.stopGuest(id)
        val label = if (id == GuestRecord.LOCAL_ID) "Stop" else "Disconnect"
        confirm(question, label) { vm.stopGuest(id) }
    }

    internal fun askRemove(s: GuestSession) = confirm(
        Question("Remove ${s.record.value.name}?", "Its settings and files on this phone go. ${vm.stopQuestion(s.id)?.text ?: "The machine isn't touched."}"),
        "Remove"
    ) {
        // The one in front goes after a switch to another.
        if (s.id != front || !tellIfBlocked()) vm.active.remove(s.id)
    }

    /** [then], with the sheets gone: what it does shows behind them. */
    private fun leaving(then: () -> Unit) = {
        open.close()
        then()
    }

    /** Asks before what ends something. */
    private fun confirm(question: Question, confirmLabel: String, yes: () -> Unit) = confirm(question.text, confirmLabel, question.title, yes)

    private fun confirm(question: String, confirmLabel: String, title: String? = null, yes: () -> Unit) = open.show("app.confirm") { dismiss ->
        Asked(title ?: question, yes) { ConfirmDialog(question, dismiss, confirmLabel = confirmLabel, destructive = true, title = title, onYes = yes) }
    }

    /** Asks [about] something before it does [yes]. */
    internal class Asked(val about: String, val yes: () -> Unit, draw: @Composable () -> Unit) : ComposeContent(draw)

    private companion object {
        const val TAG = "AppUi"
        const val DIALOG_ADD_MACHINE = "app.add-machine"
        const val DIALOG_HOST_KEY = "app.host-key"
        const val DIALOG_HOST_KEY_BEHIND = "app.host-key-behind"
        const val DIALOG_FOLDERS = "app.folders"
        const val DIALOG_EDIT = "app.edit-host"
    }
}
