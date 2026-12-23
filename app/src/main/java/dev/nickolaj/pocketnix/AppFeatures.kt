package dev.nickolaj.pocketnix

import android.content.Context
import androidx.core.net.toUri
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.agent.GuestConfig
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.audio.AudioFeature
import dev.nickolaj.pocketnix.audio.GuestAudio
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.TabEntry
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.MemoryLimit
import dev.nickolaj.pocketnix.engine.disk.AndroidDiskFs
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.disk.putInPlace
import dev.nickolaj.pocketnix.engine.engineLine
import dev.nickolaj.pocketnix.files.AndroidClipboard
import dev.nickolaj.pocketnix.files.AndroidFiles
import dev.nickolaj.pocketnix.files.AndroidStarter
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.files.ClipboardGuests
import dev.nickolaj.pocketnix.files.FilesFeature
import dev.nickolaj.pocketnix.files.Opens
import dev.nickolaj.pocketnix.forward.ForwardFeature
import dev.nickolaj.pocketnix.forward.OfferNotifications
import dev.nickolaj.pocketnix.forward.PortForwards
import dev.nickolaj.pocketnix.gui.GuestPackage
import dev.nickolaj.pocketnix.gui.GuiBackends
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.GuiSession
import dev.nickolaj.pocketnix.gui.GuiUi
import dev.nickolaj.pocketnix.gui.MENU_APPS
import dev.nickolaj.pocketnix.gui.MENU_DESKTOP
import dev.nickolaj.pocketnix.gui.MENU_MOVE_OUT
import dev.nickolaj.pocketnix.gui.ManagedGuest
import dev.nickolaj.pocketnix.gui.PackageSearch
import dev.nickolaj.pocketnix.gui.PrefsOverrideStore
import dev.nickolaj.pocketnix.gui.TabStripItem
import dev.nickolaj.pocketnix.gui.VideoBackend
import dev.nickolaj.pocketnix.gui.WindowTab
import dev.nickolaj.pocketnix.gui.WindowTarget
import dev.nickolaj.pocketnix.gui.tabStrip
import dev.nickolaj.pocketnix.gui.windowTabEntry
import dev.nickolaj.pocketnix.host.HostFeature
import dev.nickolaj.pocketnix.host.HostMonitor
import dev.nickolaj.pocketnix.host.StorageBalloon
import dev.nickolaj.pocketnix.hostfs.HostFolderLinks
import dev.nickolaj.pocketnix.hostfs.HostFsFeature
import dev.nickolaj.pocketnix.hostfs.SafFolder
import dev.nickolaj.pocketnix.hostfs.SharedFolders
import dev.nickolaj.pocketnix.managed.BANNER_UPDATES
import dev.nickolaj.pocketnix.managed.CONFIGURE
import dev.nickolaj.pocketnix.managed.MENU_CONFIGURE
import dev.nickolaj.pocketnix.managed.MENU_UPDATES
import dev.nickolaj.pocketnix.managed.ManagedDialog
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.managed.ManagedPhone
import dev.nickolaj.pocketnix.managed.ManagedPrefs
import dev.nickolaj.pocketnix.managed.ManagedScreens
import dev.nickolaj.pocketnix.managed.ManagedStore
import dev.nickolaj.pocketnix.managed.ManagedUi
import dev.nickolaj.pocketnix.managed.PackageIndex
import dev.nickolaj.pocketnix.managed.SERVICES
import dev.nickolaj.pocketnix.managed.STATUS_UPDATE
import dev.nickolaj.pocketnix.managed.SetupCard
import dev.nickolaj.pocketnix.managed.UpdatesDialog
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.service.SetupService
import dev.nickolaj.pocketnix.terminal.FontCache
import dev.nickolaj.pocketnix.terminal.MENU_COMMANDS
import dev.nickolaj.pocketnix.terminal.MENU_KEEP_SCREEN_ON
import dev.nickolaj.pocketnix.terminal.MENU_REOPEN_ENDED
import dev.nickolaj.pocketnix.terminal.STATUS_COMPOSER
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalActions
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.TerminalLinks
import dev.nickolaj.pocketnix.terminal.TerminalSettings
import dev.nickolaj.pocketnix.terminal.TerminalUi
import dev.nickolaj.pocketnix.terminal.appTabs
import dev.nickolaj.pocketnix.terminal.terminalEngine
import dev.nickolaj.pocketnix.terminal.terminalTabEntry
import dev.nickolaj.pocketnix.ui.MainUiOrder
import dev.nickolaj.pocketnix.ui.ranked
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONObject

