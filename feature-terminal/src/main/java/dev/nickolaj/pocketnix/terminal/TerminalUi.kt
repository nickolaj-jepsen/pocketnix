package dev.nickolaj.pocketnix.terminal

import android.content.Context
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowFocusRequest
import dev.nickolaj.pocketnix.core.WindowFocusRequests
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowList
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.coreui.ShellPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

const val RENAME = "Rename…"
private const val NEW_TAB = "New tab"
const val REOPEN = "Reopen"
const val SHARE_TRANSCRIPT = "Share transcript"
const val CLOSE = "Close"

const val MENU_REOPEN_ENDED = "terminal.reopen-ended"
private const val MENU_COMMANDS = "terminal.commands"
const val MENU_COMPOSER = "terminal.composer"

/** Every terminal's [WindowEntry.app], so that a new one opens beside the one it was asked for in. No guest app has it. */
const val TERMINAL_APP = "pocketnix.terminal"

/** The console's [WindowKey.id]. */
private const val CONSOLE_WINDOW = "console"

/**
 * What a terminal tab's menu has whether or not it's focused: the console gets only Share transcript,
 * an [ended] tab also Reopen. Every action runs inside [guard]: a throw on
 * the main thread would kill the app and the VM.
 */
fun tabMenu(
    console: Boolean,
    ended: Boolean,
    canOpen: Boolean,
    rename: () -> Unit,
    newTab: () -> Unit,
    shareTranscript: () -> Unit,
    reopen: () -> Unit
): List<MenuEntry> = buildList {
    if (ended) add(MenuEntry(REOPEN, REOPEN, enabled = canOpen) { guard("reopening the tab") { reopen() } })
    if (!console) {
        add(MenuEntry(RENAME, RENAME) { guard("renaming the tab") { rename() } })
        add(MenuEntry(NEW_TAB, NEW_TAB, enabled = canOpen) { guard("opening a tab") { newTab() } })
    }
    add(MenuEntry(SHARE_TRANSCRIPT, SHARE_TRANSCRIPT) { guard("sharing the transcript") { shareTranscript() } })
}

/**
 * [tab]'s [tabMenu]; [rename] asks for the new title. Empty when
 * building it fails: it's built during composition, where a throw would kill
 * the app and the VM.
 */
fun TerminalFeature.tabEntries(tab: Tab, canOpen: Boolean, shareTranscript: (Tab) -> Unit, rename: () -> Unit): List<MenuEntry> = guard("building the tab menu", emptyList()) {
    tabMenu(
        console = tab.kind == Tab.Kind.Console,
        ended = tab.ended,
        canOpen = canOpen,
        rename = rename,
        newTab = { (tab.kind as? Tab.Kind.Pty)?.let { openTabToType(it.profile) } },
        shareTranscript = { shareTranscript(tab) },
        reopen = { reopenTab(tab.id)?.let { tabs.select(it.id) } }
    )
}

/** The command palette and the composer, which act on the terminal in front. */
private fun toolEntries(agentUp: Boolean, composerOpen: Boolean, commands: () -> Unit, toggleComposer: () -> Unit) = listOf(
    MenuEntry(MENU_COMMANDS, "Commands", enabled = agentUp, run = commands),
    MenuEntry(MENU_COMPOSER, if (composerOpen) "Close composer" else "Compose", run = toggleComposer)
)

/** The terminal's entries in the main menu: none with no [terminal] on the agent. */
fun terminalMenuEntries(
    endedTabs: Boolean,
    agentUp: Boolean,
    terminal: Boolean = true,
    reopenEnded: () -> Unit = {}
): List<MenuEntry> = buildList {
    if (terminal) add(MenuEntry(MENU_REOPEN_ENDED, "Reopen ended tabs", enabled = endedTabs && agentUp, run = reopenEnded))
}

/**
 * The terminal's part of the main screen: its tabs and their dialogs. Tabs
 * and their windows outlive the link, as the tabs run on their own streams.
 *
 * The command palette and the composer are in the focused terminal's
 * own menu ([windows]) rather than among [menuEntries], which show beside any window.
 */
