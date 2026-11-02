package dev.nickolaj.pocketnix

import android.content.Context
import androidx.core.net.toUri
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.FontCache
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.audio.AudioFeature
import dev.nickolaj.pocketnix.audio.GuestAudio
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.engineLine
import dev.nickolaj.pocketnix.files.AndroidClipboard
import dev.nickolaj.pocketnix.files.AndroidFiles
import dev.nickolaj.pocketnix.files.AndroidStarter
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.files.FilesFeature
import dev.nickolaj.pocketnix.files.Opens
import dev.nickolaj.pocketnix.forward.ForwardFeature
import dev.nickolaj.pocketnix.forward.OfferNotifications
import dev.nickolaj.pocketnix.forward.PortForwards
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.GuiSession
import dev.nickolaj.pocketnix.gui.WindowTarget
import dev.nickolaj.pocketnix.host.HostFeature
import dev.nickolaj.pocketnix.host.HostMonitor
import dev.nickolaj.pocketnix.hostfs.HostFolderLinks
import dev.nickolaj.pocketnix.hostfs.HostFsFeature
import dev.nickolaj.pocketnix.hostfs.SafFolder
import dev.nickolaj.pocketnix.hostfs.SharedFolders
import dev.nickolaj.pocketnix.managed.AndroidManaged
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.managed.ManagedPrefs
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.service.SetupService
import dev.nickolaj.pocketnix.terminal.TabAlerts
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.TerminalActions
import java.io.File
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject

/**
 * The app's features, listed in code as R8 would shrink what reflection finds
 * ([list]), and the wiring between them, as one can't reach another itself.
 */
internal class AppFeatures(
    app: Context,
    scope: CoroutineScope,
    appInfo: AppInfo,
    settings: Settings,
    console: ConsoleLog,
    control: ControlChannel,
    dialer: () -> AgentDialer?
) {
    private val appVersion = appInfo.helloName
    private val hostname = { control.config.value?.hostname }

    private val terminal = TerminalFeature(
        Tabs(app, console.backend(), appVersion).apply { alerts = TabAlerts(app, hostname) },
        FontCache(File(app.cacheDir, "fonts"), appVersion),
        control,
        dialer,
        appVersion,
        settings.terminalColors,
        { settings.terminalColors = it },
        listOf(KnobRegistry.textSize, KnobRegistry.keepScreenOn)
    )
    private val audio = AudioFeature(GuestAudio(appVersion), KnobRegistry.audio)
    private val forward = ForwardFeature(PortForwards(appVersion), OfferNotifications(app), scope)
    private val notifications = GuestNotifications(app, hostname)
    private val notify = NotifyFeature(notifications)
    private val opens = Opens(AppForeground.process.visible, AndroidStarter(app, notifications::notice), hostname)
    private val files = FilesFeature(opens, appVersion, AndroidFiles(app))
    private val clipboard = ClipboardFeature(AndroidClipboard(app), appVersion)
    private val host = HostFeature(HostMonitor(app))
    private val managed = ManagedFeature(AndroidManaged(app) { SetupService.start(app) }, ManagedPrefs(app), appInfo, settings, KnobRegistry.releaseUrl, scope)

    /** Android folders mounted in the guest. */
    val sharedFolders = SharedFolders(app)
    private val hostFs = HostFsFeature(
        sharedFolders.folders,
        HostFolderLinks(control, appVersion) { SafFolder(app.contentResolver, it.uri.toUri()) }
    )
    private val gui = GuiFeature(
        GuiSession(app, appVersion),
        KnobRegistry.guiHashes,
        scope,
        terminal.tabs::selectWindow,
        terminal.tabs::windowsChanged,
        { terminal.tabs.windowTargets().map { WindowTarget(it.agentId, it.title) } },
        { command -> terminal.openTab(command = command) != null },
        clipboard::clipboardSeen
    )

    /** In attach order; they detach in reverse. */
    val list: List<Feature> = listOf(host, terminal, forward, audio, notify, hostFs, files, clipboard, managed, gui)

    /** Links and shares from the terminal: see [TerminalActions]. */
    val terminalActions = TerminalActions(app, scope, opens, hostname, forward::listeningForwards, { forward.offers.value.listening }, forward::forwardForLink) { path ->
        control.call(JSONObject().put("type", Wire.TYPE_RESOLVE_PATH).put("path", path)).optString("path")
    }

    /** Selects the console tab, which a boot menu shows in. */
    fun showConsole() = terminal.tabs.select(terminal.tabs.console.id)

    /**
     * The control dump: [first], the VM's own line, then the terminal
     * background and where it came from, what the last launch ([launched])
     * gave the VM and the guest sound's stream, the features' lines
     * ([featureLines]), the updates' log's last [lines], the last [lines] of
     * every tab's transcript (only tab [only]'s if given) and, for all tabs,
     * the GUI windows. On the main thread.
     */
    fun debugDump(first: String, launched: Launched?, featureLines: List<String>, only: Int?, lines: Int): List<String> = buildList {
        add(first)
        add(terminal.themeLine())
        add("${engineLine(launched)} audio=${audio.status.name.lowercase()}")
        addAll(featureLines)
        for (line in managed.log(lines)) add("|log| $line")
        addAll(terminal.tabLines(only, lines))
        if (only == null) for (line in gui.session.dump()) add("gui $line")
    }

    /** The GUI link's [GuiSession.stats] as JSON, with the last launch's `guestRam` and `gpu` ([launched]) once there is one. */
    fun debugStats(launched: Launched?): String = gui.session.stats().put("guestRam", launched?.guestRam).put("gpu", launched?.gpu).toString()
}
