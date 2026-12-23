package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.MenuPlacement
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.TabEntry
import dev.nickolaj.pocketnix.core.WindowEntry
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
const val NEW_TAB = "New tab"
const val REOPEN = "Reopen"
const val SHARE_TRANSCRIPT = "Share transcript"
const val CLOSE = "Close"

const val MENU_REOPEN_ENDED = "terminal.reopen-ended"
const val MENU_COMMANDS = "terminal.commands"
const val MENU_KEEP_SCREEN_ON = "terminal.keep-screen-on"
const val STATUS_COMPOSER = "terminal.composer"

/** The tab strip's "new tab" control. */
const val TAB_NEW = "terminal.new-tab"

/** Every terminal's [WindowEntry.app], so that a new one opens beside the one it was asked for in. No guest app has it. */
const val TERMINAL_APP = "pocketnix.terminal"

/** The console's [WindowKey.id]. */
private const val CONSOLE_WINDOW = "console"

/** Terminal tab [id]'s entry in the tab strip. */
fun terminalTabEntry(id: Int) = "terminal.tab:$id"

/**
 * A terminal tab's long-press menu: the console gets only Share transcript,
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
 * [tab]'s long-press menu; [rename] asks for the new title. Empty when
 * building it fails: it's built during composition, where a throw would kill
 * the app and the VM.
 */
fun TerminalFeature.chipMenu(tab: Tab, canOpen: Boolean, shareTranscript: (Tab) -> Unit, rename: () -> Unit): List<MenuEntry> = guard("building the tab menu", emptyList()) {
    tabMenu(
        console = tab.kind == Tab.Kind.Console,
        ended = tab.ended,
        canOpen = canOpen,
        rename = rename,
        newTab = { (tab.kind as? Tab.Kind.Pty)?.let { openTab(it.profile) } },
        shareTranscript = { shareTranscript(tab) },
        reopen = { reopenTab(tab.id)?.let { tabs.select(it.id) } }
    )
}

/** The command palette and the composer, which act on the terminal in front. */
private fun toolEntries(agentUp: Boolean, composerOpen: Boolean, commands: () -> Unit, toggleComposer: () -> Unit) = listOf(
    MenuEntry(MENU_COMMANDS, "Commands", enabled = agentUp, run = commands),
    MenuEntry(STATUS_COMPOSER, if (composerOpen) "Keys" else "Compose", placement = MenuPlacement.STATUS_BAR, run = toggleComposer)
)

/**
 * The terminal's ⋮ entries and status bar button; with no [terminal] on the agent, only what isn't about one, and without
 * [tools] neither the palette nor the composer.
 */
fun terminalMenuEntries(
    endedTabs: Boolean,
    agentUp: Boolean,
    keepScreenOn: Boolean,
    composerOpen: Boolean,
    terminal: Boolean = true,
    tools: Boolean = true,
    reopenEnded: () -> Unit = {},
    commands: () -> Unit = {},
    toggleKeepScreenOn: () -> Unit = {},
    toggleComposer: () -> Unit = {}
): List<MenuEntry> = buildList {
    if (terminal) add(MenuEntry(MENU_REOPEN_ENDED, "Reopen ended tabs", enabled = endedTabs && agentUp, run = reopenEnded))
    if (terminal && tools) addAll(toolEntries(agentUp, composerOpen, commands, toggleComposer))
    add(MenuEntry(MENU_KEEP_SCREEN_ON, if (keepScreenOn) "✓ Keep screen on" else "Keep screen on", run = toggleKeepScreenOn))
}

/**
 * The terminal's part of the main screen: its tabs and their dialogs. Tabs
 * and their entries outlive the link, as the tabs run on their own streams.
 *
 * In the shell the command palette and the composer are in the focused terminal's
 * own menu ([windows]) rather than among [menuEntries], which show beside any window.
 */
