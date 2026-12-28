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
import androidx.core.net.toUri
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureContent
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
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.gui.Question
import dev.nickolaj.pocketnix.gui.closingWindows
import dev.nickolaj.pocketnix.gui.everythingEnds
import dev.nickolaj.pocketnix.ui.AddMachineDialog
import dev.nickolaj.pocketnix.ui.CheckpointDialog
import dev.nickolaj.pocketnix.ui.ConnectCard
import dev.nickolaj.pocketnix.ui.GuestsDialog
import dev.nickolaj.pocketnix.ui.HostKeyDialog
import dev.nickolaj.pocketnix.ui.HostKeyPrompt
import dev.nickolaj.pocketnix.ui.SettingsDialog
import dev.nickolaj.pocketnix.ui.StatusDialog
import dev.nickolaj.pocketnix.ui.StatusFacts
import dev.nickolaj.pocketnix.ui.checkpointTime
import dev.nickolaj.pocketnix.ui.hostKeyAddress
import dev.nickolaj.pocketnix.ui.shell.By
import dev.nickolaj.pocketnix.ui.shell.StripEvent
import dev.nickolaj.pocketnix.ui.shell.Target
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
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
const val BANNER_SERVICE_REFUSED = "app.service-refused"
const val BANNER_AGENT_LATE = "app.agent-late"
const val BANNER_HOST_KEY = "app.host-key"
const val BANNER_FAILED = "app.failed"
const val BANNER_NOT_CONNECTED = "app.not-connected"
const val BANNER_SLOW_BOOT = "app.slow-boot"
const val BANNER_CHECKPOINT = "app.checkpoint"
const val BANNER_JOBS = "app.jobs"

/** The label of what opens the console, in the menu and on a banner. */
internal const val ACTION_CONSOLE = "Console"

/** What starts a guest whose last start failed or dials a machine again, and what connects one. */
internal const val ACTION_TRY_AGAIN = "Try again"
internal const val ACTION_CONNECT = "Connect"

/** What the first boot of an emulated guest takes, for whoever is about to wait on one: measured with a fast phone's QEMU. */
internal const val EMULATED_GUEST_NOTE = "This phone runs the guest emulated, without hardware virtualisation, and everything in it is far slower. A boot takes about 2 minutes with the app in front and 5 behind it, a first one longer; logins open a few minutes after that."

