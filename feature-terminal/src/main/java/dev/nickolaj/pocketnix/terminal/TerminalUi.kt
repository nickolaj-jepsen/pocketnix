package dev.nickolaj.pocketnix.terminal

import android.content.Context
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.OpenDialogs
import dev.nickolaj.pocketnix.core.UndoOffer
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

const val RENAME = "Rename…"
private const val NEW_TERMINAL = "New terminal"
private const val MORE = "More"
private const val SHARE_TRANSCRIPT = "Share transcript"
const val CLOSE = "Close"
internal const val CLOSE_COMPOSER = "Close composer"

const val MENU_REOPEN_ENDED = "terminal.reopen-ended"
private const val MENU_COMMANDS = "terminal.commands"
const val MENU_COMPOSER = "terminal.composer"

/** Every terminal's [WindowEntry.app], so that a new one opens beside the one it was asked for in. No guest app has it. */
const val TERMINAL_APP = "pocketnix.terminal"

/** The console's [WindowKey.id]. */
private const val CONSOLE_WINDOW = "console"

/** How an ended terminal starts again: anew, or with the session that a lost link left running. */
enum class Again(val label: String) { NEW("Start again"), CONTINUED("Try again") }

/**
 * A terminal's ⋮, all but its Close: the way back of one that ended comes first ([again]), a new terminal is of its
 * [profile], null for the default, and what is needed less is behind More. A new one waits until it [canOpen]; the way
 * back starts or connects a host that is off. [tools] are those of the one in front. Every action runs inside [guard]: a
 * throw on the main thread would kill the app and the VM.
 */
fun tabMenu(
    again: Again?,
    profile: String?,
    canOpen: Boolean,
    paste: MenuEntry,
    links: MenuEntry,
    tools: List<MenuEntry>,
    reset: MenuEntry,
    reopen: () -> Unit,
    newTerminal: () -> Unit,
    rename: () -> Unit,
    shareTranscript: () -> Unit
): List<MenuEntry> = buildList {
    if (again != null) add(MenuEntry(again.label, again.label) { guard("reopening the terminal") { reopen() } })
    add(MenuEntry(NEW_TERMINAL, if (profile == null) NEW_TERMINAL else "$NEW_TERMINAL ($profile)", enabled = canOpen) { guard("opening a terminal") { newTerminal() } })
    add(paste)
    add(links)
    addAll(tools)
    add(MenuEntry(MORE, MORE, children = listOf(MenuEntry(RENAME, RENAME) { guard("renaming the terminal") { rename() } }, transcriptEntry(shareTranscript), reset)))
}

/** The console's ⋮, all but its Close: it neither ends nor has a name of its own. */
fun consoleMenu(tools: List<MenuEntry>, shareTranscript: () -> Unit): List<MenuEntry> = listOf(transcriptEntry(shareTranscript)) + tools

private fun transcriptEntry(share: () -> Unit) = MenuEntry(SHARE_TRANSCRIPT, SHARE_TRANSCRIPT) { guard("sharing the transcript") { share() } }

/**
 * [tab]'s [tabMenu], or [consoleMenu]; [reopen] is [TerminalUi.reopen], and [rename] asks for the new title. Empty
 * when building it fails: it's built during composition, where a throw would
 * kill the app and the VM.
 */
fun TerminalFeature.tabEntries(tab: Tab, linkUp: Boolean, actions: TerminalActions, tools: List<MenuEntry> = emptyList(), reopen: () -> Unit, rename: () -> Unit): List<MenuEntry> = guard("building the terminal's menu", emptyList()) {
    val kind = tab.kind as? Tab.Kind.Pty ?: return@guard consoleMenu(tools) { actions.shareTranscript(tab) }
    tabMenu(
        again = when {
            !tab.ended -> null

            tab.over -> Again.NEW

            // The link's return brings it back too, unless the agent refused then.
            else -> Again.CONTINUED.takeIf { linkUp }
        },
        profile = kind.profile.takeUnless(::isDefaultProfile),
        canOpen = linkUp,
        paste = paste(tab),
        links = links(tab, actions),
        tools = tools,
        reset = reset(tab),
        reopen = reopen,
        newTerminal = { openTabToType(kind.profile) },
        rename = rename,
        shareTranscript = { actions.shareTranscript(tab) }
    )
}