/** [stats] with what [AppFeatures.debugStats] adds. */
internal fun statsJson(stats: JSONObject, launched: Launched?): JSONObject = stats.put("guestRam", launched?.guestRam ?: false).put("gpu", launched?.gpu)

/**
 * The order on screen across contributors, which no contributor can state:
 * the ⋮ menu's and the status bar's, the banners', and the tab strip's from
 * [tabs].
 */
internal fun mainUiOrder(tabs: (List<TabEntry>) -> List<TabEntry> = { it }) = MainUiOrder(
    // A forward's errors have an id each, unnamed here: they come first.
    banners = { list -> list.sortedBy { BANNER_ORDER.indexOf(it.id) } },
    menu = { ranked(it, MENU_ORDER) { e -> e.id } },
    tabs = tabs
)

/**
 * [entries] as the tab strip shows them: each window after the terminal it
 * follows ([tabStrip]), [terminals] being each tab's id and agent id, and last
 * what's neither.
 */
internal fun tabStripOrder(entries: List<TabEntry>, terminals: List<Pair<Int, String>>, windows: List<WindowTab>): List<TabEntry> {
    val strip = tabStrip(terminals, { it.second }, windows).map { item ->
        when (item) {
            is TabStripItem.Terminal -> terminalTabEntry(item.tab.first)
            is TabStripItem.Window -> windowTabEntry(item.window.id)
        }
    }
    return ranked(entries, strip) { it.id }
}

private val MENU_ORDER = listOf(
    STATUS_UPDATE,
    STATUS_COMPOSER,
    MENU_DESKTOP,
    MENU_APPS,
    MENU_MOVE_OUT,
    MENU_REOPEN_ENDED,
    MENU_COMMANDS,
    MENU_CONFIGURE,
    MENU_UPDATES,
    MENU_CHECKPOINT,
    MENU_GUESTS,
    MENU_SETTINGS,
    MENU_KEEP_SCREEN_ON,
    MENU_REBOOT,
    MENU_RESTART_BOOT_MENU,
    MENU_START_BOOT_MENU,
    MENU_ABOUT
)

/** How late Android may write the record of a process's end. */
private const val EXIT_RECORD_MS = 1_000L

private val BANNER_ORDER = listOf(BANNER_HOST_KEY, BANNER_REMOTE_FAILED, BANNER_SERVICE_REFUSED, BANNER_AGENT_LATE, BANNER_CHECKPOINT, BANNER_UPDATES, BANNER_JOBS)

/** The base names of a guest's preference files; a remote's are named by [GuestRecord.prefsName]. */
internal val PER_GUEST_PREFS = listOf(Settings.PREFS, ManagedPrefs.PREFS, PrefsOverrideStore.PREFS, SharedFolders.PREFS)

/** [GuestData] in the app's preferences and SAF permissions. */
internal class AndroidGuestData(private val context: Context, private val folders: SharedFolders) : GuestData {
    override fun delete(guest: GuestRecord.Remote) {
        // While its list is there to read.
        folders.forget(guest)
        for (base in PER_GUEST_PREFS) context.deleteSharedPreferences(guest.prefsName(base))
    }
}

/** [ClipboardGuests] over the guest list, [connection] and each guest's file of [Settings.PREFS]. */
private class AppClipboardGuests(private val prefs: (String) -> KnobPrefs, private val active: () -> GuestRecord, private val connection: () -> Connection) : ClipboardGuests {
    override val saved get() = active()
    override val connected get() = connection().record
    override val engine get() = connection().capabilities

    override fun read(guest: GuestRecord, key: String) = of(guest).read(key, KnobType.STRING) as String?

    override fun write(guest: GuestRecord, key: String, value: String) = of(guest).write(key, value)

    override fun remove(guest: GuestRecord, key: String) = of(guest).remove(key)

    private fun of(guest: GuestRecord) = prefs(guest.prefsName(Settings.PREFS))
}

/** [ManagedPhone] on the app's [context]; [checkpoint] is what that takes beside the disk, in bytes, and [startKeeper] starts what keeps the process alive. */
private class AndroidManaged(private val context: Context, private val checkpoint: () -> Long, private val startKeeper: () -> Unit) : ManagedPhone {
    override val disk: File get() = DiskImage.file(context)
    override val packageDir: File get() = File(context.filesDir, "packages")

    // The base image is this app's release, whose agent has the storage balloon.
    override fun grow(part: File) = DiskImage.grow(context, part, balloon = true, reserve = StorageBalloon.RESERVE)

    override fun putInPlace(part: File, check: () -> Unit) = AndroidDiskFs(context.filesDir).putInPlace(part, disk, check)