/** The ⋮ entries that are the VM's own, whatever features there are. */
fun appMenuEntries(
    agentUp: Boolean,
    running: Boolean,
    bootMenu: Boolean,
    canStart: Boolean,
    power: Boolean = true,
    console: Boolean = true,
    /** The checkpoint entry's label ([checkpointLabel]), or null for none. */
    checkpoint: String? = null,
    /** The agent works on an update, a switch or the store, which a reboot would cut off. */
    updating: Boolean = false,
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
        if (power) add(MenuEntry(MENU_REBOOT, "Reboot", enabled = agentUp && !updating, run = reboot))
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

/** What the app says of the active guest, beside a feature's. */
internal fun appBanners(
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
        add(Banner(BANNER_FAILED, phase.message, listOfNotNull(start?.let { UiAction(ACTION_TRY_AGAIN, it) }, console, UiAction("Copy key", copySshKey).takeIf { link.keyRefused }), tone = BannerTone.ERROR))
    } else if (phase == VmPhase.Stopped && !capabilities.power) {
        add(Banner(BANNER_NOT_CONNECTED, "Not connected to this machine. Connect opens its terminals.", listOfNotNull(start?.let { UiAction(ACTION_CONNECT, it) })))
    }
    if (serviceRefused && running) add(Banner(BANNER_SERVICE_REFUSED, "Android may end ${if (capabilities.power) "the VM" else "this connection"} when you leave the app.", tone = BannerTone.ERROR))
    if (slowBoot && (phase == VmPhase.Starting || phase == VmPhase.Booting)) add(Banner(BANNER_SLOW_BOOT, EMULATED_GUEST_NOTE))
    if (phase == VmPhase.AgentLate) {
        if (capabilities.console && capabilities.bootMenu) {
            add(Banner(BANNER_AGENT_LATE, "The VM started but isn't answering. The console shows what it's doing. If a change broke it, the boot menu starts an older generation.", listOfNotNull(console, UiAction("Boot menu", bootMenu), checkpoint?.let { UiAction("Checkpoint", it) }), tone = BannerTone.ERROR))
        } else {
            // The link may have dropped or the agent may not run; the engine knows when it has tried.
            add(Banner(BANNER_AGENT_LATE, link.dialFailure ?: "Can't reach the agent on that machine. Is it running there, and the network up?", listOf(UiAction(ACTION_TRY_AGAIN, retry)), tone = BannerTone.ERROR))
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
    val dialFailure: String? = null
)

/**
 * The main screen's part that's the VM's and no feature's: its entries and
 * banners, its questions, and the [Readiness.verdict] as cards, the disk's
 * apart ([disk]): the managed setup makes it.
 */
class AppUi(
    private val vm: Vm,
    private val app: Context,
    private val scope: CoroutineScope,
    private val windowTitles: () -> List<String>,
    /** Why no checkpoint can be made or gone back to now, or null. */
    private val checkpointBlocker: () -> String? = { null },
    /** Opens the console and goes to it, whether or not the VM runs. */
    val showConsole: () -> Unit = {},
    private val clock: () -> Long = SystemClock::elapsedRealtime
) : NoFeatureUi() {
    private val open = OpenDialogs()
    private val verdict = vm.readiness.verdict

    private val versions = listOf("pocketnix" to BuildConfig.VERSION_NAME, "Android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")

    /** Opens the active guest's state in full. */
    fun showStatus() = open.show(MENU_STATUS) { dismiss ->
        ComposeContent { StatusDialog(::statusFacts, versions, showConsole.takeIf { vm.engine.value.capabilities.console }, dismiss) }
    }

    /** [Vm.activate], which tells the person why it can't be now. */
    fun switchTo(id: String, connect: Boolean = true): Boolean {
        if (vm.activate(id, connect)) return true
        vm.switchBlocked()?.let { Toast.makeText(app, it, Toast.LENGTH_LONG).show() }
        return false
    }

    /** Starts or connects guest [id], or goes to its launcher, which shows what it lacks. Whether it went there. */
    fun startOrGo(id: String): Boolean {
        if (vm.startIfReady(id).isEmpty()) return false
        if (id != vm.active.guest.value.id && !switchTo(id, connect = false)) return false
        vm.sessionOf(id)?.strip?.send(StripEvent.Go(Target.Launcher, By.USER))
        return true
    }

    /** Opens the hosts sheet to switch, connect, disconnect, edit or add machines. */
    fun showGuests() = open.show(MENU_GUESTS) { dismiss -> ComposeContent { GuestsDialog(vm, dismiss) } }

    fun showSettings() = open.show(MENU_SETTINGS) { dismiss -> ComposeContent { SettingsDialog(vm, dismiss) } }

    /** Opens the settings with the phone's VM in front, whose section they then have. */
    fun showVmSettings() {
        if (vm.active.guest.value is GuestRecord.Local || switchTo(GuestRecord.LOCAL_ID, connect = false)) showSettings()
    }

    /** What the status sheet shows of the active guest now. */
    internal fun statusFacts(): StatusFacts {
        val guest = vm.active.guest.value
        val engine = vm.engine.value
        val upSince = vm.currentSession.value.agentUpSince
        return StatusFacts(
            guest,
            vm.status.value,
            engine.id,
            vm.link.value,
            launched = engine.launched,
            agentUpMs = upSince?.let { clock() - it }
        )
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

    private val hasCheckpoint = combine(vm.checkpoints.state, vm.active.guest) { s, guest -> s.taken != null && guest is GuestRecord.Local }.distinctUntilChanged()

    private val remoteSignals = combine(hostKey.pending, vm.active.keyRefused, vm.active.dialFailure, ::RemoteSignals)

    private val ownBanners = combine(vm.serviceRefused, vm.state, vm.status, vm.engine, combine(remoteSignals, hasCheckpoint, verdict, ::Triple)) { refused, state, status, engine, (signals, checkpoint, verdict) ->
        appBanners(
            refused,
            state.up(),
            status.phase,
            engine.capabilities,
            signals,
            slowBoot = slowToBoot(engine),
            checkpoint = if (checkpoint) ::openCheckpoint else null,
            showConsole = showConsole,
            bootMenu = ::askBootMenu,
            reviewHostKey = hostKey::review,
            copySshKey = ::copySshKey,
            start = { vm.start() }.takeIf { verdict.unmet.isEmpty() },
            retry = vm::retryNow
        )
    }

    private val jobsBanner = combine(vm.jobs.asking, vm.active.guest) { jobs, guest ->
        jobsBanner(guest.name, jobs.takeIf { guest is GuestRecord.Local }.orEmpty(), ::askForBattery, vm.jobs::decline)
    }

    override val banners: StateFlow<List<Banner>> = combine(ownBanners, vm.checkpoints.state, jobsBanner) { own, checkpoint, jobs ->
        own + checkpointBanners(checkpoint, vm.checkpoints::cancel, vm.checkpoints::dismissFailure) + jobs
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    // A disk comes with a new verdict, and a time read yesterday has no date: coming to the front reads it again.
    private val checkpointEntry = combine(vm.checkpoints.state.map { it.taken?.at }.distinctUntilChanged(), vm.active.guest, verdict, vm.features.appForeground) { taken, guest, _, _ ->
        checkpointLabel(guest is GuestRecord.Local, DiskImage.file(app).exists(), taken)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val updating = vm.controlFlow.flatMapLatest { it.updates }.map { it?.busy == true }.distinctUntilChanged()

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(combine(vm.link, updating, ::Pair), vm.state, vm.engine, verdict, checkpointEntry) { (link, updating), state, engine, verdict, checkpoint ->
        appMenuEntries(
            agentUp = link is ControlChannel.Link.Up,
            running = state.up(),
            bootMenu = engine.capabilities.bootMenu,
            canStart = verdict.unmet.isEmpty(),
            power = engine.capabilities.power,
            console = engine.capabilities.console,
            checkpoint = checkpoint,
            updating = updating,
            status = ::showStatus,
            showConsole = showConsole,
            guests = ::showGuests,
            settings = ::showSettings,
            reboot = { confirm(rebootQuestion(vm.active.guest.value.name, windowTitles()), "Reboot", vm::reboot) },
            restartBootMenu = ::askBootMenu,
            startBootMenu = { vm.start(bootMenu = true) },
            openCheckpoint = ::openCheckpoint
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    // Ahead of the flows that read them: on the main thread those run as they're made.

    /** A first screen's card on a phone that can't run the local guest. */
    internal val noVmCard = ComposeContent { ConnectCard(noLocalVm = true, onConnect = ::addMachine) }

    /** The same beside what's still missing for the local guest. */
    internal val orConnectCard = ComposeContent { ConnectCard(noLocalVm = false, onConnect = ::addMachine) }

    /** The disk this phone can use, for the form that makes it; its form offers a machine itself. */
    val disk: StateFlow<List<Requirement>> = verdict.map { listOfNotNull((it as? Verdict.NeedsSetup)?.disk) }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val requirements: StateFlow<List<RequirementPrompt>> = verdict.map(::prompts).stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun prompts(v: Verdict): List<RequirementPrompt> {
        fun listed(unmet: List<Requirement>) = unmet.map { RequirementPrompt(it, it.fix, null) }
        return when (v) {
            Verdict.Ready -> emptyList()

            is Verdict.Unreachable -> listed(v.unmet)

            is Verdict.NeedsSetup -> listed(v.grants).let { if (v.disk == null) it.endingIn(orConnectCard) else it }

            // No text of its own: the card says it all.
            is Verdict.CantRunHere -> v.unmet.map { RequirementPrompt(it, "", null) }.endingIn(noVmCard)
        }
    }

    private fun List<RequirementPrompt>.endingIn(card: FeatureContent): List<RequirementPrompt> = dropLast(1) + last().copy(content = card)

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
    private fun askForBattery() {
        val ask = Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${app.packageName}".toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { app.startActivity(ask) }.onFailure { Log.w(TAG, "can't ask for unrestricted battery use: ${it.message}") }
    }

    /** What the setup form tells someone about to wait on this engine's first boot and rebuild, or null. */
    fun setupNote(): String? = "$EMULATED_GUEST_NOTE The guest then takes a quarter of an hour or more to configure itself.".takeIf { slowToBoot(vm.engine.value) }

    /** Opens the local guest's checkpoint, to make one or to decide on it. */
    private fun openCheckpoint() = open.show(MENU_CHECKPOINT) { dismiss ->
        ComposeContent { CheckpointDialog(vm.checkpoints, vm.active.localState, checkpointBlocker, ::askKeep, ::askDiscard, dismiss) }
    }

    private fun askKeep() = askOfCheckpoint("Delete checkpoint", destructive = true, yes = vm.checkpoints::keep) { at ->
        "Delete the checkpoint from $at and keep the disk as it is? You can't go back after this."
    }

    private fun askDiscard() = askOfCheckpoint("Discard changes", destructive = true, yes = vm.checkpoints::discard) { at ->
        listOfNotNull(
            "Go back to the disk as it was at $at? Everything done in the guest since is lost, its files included.",
            "The services and packages you chose in the app go back too.".takeIf { vm.checkpoints.hasChoices() },
            closingWindows(windowTitles()).takeIf { it.isNotEmpty() }
        ).joinToString(" ")
    }

    private fun askOfCheckpoint(confirmLabel: String, destructive: Boolean, yes: () -> Unit, question: (at: String) -> String) {
        val taken = vm.checkpoints.state.value.taken ?: return
        confirm(question(checkpointTime(taken.at)), confirmLabel, destructive, yes)
    }

    /** Restarts the VM into its boot menu once the person has said yes: it isn't shut down for that. */
    private fun askBootMenu() = confirm(
        Question("Restart ${vm.active.guest.value.name} with the boot menu?", "This stops it at once, without shutting it down. ${everythingEnds(windowTitles())}"),
        "Restart",
        vm::restartWithBootMenu
    )

    /** Stops the active guest, asking [Vm.stopQuestion] first, if there is one. */
    fun askStop() {
        val question = vm.stopQuestion() ?: return vm.stop()
        val label = if (vm.status.value.boots) "Stop" else "Disconnect"
        confirm(question, label, vm::stop)
    }

    /** Stops guest [id], asking [Vm.stopQuestion] first, if there is one. */
    fun askStop(id: String) {
        val question = vm.stopQuestion(id) ?: return vm.stopGuest(id)
        val label = if (id == GuestRecord.LOCAL_ID) "Stop" else "Disconnect"
        confirm(question, label) { vm.stopGuest(id) }
    }

    /** Asks before what ends something. */
    private fun confirm(question: Question, confirmLabel: String, yes: () -> Unit) = confirm(question.text, confirmLabel, destructive = true, title = question.title, yes = yes)

    private fun confirm(question: String, confirmLabel: String, destructive: Boolean, yes: () -> Unit, title: String? = null) = open.show("app.confirm") { dismiss ->
        ComposeContent { ConfirmDialog(question, dismiss, confirmLabel = confirmLabel, destructive = destructive, title = title, onYes = yes) }
    }

    private companion object {
        const val TAG = "AppUi"
        const val DIALOG_ADD_MACHINE = "app.add-machine"
        const val DIALOG_HOST_KEY = "app.host-key"
    }
}
