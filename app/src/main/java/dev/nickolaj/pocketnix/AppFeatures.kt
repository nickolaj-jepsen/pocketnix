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
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.disk.AndroidDiskFs
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import dev.nickolaj.pocketnix.engine.disk.putInPlace
import dev.nickolaj.pocketnix.files.AndroidClipboard
import dev.nickolaj.pocketnix.files.AndroidFiles
import dev.nickolaj.pocketnix.files.AndroidStarter
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.files.ClipboardGuests
import dev.nickolaj.pocketnix.files.FilesFeature
import dev.nickolaj.pocketnix.files.Opens
import dev.nickolaj.pocketnix.forward.ForwardFeature
import dev.nickolaj.pocketnix.forward.OfferNotices
import dev.nickolaj.pocketnix.forward.OfferNotifications
import dev.nickolaj.pocketnix.forward.PortForwards
import dev.nickolaj.pocketnix.forward.PortRegistry
import dev.nickolaj.pocketnix.gui.BANNER_MONITOR
import dev.nickolaj.pocketnix.gui.DesktopApps
import dev.nickolaj.pocketnix.gui.GuestPackage
import dev.nickolaj.pocketnix.gui.GuiBackends
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.GuiSession
import dev.nickolaj.pocketnix.gui.GuiUi
import dev.nickolaj.pocketnix.gui.MENU_DESKTOP
import dev.nickolaj.pocketnix.gui.ManagedGuest
import dev.nickolaj.pocketnix.gui.PackageSearch
import dev.nickolaj.pocketnix.gui.PrefsOverrideStore
import dev.nickolaj.pocketnix.gui.Question
import dev.nickolaj.pocketnix.gui.VideoBackend
import dev.nickolaj.pocketnix.gui.stopQuestion
import dev.nickolaj.pocketnix.host.HostFeature
import dev.nickolaj.pocketnix.host.HostMonitor
import dev.nickolaj.pocketnix.host.StorageBalloon
import dev.nickolaj.pocketnix.hostfs.HostFolderLinks
import dev.nickolaj.pocketnix.hostfs.HostFsFeature
import dev.nickolaj.pocketnix.hostfs.SafFolder
import dev.nickolaj.pocketnix.hostfs.SharedFolders
import dev.nickolaj.pocketnix.managed.BANNER_UPDATES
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
import dev.nickolaj.pocketnix.managed.SetupCard
import dev.nickolaj.pocketnix.managed.UpdatesDialog
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.service.SetupService
import dev.nickolaj.pocketnix.terminal.FontCache
import dev.nickolaj.pocketnix.terminal.MENU_REOPEN_ENDED
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalActions
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.TerminalLinks
import dev.nickolaj.pocketnix.terminal.TerminalSettings
import dev.nickolaj.pocketnix.terminal.TerminalUi
import dev.nickolaj.pocketnix.terminal.appTabs
import dev.nickolaj.pocketnix.terminal.terminalEngine
import dev.nickolaj.pocketnix.ui.MainUiOrder
import dev.nickolaj.pocketnix.ui.ranked
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/** The order on screen across contributors, which no contributor can state: the entries' and the banners'. */
internal val mainUiOrder = MainUiOrder(
    // A forward's errors have an id each, unnamed here: they come first.
    banners = { list -> list.sortedBy { BANNER_ORDER.indexOf(it.id) } },
    menu = { ranked(it, MENU_ORDER) { e -> e.id } }
)

private val MENU_ORDER = listOf(
    MENU_STATUS,
    MENU_CONSOLE,
    MENU_UPDATES,
    MENU_CONFIGURE,
    MENU_CHECKPOINT,
    MENU_DESKTOP,
    MENU_REOPEN_ENDED,
    MENU_REBOOT,
    MENU_RESTART_BOOT_MENU,
    MENU_START_BOOT_MENU,
    MENU_GUESTS,
    MENU_SETTINGS
)

private val BANNER_ORDER = listOf(BANNER_HOST_KEY, BANNER_FAILED, BANNER_SERVICE_REFUSED, BANNER_AGENT_LATE, BANNER_CHECKPOINT, BANNER_MONITOR, BANNER_UPDATES, BANNER_NOTIFICATIONS_OFF, BANNER_JOBS, BANNER_SLOW_BOOT)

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