    override fun keepAlive() = startKeeper()

    override fun diskAllocated(): Long = DiskImage.allocated(context) + checkpoint()

    override fun freeGb(): Int = DiskImage.freeGb(context)
}

/** What turns GUI apps on in a managed guest, which the user never writes a flake for: the app's switch. */
internal val MANAGED_GUI_SWITCH = "${SERVICES.first { it.id == "gui" }.label} in ⋮ → $CONFIGURE"

/** [ManagedGuest] on the app's [managed] feature. */
internal class ManagedGuestOf(private val managed: ManagedFeature) : ManagedGuest {
    override val hasSelections get() = managed.store.selections != null
    override val guiSwitch get() = MANAGED_GUI_SWITCH
    override val kept get() = managed.store.packages

    override suspend fun packages(): PackageSearch {
        val all = managed.index.packages()
        return PackageSearch { query, limit -> PackageIndex.search(all, query, limit).map { GuestPackage(it.attr, it.version, it.description) } }
    }

    override suspend fun run(attr: String, allowBuilds: Boolean) = managed.run(attr, allowBuilds)

    override suspend fun keep(attr: String, allowBuilds: Boolean) = managed.addPackage(attr, allowBuilds)
}

/**
 * The app's features, listed in code as R8 would shrink what reflection finds
 * ([list]), and the wiring between them, as one can't reach another itself.
 */
