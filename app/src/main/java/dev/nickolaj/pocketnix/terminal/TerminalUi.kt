package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.MenuPlacement
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.TabEntry
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.ComposeContent
import dev.nickolaj.pocketnix.coreui.ConfirmDialog
import dev.nickolaj.pocketnix.coreui.TabSurface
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

const val MENU_REOPEN_ENDED = "terminal.reopen-ended"
const val MENU_COMMANDS = "terminal.commands"
const val MENU_KEEP_SCREEN_ON = "terminal.keep-screen-on"
const val STATUS_COMPOSER = "terminal.composer"

/** The tab strip's "new tab" control. */
const val TAB_NEW = "terminal.new-tab"

/** Terminal tab [id]'s entry in the tab strip. */
fun terminalTabEntry(id: Int) = "terminal.tab:$id"

/** What the terminal's UI draws with, which needs the app's terminal view. */
interface TerminalScreen {
    /** The one view every terminal tab shows in. */
    val surface: TabSurface

    /** The tab strip's "new tab" control. */
    val newTab: FeatureContent

    /** The command palette. */
    fun palette(dismiss: () -> Unit): FeatureContent

    /** Asks for [tab]'s new title. */
    fun rename(tab: Tab, dismiss: () -> Unit): FeatureContent

    fun shareTranscript(tab: Tab)
}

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

/** The terminal's ⋮ entries and status bar button. */
fun terminalMenuEntries(
    endedTabs: Boolean,
    agentUp: Boolean,
    keepScreenOn: Boolean,
    composerOpen: Boolean,
    reopenEnded: () -> Unit = {},
    commands: () -> Unit = {},
    toggleKeepScreenOn: () -> Unit = {},
    toggleComposer: () -> Unit = {}
): List<MenuEntry> = listOf(
    MenuEntry(MENU_REOPEN_ENDED, "Reopen ended tabs", enabled = endedTabs && agentUp, run = reopenEnded),
    MenuEntry(MENU_COMMANDS, "Commands", enabled = agentUp, run = commands),
    MenuEntry(MENU_KEEP_SCREEN_ON, if (keepScreenOn) "✓ Keep screen on" else "Keep screen on", run = toggleKeepScreenOn),
    MenuEntry(STATUS_COMPOSER, if (composerOpen) "Keys" else "Compose", placement = MenuPlacement.STATUS_BAR, run = toggleComposer)
)

/**
 * The terminal's part of the main screen: its tabs and their dialogs. Tabs
 * and their entries outlive the link, as the tabs run on their own streams.
 */
class TerminalUi(
    private val feature: TerminalFeature,
    private val control: ControlChannel,
    scope: CoroutineScope,
    knobs: KnobValues,
    keepScreenOn: Knob<Boolean>,
    /** The window shown in place of the selected terminal, 0 for none. */
    shownWindow: StateFlow<Int>,
    screenOf: (TerminalUi) -> TerminalScreen
) : NoFeatureUi() {
    private val tabs = feature.tabs
    private val open = OpenDialogs()
    private val screen = screenOf(this)
    private val _composerOpen = MutableStateFlow(false)

    /** Whether the composer shows under the extra keys. */
    val composerOpen: StateFlow<Boolean> = _composerOpen.asStateFlow()

    /** The screen went away with the composer open. */
    fun closeComposer() {
        _composerOpen.value = false
    }

    override val dialogs: StateFlow<List<FeatureDialog>> get() = open.list

    override val menuEntries: StateFlow<List<MenuEntry>> = combine(tabs.tabs, tabs.revision, control.link, knobs.flow(keepScreenOn), composerOpen) { list, _, link, keepOn, composer ->
        terminalMenuEntries(
            endedTabs = list.any { it.ended },
            agentUp = link is ControlChannel.Link.Up,
            keepScreenOn = keepOn,
            composerOpen = composer,
            reopenEnded = feature::reopenEndedTabs,
            commands = { open.show("terminal.palette", screen::palette) },
            toggleKeepScreenOn = { knobs[keepScreenOn] = !knobs[keepScreenOn] },
            toggleComposer = { _composerOpen.value = !_composerOpen.value }
        )
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val tabEntries: StateFlow<List<TabEntry>> = combine(tabs.tabs, tabs.selected, tabs.revision, shownWindow) { list, selected, _, window ->
        list.map { entry(it, selected = window == 0 && it.id == selected) } + TabEntry(TAB_NEW, NEW_TAB, screen.newTab, select = {})
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun entry(tab: Tab, selected: Boolean) = TabEntry(
        id = terminalTabEntry(tab.id),
        title = tab.title + if (tab.ended) " (ended)" else "",
        content = screen.surface,
        menu = {
            feature.chipMenu(tab, control.link.value is ControlChannel.Link.Up, screen::shareTranscript) {
                open.show("terminal.rename") { screen.rename(tab, it) }
            }
        },
        mark = if (tab.attention) "● " else "",
        selected = selected,
        close = if (tab.kind != Tab.Kind.Console) ({ close(tab) }) else null,
        select = { tabs.select(tab.id) }
    )

    private fun close(tab: Tab) {
        if (!tab.session.isRunning) return tabs.close(tab.id)
        open.show("terminal.close") { dismiss ->
            ComposeContent { ConfirmDialog("Close ${tab.title}? What runs in it gets a hangup.", dismiss) { tabs.close(tab.id) } }
        }
    }
}