/** [tab]'s [terminalMenu]; [jumpToPrompt] is null for an engine without it. Empty as [tabEntries]. */
fun TerminalFeature.contextEntries(tab: Tab, actions: TerminalActions, jumpToPrompt: ((Int) -> Unit)?): List<MenuEntry> = guard("building the terminal's menu", emptyList()) {
    terminalMenu(paste(tab), links(tab, actions), reset(tab), jumpToPrompt)
}

private fun TerminalFeature.paste(tab: Tab) = pasteEntry(tabs.canPaste(tab.model)) { tabs.pasteClipboard(tab.model) }

private fun links(tab: Tab, actions: TerminalActions) = linksEntry({ actions.links(tab) }, actions::open)

private fun reset(tab: Tab) = resetEntry(tab.engine.resetErases) { tab.model.reset() }

/** The command palette and the composer, which act on the terminal in front. */
private fun toolEntries(agentUp: Boolean, commands: () -> Unit, composer: MenuEntry) = listOf(MenuEntry(MENU_COMMANDS, "Commands", enabled = agentUp, run = commands), composer)

/** The terminal's entry in the main menu, for scripts; the person has the list of pages. None with no [terminal] on the agent. */
fun terminalMenuEntries(
    endedTabs: Boolean,
    agentUp: Boolean,
    terminal: Boolean = true,
    reopenEnded: () -> Unit = {}
): List<MenuEntry> = buildList {
    if (terminal) add(MenuEntry(MENU_REOPEN_ENDED, "Reopen ended tabs", enabled = endedTabs && agentUp, scripted = true, run = reopenEnded))
}