class TerminalUi(
    private val feature: TerminalFeature,
    private val control: ControlChannel,
    scope: CoroutineScope,
    settings: TerminalSettings,
    actions: TerminalActions,
    /** The window shown in place of the selected terminal, 0 for none. */
    shownWindow: StateFlow<Int>,
    /** The active engine's. */
    private val capabilities: StateFlow<EngineCapabilities>,
    /** Whether the main screen is the shell. */
    shell: StateFlow<Boolean> = MutableStateFlow(false)
) : NoFeatureUi() {
    private val tabs = feature.tabs
    private val open = OpenDialogs()
    private val screen = TerminalTabs(feature, this, control, settings, actions, scope)
    private val _composerOpen = MutableStateFlow(false)

    /** Whether the composer shows under the extra keys. */
    val composerOpen: StateFlow<Boolean> = _composerOpen.asStateFlow()

    fun toggleComposer() {
        _composerOpen.value = !_composerOpen.value
    }

    /** The screen went away with the composer open. */
    fun closeComposer() {
        _composerOpen.value = false
    }

    override val dialogs: StateFlow<List<FeatureDialog>> get() = open.list

    private val ended = combine(tabs.tabs, tabs.revision) { list, _ -> list.any { it.ended } }

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(ended, control.link, settings.keepScreenOnFlow, composerOpen, shell) { ended, link, keepOn, composer, inShell ->
        terminalMenuEntries(
            endedTabs = ended,
            agentUp = link is ControlChannel.Link.Up,
            keepScreenOn = keepOn,
            composerOpen = composer,
            terminal = link.servesTerminal(),
            tools = !inShell,
            reopenEnded = feature::reopenEndedTabs,
            commands = ::openPalette,
            toggleKeepScreenOn = { settings.keepScreenOn = !settings.keepScreenOn },
            toggleComposer = ::toggleComposer
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    // A local VM behind another guest keeps its console, which isn't that guest's.
    override val tabEntries: StateFlow<List<TabEntry>> = combine(tabs.tabs, tabs.selected, tabs.revision, shownWindow, capabilities) { list, selected, _, window, engine ->
        list.filter { engine.console || it.kind != Tab.Kind.Console }.map { entry(it, selected = window == 0 && it.id == selected) } + TabEntry(TAB_NEW, NEW_TAB, screen.newTab, select = {})
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun entry(tab: Tab, selected: Boolean) = TabEntry(
        id = terminalTabEntry(tab.id),
        title = shownTitle(tab),
        content = screen.surface,
        menu = { chipMenu(tab) },
        mark = if (tab.attention) "● " else "",
        markDescription = if (tab.attention) "needs attention" else "",
        selected = selected,
        close = if (tab.kind != Tab.Kind.Console) ({ close(tab) }) else null,
        select = { tabs.select(tab.id) }
    )

    // A tab's stays the same over the entries' updates and a reopen, so that its view does too.
    private val pages = HashMap<Int, ShellPage>()

    // Read here and not from what the flows hand over, which can be from different moments: a complete list of older tabs would lose places.
    override val windows: StateFlow<WindowList> = combine(listOf(tabs.tabs, tabs.revision, tabs.consoleOpen, feature.restored, feature.guest, capabilities)) { windowList() }
        .stateIn(scope, SharingStarted.Eagerly, WindowList())

    private fun windowList(): WindowList {
        val all = tabs.all()
        val ids = all.mapTo(HashSet()) { it.id }
        pages.keys.retainAll(ids)
        screen.keepDrafts(ids)
        val host = feature.guest.value
        val consoleShows = tabs.consoleOpen.value && capabilities.value.console
        return WindowList(
            host = host,
            kinds = setOf(WindowKind.TERMINAL, WindowKind.CONSOLE),
            entries = all.mapNotNull { tab ->
                when (tab.kind) {
                    Tab.Kind.Console -> window(tab, WindowKey(host, WindowKind.CONSOLE, CONSOLE_WINDOW)).takeIf { consoleShows }
                    is Tab.Kind.Pty -> window(tab, WindowKey(tab.host, WindowKind.TERMINAL, tab.id.toString()))
                }
            },
            complete = feature.restored.value
        )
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
        return chipMenu(tab) + tools + MenuEntry(CLOSE, CLOSE) { closeWindow(tab) }
    }

    // A page shows the composer only above the keyboard.
    private fun toggleComposerInPage() {
        toggleComposer()
        if (composerOpen.value) screen.showKeyboard()
    }

    private fun closeWindow(tab: Tab) = guard("closing the terminal") {
        if (tab.kind == Tab.Kind.Console) tabs.closeConsole() else close(tab)
    }

    private fun shownTitle(tab: Tab) = tab.title + if (tab.ended) " (ended)" else ""

    private fun chipMenu(tab: Tab) = feature.chipMenu(tab, control.link.value is ControlChannel.Link.Up, screen::shareTranscript) {
        open.show("terminal.rename") { screen.rename(tab, it) }
    }

    private fun openPalette() = open.show("terminal.palette", screen::palette)

    // An agent not heard from yet counts as one that does.
    private fun ControlChannel.Link.servesTerminal() = (this as? ControlChannel.Link.Up)?.serves(Wire.FEATURE_TERMINAL) != false

    private fun close(tab: Tab) {
        if (!tab.model.running) return tabs.close(tab.id)
        open.show("terminal.close") { dismiss ->
            ComposeContent { ConfirmDialog("Close ${tab.title}? What runs in it gets a hangup.", dismiss) { tabs.close(tab.id) } }
        }
    }
}