internal class AppFeatures(
    private val app: Context,
    scope: CoroutineScope,
    appInfo: AppInfo,
    private val settings: Settings,
    private val guests: GuestStore,
    private val console: ConsoleLog,
    private val control: ControlChannel,
    /** A preference file by its name. */
    prefs: (String) -> KnobPrefs,
    /** The host of these features, reached by their UI once it's built. */
    private val vm: () -> Vm,
    dialer: () -> AgentDialer?
) {
    /** The limiter kill this process told the user of, for the debug dump. */
    @Volatile private var limiterKill: LimiterKills.Exit? = null

    private val appVersion = appInfo.helloName
    private val hostname = { control.config.value?.hostname }

    // Reaches the features built below only when a link is opened.
    private val terminalActions = TerminalActions(
        app,
        scope,
        control,
        object : TerminalLinks {
            override fun openUrl(url: String) = opens.openUrl(url, chosen = true)

            override fun openDocument(path: String) = opens.openDocument(path, chosen = true)

            override fun shareText(text: String, name: String) = opens.shareText(text, name)

            override fun listening() = forward.listeningForwards()

            override fun offerable() = forward.offers.value.listening

            override suspend fun forward(port: Int): Forward = forward.forwardForLink(port)
        }
    )

    private val terminal = TerminalFeature(
        appTabs(app, console, appVersion, hostname) { terminalEngine(settings[KnobRegistry.terminalEngine]) },
        FontCache(File(app.cacheDir, "fonts"), appVersion),
        control,
        dialer,
        appVersion,
        { settings.terminalColors },
        { settings.terminalColors = it },
        listOf(KnobRegistry.textSize, KnobRegistry.keepScreenOn, KnobRegistry.terminalEngine),
        guestId = { guests.active.value.id },
        actions = terminalActions,
        uiOf = { f -> TerminalUi(f, control, scope, TerminalSettings(settings, KnobRegistry.textSize, KnobRegistry.keepScreenOn), terminalActions, shownWindow, vm().active.capabilities, settings.flow(KnobRegistry.shell)) },
        firstTab = { guests.active.value !is GuestRecord.Local || !vm().jobs.unattended }
    )
    private val audio = AudioFeature(GuestAudio(appVersion), KnobRegistry.audio)
    private val forward = ForwardFeature(PortForwards(appVersion), OfferNotifications(app), scope)
    private val notifications = GuestNotifications(app, hostname, guests)
    private val notify = NotifyFeature(notifications)
    private val opens = Opens(AppForeground.process.visible, AndroidStarter(app, notifications::notice), hostname)
    private val files = FilesFeature(opens, appVersion, AndroidFiles(app))
    private val clipboard = ClipboardFeature(AndroidClipboard(app), appVersion, AppClipboardGuests(prefs, { guests.active.value }) { vm().active.connection.value })
    private val host = HostFeature(HostMonitor(app))
    private val managed = ManagedFeature(AndroidManaged(app, { vm().checkpoints.state.value.taken?.allocated ?: 0L }) { SetupService.start(app) }, ManagedPrefs(app) { guests.active.value }, appInfo, settings, KnobRegistry.releaseUrl, scope) { f ->
        ManagedUi(
            f,
            control,
            scope,
            vm().appUi.disk,
            DiskImage.REQUIREMENT,
            vm().active.capabilities,
            ManagedScreens(
                updates = { dismiss -> ComposeContent { UpdatesDialog(host.source.state, { vm().reboot() }, dismiss) } },
                configure = { dismiss -> ComposeContent { ManagedDialog(dismiss) } },
                setup = setupForm
            )
        )
    }

    /** The form that makes the local guest's disk. */
    val setupForm = ComposeContent { SetupCard(onConnect = { vm().appUi.addMachine() }, emulatedNote = vm().appUi.setupNote()) }

    private val folders = SharedFolders(app, { guests.active.value }, { guests.guests.value })
    private val hostFs = HostFsFeature(
        folders,
        HostFolderLinks(control, appVersion) { SafFolder(app.contentResolver, it.uri.toUri()) }
    )
    private val session = GuiSession(app, appVersion, { guests.active.value })
    private val backends = GuiBackends(session, VideoBackend(app, appVersion, { guests.active.value }), scope)

    // A window that just left its tab may still be selected for a moment.
    private val shownWindow: StateFlow<Int> = combine(terminal.tabs.selectedWindow, backends.tabWindows) { selected, windows -> selected.takeIf { id -> windows.any { it.id == id } } ?: 0 }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    private val gui = GuiFeature(
        backends,
        KnobRegistry.guiHashes,
        KnobRegistry.guiBackend,
        KnobRegistry.guiVideoEncoding,
        scope,
        terminal.tabs::selectWindow,
        terminal.tabs::windowsChanged,
        { terminal.tabs.windowTargets().map { WindowTarget(it.agentId, it.title) } },
        { command -> terminal.openTab(command = command) != null },
        clipboard::focused,
        ManagedGuestOf(managed),
        uiOf = { f -> GuiUi(f.backends, app, control, scope, shownWindow, terminal.tabs::selectWindow) }
    )

    init {
        session.guestSelectTab = { terminal.tabs.selectWindow(it, byGuest = true) }
        scope.launch { settings.flow(KnobRegistry.shell).collect { session.shell = it } }
    }

    /** What the shell's strip shares with the old main screen: which tab or window is shown. */
    val tabs: Tabs get() = terminal.tabs

    /** The guest windows in the main screen, over both backends, at this moment. */
    fun guestWindows(): List<WindowTab> = session.windows.value.inApp + backends.video.tabWindows.value

    /** In attach order; they detach in reverse. */
    val list: List<Feature> = listOf(host, terminal, forward, audio, notify, hostFs, files, clipboard, managed, gui)

    /** The managed choices of the local guest, whichever is active. */
    val localManaged: ManagedStore = ManagedPrefs(app) { guests.local }

    /** A setup's progress, whose end made the disk. */
    val setup: StateFlow<ManagedFeature.Setup> get() = managed.setup

    /** How the main screen orders what the features contribute: see [mainUiOrder]. */
    val uiOrder = mainUiOrder { entries -> tabStripOrder(entries, terminal.tabs.all().map { it.id to it.agentId }, backends.tabWindows.value) }

    /** The clipboard's consent, for its row in the settings. */
    val clipboardOptIn: Knob<Boolean> get() = clipboard.optIn

    /** The guest windows' titles, for a question that ends them. */
    fun windowTitles(): List<String> = gui.backend.windowTitles()

    /** Whether the active guest, whose config is [config], has a GUI, or gets one from a rebuild its selections still wait for. */
    fun hasGui(config: GuestConfig): Boolean = config.gui?.enable == true ||
        (config.managedFlake != null && managed.store.rebuildPending && managed.store.selections?.services.orEmpty().contains(Wire.ServiceId.GUI.id))

    /** What a guest keeps outside its files. */
    fun guestData(): GuestData = AndroidGuestData(app, folders)

    /** Why a switch must wait now: a setup makes the local guest's disk and then starts it. */
    fun switchBlocker(): String? = "A setup is under way; switch guests when it's done.".takeIf { managed.setup.value is ManagedFeature.Setup.Working }

    /** Why the disk mustn't be copied or replaced by a checkpoint now: a setup makes one of its own. */
    fun checkpointBlocker(): String? = "A setup is under way; try again when it's done.".takeIf { managed.setup.value is ManagedFeature.Setup.Working }

    /** Emits when [inUse] may have changed. */
    val useChanges: Flow<*> = combine(terminal.tabs.tabs, terminal.tabs.revision, backends.tabWindows) { _, _, _ -> }

    /** A terminal tab's session runs in the active guest, or a window of it is open. */
    fun inUse(): Boolean = terminal.tabs.all().any { it.kind is Tab.Kind.Pty && it.model.running } || windowTitles().isNotEmpty()

    /** [TerminalFeature.ensureTab]. */
    fun ensureTab() = terminal.ensureTab()

    /** Selects the console tab, which a boot menu shows in. */
    fun showConsole() = terminal.tabs.select(terminal.tabs.console.id)

    /**
     * The control dump: the VM's own line, the guests and the local VM's state
     * behind them, which process that runs in, the watched guests' links ([Watches.dump]), [checkpoint]'s line, [jobs]' and [sshKey]'s, then the terminal background and where it came from, what
     * the last launch ([Launched]) gave the VM and the guest sound's stream, the shell's strip ([stripLine]), the features' lines
     * ([featureLines]), the updates' log's last [lines], the last [lines] of
     * every tab's transcript (only tab [only]'s if given) and, for all tabs,
     * the GUI windows. On the main thread.
     */
    fun debugDump(state: VmState, phase: VmPhase, active: ActiveGuest, checkpoint: String, jobs: String, sshKey: String, featureLines: List<String>, only: Int?, lines: Int): List<String> = dumpLines(state, phase, active, checkpoint, jobs, sshKey, featureLines, only, lines).map { peerText(it, Int.MAX_VALUE) }

    // Peers' text goes in here, and it all reaches the terminal that asked.
    private fun dumpLines(state: VmState, phase: VmPhase, active: ActiveGuest, checkpoint: String, jobs: String, sshKey: String, featureLines: List<String>, only: Int?, lines: Int): List<String> = buildList {
        val engine = active.engine.value
        // The CLI's vmStateField, vmPhaseRunning and dumpPhase read this line's start.
        add("state=$state phase=$phase link=${control.link.value} host=${control.config.value?.hostname}")
        add("guests active=${active.guest.value.id} all=${active.guests.value.joinToString(",") { it.id }} local=${active.local.state.value} localEngine=${active.local.id}")
        add("vm process=${if (active.local.ownProcess) "own" else "app"}")
        addAll(vm().watches.dump())
        add(checkpoint)
        add(jobs)
        add(sshKey)
        add(terminal.themeLine())
        add("${engineLine(engine.launched)} audio=${audio.status.name.lowercase()}")
        // The CLI's dumpReboots reads this line.
        add("guest reboots=${engine.guestReboots}")
        add(stripLine(vm().strip.strip.value))
        limiterKill?.let { add("limiter kill at=${it.timestamp} description=${it.description}") }
        addAll(featureLines)
        for (line in managed.log(lines)) add("|log| $line")
        addAll(terminal.tabLines(only, lines))
        if (only == null) for (line in gui.backend.dump()) add("gui $line")
    }

    /**
     * Puts a kill of the VM by Android's memory limiter that the user hasn't heard of on the console and in a notification.
     * [justNow]: the VM's process has only just ended, so Android may still be writing its record.
     */
    fun tellLimiterKill(scope: CoroutineScope, justNow: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            if (tellNewLimiterKill() || !justNow) return@launch
            delay(EXIT_RECORD_MS)
            tellNewLimiterKill()
        }
    }

    private fun tellNewLimiterKill(): Boolean {
        val appHoldsVm = !settings[KnobRegistry.vmProcess]
        val kill = LimiterKills.newest(LimiterKills.read(app), settings.limiterKillSeen) { isVmProcess(it) || appHoldsVm } ?: return false
        settings.limiterKillSeen = kill.timestamp
        limiterKill = kill
        console.append("\r\n[pocketnix: ${LimiterKills.MESSAGE}]\r\n")
        LimiterKills.notify(app)
        return true
    }

    /** Warns on the console of a local VM of [memoryMb], its engine holding [besideRamMib] more, bigger than Android's memory limit lets run out of front. */
    fun warnMemoryLimit(memoryMb: Int, besideRamMib: Int) {
        MemoryLimit.read(app)?.warning(memoryMb, besideRamMib)?.let { console.append("\r\n[pocketnix: $it]\r\n") }
    }

    /** The active GUI backend's [GuiBackend.stats] as JSON, with `guestRam` (false without a launch: frames cross as pixels), once there is a launch ([launched]) `gpu`, and the tabs' under `terminal` ([TerminalFeature.debugStats]). */
    fun debugStats(launched: Launched?): String = statsJson(gui.backend.stats(), launched).put("terminal", terminal.debugStats()).toString()
}