/** Asks whether to close terminal [title], which runs, or whose stream to [lostHost] was lost. */
internal fun closeQuestion(title: String, lostHost: String?): String = "Close $title? " + if (lostHost == null) "What runs in it ends." else "It may still run on $lostHost, and ends there too."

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
    private val scope: CoroutineScope,
    settings: TerminalSettings,
    private val actions: TerminalActions,
    /** The active engine's. */
    private val capabilities: StateFlow<EngineCapabilities>,
    /** Starts or connects the active guest, which is off or on its way up; false when it lacks something for that, which the app then shows. */
    private val connect: () -> Boolean,
    density: (Context) -> Float = { it.resources.displayMetrics.density },
    /** How long a closed terminal can come back, in ms. */
    private val undoMs: () -> Long = actions::undoMs
) : NoFeatureUi() {
    private val tabs = feature.tabs
    private val open = OpenDialogs()
    private val focus = WindowFocusRequests()
    private val screen = TerminalPages(feature, this, control, settings, actions, scope, density)
    private val _composerOpen = MutableStateFlow(false)

    init {
        tabs.onSelectTab = { tab, types -> focus.request(windowKeyOf(tab, feature.guest.value), types = types) }
        tabs.onStartedAgain = { tab -> focus.request(windowKeyOf(tab, feature.guest.value), byGuest = true, fromLauncher = true) }
    }

    override val focusRequests: StateFlow<WindowFocusRequest?> = focus.flow

    /** Whether the composer is between the bar and the keyboard, out of sight while there is no keyboard. */
    val composerOpen: StateFlow<Boolean> = _composerOpen.asStateFlow()

    /** Shows the composer on the page the person works in, and the keyboard with it. */
    fun compose() {
        _composerOpen.value = true
        screen.compose()
    }

    /**
     * The person wants ended tab [id] back. While the link is down it waits, and a guest that is off is started or
     * connected: with the link a tab that is over starts again, and one whose session the agent may still hold comes back
     * by itself, or says that it's gone.
     */
    fun reopen(id: Int) {
        // It may have come back or been closed under an open menu.
        if (tabs.all().none { it.id == id && it.ended }) return
        val again = if (control.link.value is ControlChannel.Link.Up) feature.reopenTab(id) else null
        if (again != null) return tabs.select(again.id)
        val off = !feature.guestRuns
        if (off && !connect()) return
        val kept = tabs.all().any { it.id == id && !it.over }
        if (!kept) feature.reopenTabLater(id)
        actions.waiting(connecting = off, kept = kept)
    }

    /** Takes the composer off every page; what is written in it stays. */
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
    override val windows: StateFlow<WindowList> = combine(listOf(tabs.tabs, tabs.closing, tabs.revision, tabs.consoleOpen, feature.restored, feature.guest, capabilities)) { windowList() }
        .stateIn(scope, SharingStarted.Eagerly, WindowList())

    private fun windowList(): WindowList {
        val all = tabs.all()
        pages.keys.retainAll(all.mapTo(HashSet()) { it.id })
        screen.keepDrafts(all)
        val closing = tabs.closing.value
        val host = feature.guest.value
        // A local VM behind another guest keeps its console, which isn't that guest's.
        val consoleShows = tabs.consoleOpen.value && capabilities.value.console
        return WindowList(
            host = host,
            kinds = setOf(WindowKind.TERMINAL, WindowKind.CONSOLE),
            entries = all.filter { it.id != closing?.id }.mapNotNull { tab ->
                when (tab.kind) {
                    Tab.Kind.Console -> window(tab, windowKeyOf(tab, host)).takeIf { consoleShows }
                    is Tab.Kind.Pty -> window(tab, windowKeyOf(tab, host))
                }
            },
            // Its place is still there for an undo.
            away = setOfNotNull(closing?.agentId),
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
        val tools = if (screen.isFocused(tab.id) && link.servesTerminal()) toolEntries(link is ControlChannel.Link.Up, ::openPalette, composerEntry(tab)) else emptyList()
        return tabEntries(tab, tools) + MenuEntry(CLOSE, CLOSE) { closeWindow(tab) }
    }

    private fun composerEntry(tab: Tab) = if (screen.composerShows) MenuEntry(MENU_COMPOSER, CLOSE_COMPOSER, run = ::closeComposer) else MenuEntry(MENU_COMPOSER, "Compose", enabled = tab.model.running, run = ::compose)

    private fun closeWindow(tab: Tab) = guard("closing the terminal") {
        if (tab.kind == Tab.Kind.Console) tabs.closeConsole() else close(tab)
    }

    private fun shownTitle(tab: Tab) = tab.title + when {
        !tab.ended -> ""
        tab.over -> " (ended)"
        else -> " (link lost)"
    }

    private fun tabEntries(tab: Tab, tools: List<MenuEntry>) = feature.tabEntries(tab, control.link.value is ControlChannel.Link.Up, actions, tools, reopen = { reopen(tab.id) }) {
        open.show("terminal.rename") { screen.rename(tab, it) }
    }

    private fun openPalette() = open.show("terminal.palette", screen::palette)

    // An agent not heard from yet counts as one that does.
    private fun ControlChannel.Link.servesTerminal() = (this as? ControlChannel.Link.Up)?.serves(Wire.FEATURE_TERMINAL) != false

    // The tabs whose close waits for the agent.
    private val asking = HashSet<Int>()

    // Its stream was lost, not its program: closing it ends that at the next link.
    private fun runsOn(tab: Tab) = tab.ended && !tab.over

    private fun close(tab: Tab) {
        if (!tab.model.running) return if (runsOn(tab)) confirmClose(tab) else tabs.close(tab.id)
        if (!asking.add(tab.id)) return
        scope.launch {
            val idle = try {
                // A page that goes under a menu takes the keyboard with it: Android gives nothing the input before the window has the focus.
                feature.idle(tab).also { if (it) screen.awaitWindow(tab.id) }
            } finally {
                asking -= tab.id
            }
            guard("closing the terminal") {
                when {
                    tab !in tabs.all() -> {}
                    !tab.model.running && (idle || !runsOn(tab)) -> tabs.close(tab.id)
                    idle -> closeSoon(tab)
                    else -> confirmClose(tab)
                }
            }
        }
    }

    private var wasInFront = false
    private var settling: Job? = null

    private fun closeSoon(tab: Tab) {
        wasInFront = screen.isFocused(tab.id)
        tabs.closeSoon(tab.id)
        settling?.cancel()
        settling = scope.launch {
            delay(undoMs())
            tabs.settle()
        }
    }

    override val undo: StateFlow<UndoOffer?> = tabs.closing.map { tab -> tab?.let { UndoOffer("Closed ${it.title}") { takeBack(it) } } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private fun takeBack(tab: Tab) {
        if (tabs.closing.value !== tab) return
        // Selected, it has the focus again too.
        if (wasInFront) tabs.select(tab.id) else tabs.keep()
    }

    private fun confirmClose(tab: Tab) {
        val question = closeQuestion(tab.title, tab.session?.takeIf { runsOn(tab) }?.hostName?.invoke())
        open.show("terminal.close") { dismiss ->
            ComposeContent { ConfirmDialog(question, dismiss, confirmLabel = "Close", destructive = true) { tabs.close(tab.id) } }
        }
    }
}