/** [ClipboardGuests] over the guest list, [connectionOf] and each guest's file of [Settings.PREFS]. */
private class AppClipboardGuests(
    private val prefs: (String) -> KnobPrefs,
    private val active: () -> GuestRecord,
    private val connectionOf: (GuestRecord) -> Connection
) : ClipboardGuests {
    override val saved get() = active()
    override val connected get() = connectionOf(active()).record
    override val engine get() = connectionOf(active()).capabilities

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

/** [ManagedGuest] on the app's [managed] feature. */
internal class ManagedGuestOf(private val managed: ManagedFeature) : ManagedGuest {
    override val desktopApps = managed.choices.map { c ->
        c.selections?.let {
            when {
                Wire.ServiceId.GUI.id !in it.services -> DesktopApps.OFF
                c.waiting -> DesktopApps.COMING
                else -> DesktopApps.ON
            }
        }
    }
    override val kept = managed.choices.map { it.packages }

    override suspend fun packages(): PackageSearch {
        val all = managed.index.packages()
        return PackageSearch { query, limit -> PackageIndex.search(all, query, limit).map { GuestPackage(it.attr, it.version, it.description) } }
    }

    override suspend fun run(attr: String, allowBuilds: Boolean) = managed.run(attr, allowBuilds)

    override suspend fun keep(attr: String, allowBuilds: Boolean) = managed.addPackage(attr, allowBuilds)
}

/** Why a switch to another host must wait during [setup], which makes the local guest's disk and then starts it. */
internal fun switchBlocker(setup: ManagedFeature.Setup): String? = "A setup is under way; switch hosts when it's done.".takeIf { setup is ManagedFeature.Setup.Working }

/** Narrow late-bound dependencies [AppFeatures] needs from [Vm] after construction. */
internal interface AppFeatureHost {
    val capabilities: StateFlow<EngineCapabilities>
    val connection: Connection
    fun connectionOf(guest: GuestRecord): Connection = connection
    val checkpointAllocated: Long
    val unattendedJob: Boolean
    val disk: StateFlow<List<Requirement>>
    fun setupNote(): String?

    /** Starts or connects the guest, if it can. */
    fun connect()
    fun reboot()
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
    /** The host of these features, reached lazily after [Vm] finishes building. */
    private val host: AppFeatureHost,
    dialer: () -> AgentDialer?,
    /** The guest these features belong to; defaults to [GuestStore.active] for single-session callers. */
    private val guest: () -> GuestRecord = { guests.active.value },
    /** Shared process-wide notification feature, when running multiple concurrent sessions. */
    private val sharedNotify: NotifyFeature? = null,
    /** Shared port ledger across concurrent sessions; its own if omitted. */
    private val portRegistry: PortRegistry = PortRegistry(),
    /** Where the offers of every session show; its own if omitted. */
    offerNotices: OfferNotices? = null,
    /** Whether this session's guest is currently focused; gates clipboard sync and the recent apps on the home screen. */
    private val isFocused: () -> Boolean = { true },
    /** Shared notification poster; created if omitted. */
    guestNotifications: GuestNotifications? = null
) {

    private val appVersion = appInfo.helloName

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
        },
        hostName = { guest().name }
    )

    internal val terminal = TerminalFeature(
        appTabs(app, console, appVersion, hostName = { guest().name }, guestId = { guest().id }) { terminalEngine(settings[KnobRegistry.terminalEngine]) },
        FontCache(File(app.cacheDir, "fonts"), appVersion),
        control,
        dialer,
        appVersion,
        { settings.terminalColors },
        { settings.terminalColors = it },
        listOf(KnobRegistry.textSize, KnobRegistry.keepScreenOn, KnobRegistry.terminalEngine),
        guestId = { guest().id },
        actions = terminalActions,
        uiOf = { f -> TerminalUi(f, control, scope, TerminalSettings(settings, KnobRegistry.textSize, KnobRegistry.keepScreenOn), terminalActions, host.capabilities, host::connect) },
        firstTab = { guest() !is GuestRecord.Local || !host.unattendedJob },
        hostName = { guest().name }
    )
    internal val audio = AudioFeature(GuestAudio(appVersion), KnobRegistry.audio)
    private val forward = ForwardFeature(PortForwards(appVersion), offerNotices ?: OfferNotifications(app), scope, registry = portRegistry)
    private val notifications = guestNotifications ?: GuestNotifications(app, guests)
    internal val notify = sharedNotify ?: NotifyFeature(notifications)
    private val notifyEntry: Feature = sharedNotify?.sessionAdapter(guest().id) ?: notify
    private val opens = Opens(AppForeground.process.visible, AndroidStarter(app) { title, body, start -> notifications.notice(guest().id, title, body, start) }, { guest().id }, { guest().name })
    private val files = FilesFeature(opens, appVersion, AndroidFiles(app))
    internal val clipboard = ClipboardFeature(AndroidClipboard(app), appVersion, AppClipboardGuests(prefs, guest, host::connectionOf), isFocused)
    private val hostFeature = HostFeature(HostMonitor(app))
    internal val managed = ManagedFeature(AndroidManaged(app, { host.checkpointAllocated }) { SetupService.start(app) }, ManagedPrefs(app, guest), appInfo, settings, KnobRegistry.releaseUrl, scope) { f ->
        ManagedUi(
            f,
            control,
            scope,
            host.disk,
            DiskImage.REQUIREMENT,
            host.capabilities,
            ManagedScreens(
                updates = { back, dismiss -> ComposeContent { UpdatesDialog(f, control, hostFeature.source.state, { rebootQuestion(guest().name, windowTitles()).run { "$title $text" } }, { host.reboot() }, dismiss, back) } },
                configure = { back, dismiss -> ComposeContent { ManagedDialog(f, control, hostFeature.source.state, dismiss, back) } },
                setup = setupForm
            )
        )
    }

    /** The form that makes the local guest's disk. */
    val setupForm = ComposeContent { SetupCard(emulatedNote = host.setupNote()) }

    private val folders = SharedFolders(app, guest, { guests.guests.value })
    internal val hostFs = HostFsFeature(
        folders,
        HostFolderLinks(control, appVersion) { SafFolder(app.contentResolver, it.uri.toUri()) }
    )
    private val session = GuiSession(app, appVersion, guest, inFront = isFocused)
    private val backends = GuiBackends(session, VideoBackend(app, appVersion, guest), scope)

    internal val gui = GuiFeature(
        backends,
        KnobRegistry.guiHashes,
        KnobRegistry.guiBackend,
        KnobRegistry.guiVideoEncoding,
        { command -> terminal.openTab(command = command) != null },
        clipboard::focused,
        ManagedGuestOf(managed),
        uiOf = { f -> GuiUi(f.backends, app, control, scope) }
    )

    /** The terminals, which [StripStore] reports focus back to. */
    val tabs: Tabs get() = terminal.tabs

    /** The GUI window id corresponding to [key], or 0 when [key] is not a GUI window in the strip. */
    fun guiWindowId(key: dev.nickolaj.pocketnix.core.WindowKey): Int = backends.windowOf(key)

    /** In attach order; they detach in reverse. */
    val list: List<Feature> = listOf(hostFeature, terminal, forward, audio, notifyEntry, hostFs, files, clipboard, managed, gui)

    /** The managed choices of the local guest, whichever is active. */
    val localManaged: ManagedStore = ManagedPrefs(app) { guests.local }

    /** A setup's progress, whose end made the disk. */
    val setup: StateFlow<ManagedFeature.Setup> get() = managed.setup

    /** The clipboard's consent, for its row in the settings. */
    val clipboardOptIn: Knob<Boolean> get() = clipboard.optIn

    /** The guest windows' titles, for a question that ends them. */
    fun windowTitles(): List<String> = gui.backend.windowTitles()

    /** Whether the active guest, whose config is [config], has a GUI, or gets one from a rebuild its selections still wait for. */
    fun hasGui(config: GuestConfig): Boolean = config.gui?.enable == true ||
        (config.managedFlake != null && managed.store.rebuildPending && managed.store.selections?.services.orEmpty().contains(Wire.ServiceId.GUI.id))

    /** What a guest keeps outside its files. */
    fun guestData(): GuestData = AndroidGuestData(app, folders)

    /** Why a switch must wait now. */
    fun switchBlocker(): String? = switchBlocker(managed.setup.value)

    /** Why the disk mustn't be copied or replaced by a checkpoint now: a setup makes one of its own. */
    fun checkpointBlocker(): String? = "A setup is under way; try again when it's done.".takeIf { managed.setup.value is ManagedFeature.Setup.Working }

    /** Emits when [inUse] may have changed. */
    val useChanges: Flow<*> = combine(terminal.tabs.tabs, terminal.tabs.closing, terminal.tabs.revision, backends.stripWindows) { _, _, _, _ -> }

    /** A terminal tab's session runs in the active guest, or a window of it is open. */
    fun inUse(): Boolean = terminalRuns() || windowTitles().isNotEmpty()

    private fun terminalRuns() = terminal.tabs.open().any { it.kind is Tab.Kind.Pty && it.model.running }

    /**
     * [Vm.stopQuestion] for the active guest, [name], which the app has [power] over or not: only with it does a stop end
     * what runs in a terminal whose stream was lost.
     */
    fun stopQuestion(power: Boolean, name: String): Question? = stopQuestion(windowTitles(), terminalRuns() || (power && terminal.runsDetached), power, terminal.keepsSessions, name)

    /** [TerminalFeature.ensureTab]. */
    fun ensureTab() = terminal.ensureTab()

    /** Opens the console, which a boot menu shows in, and goes to it. */
    fun showConsole() = terminal.tabs.select(terminal.tabs.console.id)
}