class TerminalUi(
    private val feature: TerminalFeature,
    private val control: ControlChannel,
    scope: CoroutineScope,
    settings: TerminalSettings,
    private val actions: TerminalActions,
    /** The active engine's. */
    private val capabilities: StateFlow<EngineCapabilities>,
    density: (Context) -> Float = { it.resources.displayMetrics.density }
) : NoFeatureUi() {
    private val tabs = feature.tabs
    private val open = OpenDialogs()
    private val focus = WindowFocusRequests()
    private val screen = TerminalPages(feature, this, control, settings, actions, scope, density)
    private val _composerOpen = MutableStateFlow(false)

    init {
        tabs.onSelectTab = { tab, types -> focus.request(windowKeyOf(tab, feature.guest.value), types = types) }
    }

    override val focusRequests: StateFlow<WindowFocusRequest?> = focus.flow

    /** Whether the composer shows between the bar and the keyboard. */
    val composerOpen: StateFlow<Boolean> = _composerOpen.asStateFlow()

    fun toggleComposer() {
        _composerOpen.value = !_composerOpen.value
    }

    /**
     * The person wants tab [id] back, whose session the agent may still hold. While the link is down it waits: with the
     * link every such tab comes back by itself.
     */
    fun reopen(id: Int) {
        val up = control.link.value is ControlChannel.Link.Up
        when {
            up && feature.reopenTab(id) != null -> {}

            // A VM's sessions end with it.
            capabilities.value.localDisk && !feature.guestRuns -> tabs.close(id)

            else -> actions.unreachable()
        }
    }

    /** No page is left, and the next one starts with the keys alone. */
    fun closeComposer() {
        _composerOpen.value = false
    }

    override val dialogs: StateFlow<List<FeatureDialog>> get() = open.list

    private val ended = combine(tabs.tabs, tabs.revision) { list, _ -> list.any { it.ended } }

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(ended, control.link) { ended, link ->
        terminalMenuEntries(
            endedTabs = ended,
            agentUp = link is ControlChannel.Link.Up,
            terminal = link.servesTerminal(),
            reopenEnded = feature::reopenEndedTabs
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    // A tab's stays the same over the entries' updates and a reopen, so that its view does too.
    private val pages = HashMap<Int, ShellPage>()

    // Read here and not from what the flows hand over, which can be from different moments: a complete list of older tabs would lose places.
    override val windows: StateFlow<WindowList> = combine(listOf(tabs.tabs, tabs.revision, tabs.consoleOpen, feature.restored, feature.guest, capabilities)) { windowList() }
        .stateIn(scope, SharingStarted.Eagerly, WindowList())

    private fun windowList(): WindowList {
        val all = tabs.all()
        pages.keys.retainAll(all.mapTo(HashSet()) { it.id })
        screen.keepDrafts(all)
        val host = feature.guest.value
        // A local VM behind another guest keeps its console, which isn't that guest's.
        val consoleShows = tabs.consoleOpen.value && capabilities.value.console
        return WindowList(
            host = host,
            kinds = setOf(WindowKind.TERMINAL, WindowKind.CONSOLE),
            entries = all.mapNotNull { tab ->
                when (tab.kind) {
                    Tab.Kind.Console -> window(tab, windowKeyOf(tab, host)).takeIf { consoleShows }
                    is Tab.Kind.Pty -> window(tab, windowKeyOf(tab, host))
                }
            },
            complete = feature.restored.value
        )
    }

    private fun windowKeyOf(tab: Tab, fallbackHost: String): WindowKey {
        val host = tab.host.ifEmpty { fallbackHost }
        return if (tab.kind == Tab.Kind.Console) WindowKey(host, WindowKind.CONSOLE, CONSOLE_WINDOW) else WindowKey(host, WindowKind.TERMINAL, tab.id.toString())
    }

    private fun window(tab: Tab, key: WindowKey) = WindowEntry(
        key = key,
        saved = tab.agentId,
        app = if (tab.kind == Tab.Kind.Console) "" else TERMINAL_APP,
        title = shownTitle(tab),
        origin = tab.origin,
        attention = tab.attention,
        page = pages.getOrPut(tab.id) { screen.page(tab.id) },
        menu = { windowMenu(tab) },
        close = { closeWindow(tab) }
    )

    private fun windowMenu(tab: Tab): List<MenuEntry> {
        val link = control.link.value
        val tools = if (screen.isFocused(tab.id) && link.servesTerminal()) toolEntries(link is ControlChannel.Link.Up, composerOpen.value, ::openPalette, ::toggleComposerInPage) else emptyList()
        return tabEntries(tab) + tools + MenuEntry(CLOSE, CLOSE) { closeWindow(tab) }
    }

    // A page shows the composer only above the keyboard.
    private fun toggleComposerInPage() {
        toggleComposer()
        if (composerOpen.value) screen.compose()
    }

    private fun closeWindow(tab: Tab) = guard("closing the terminal") {
        if (tab.kind == Tab.Kind.Console) tabs.closeConsole() else close(tab)
    }

    private fun shownTitle(tab: Tab) = tab.title + if (tab.ended) " (ended)" else ""

    private fun tabEntries(tab: Tab) = feature.tabEntries(tab, control.link.value is ControlChannel.Link.Up, screen::shareTranscript) {
        open.show("terminal.rename") { screen.rename(tab, it) }
    }

    private fun openPalette() = open.show("terminal.palette", screen::palette)

    // An agent not heard from yet counts as one that does.
    private fun ControlChannel.Link.servesTerminal() = (this as? ControlChannel.Link.Up)?.serves(Wire.FEATURE_TERMINAL) != false

    private fun close(tab: Tab) {
        if (!tab.model.running) return tabs.close(tab.id)
        open.show("terminal.close") { dismiss ->
            ComposeContent { ConfirmDialog("Close ${tab.title}? What runs in it gets a hangup.", dismiss, confirmLabel = "Close", destructive = true) { tabs.close(tab.id) } }
        }
    }
}
