package dev.nickolaj.pocketnix.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class Tab(
    val id: Int,
    val kind: Kind,
    /** The emulator; on the main thread, as [TerminalModel] says. */
    val model: TerminalModel,
    /** What made [model]; it stays for the tab's whole life, across a reopen. */
    val engine: TerminalEngine,
    /** What [model] runs on in the guest, across reattaches; null for the console. */
    val session: TabSession? = null,
    /** How the tab came to be; a reopen keeps it. */
    val origin: Origin = Origin.User
) {
    sealed interface Kind {
        /** The hvc0 console: always there, never closed, the way in when the agent isn't. */
        data object Console : Kind

        /** A PTY session of [profile], running [command] in its login shell when set. */
        data class Pty(val profile: String, val command: String? = null) : Kind {
            /** What the tab is called before the shell or the user names it: the command's file name, else the profile. */
            val name: String get() = command?.substringAfterLast('/') ?: profile
        }
    }

    /** The title the user gave it, "" for none; see [tabTitle]. Not kept across app restarts. */
    @Volatile var userTitle = ""
        internal set

    val title: String
        get() = when (kind) {
            Kind.Console -> "console"
            is Kind.Pty -> tabTitle(userTitle, model.title, kind.name)
        }

    /** A terminal tab whose session is over; the console never ends. */
    val ended: Boolean get() = kind != Kind.Console && !model.running

    /** [TabSession.agentId], "" for the console. */
    val agentId: String get() = session?.agentId.orEmpty()

    /** [TabSession.guest], "" for the console. */
    val host: String get() = session?.guest.orEmpty()

    /** Rang or notified while nobody watched it; cleared when it's shown. */
    @Volatile var attention = false
        internal set
}

/**
 * A tab or guest window picked to be shown: a terminal [tab], or guest [window] with a null [tab]. [byGuest] is whether a
 * guest program asked for it rather than the person. [seq] is another at each pick, so the same one can be picked twice.
 */
data class Pick(val seq: Long, val tab: Int?, val window: Int, val byGuest: Boolean)

/** A terminal tab's title: the [user]'s, else the shell's [osc] title, else the [profile]'s name; blank counts as unset. */
fun tabTitle(user: String, osc: String?, profile: String): String = user.ifBlank { null } ?: osc?.takeIf { it.isNotBlank() } ?: profile

/**
 * The open terminal tabs, and which tab the terminal screen shows: a
 * terminal, or a guest window in a tab ([selectedWindow]). The console tab
 * comes first and stays.
 */
class Tabs(
    private val context: Context,
    consoleBackend: TerminalBackend,
    private val terminalVersion: String,
    /** What runs the console and gives the screen's colours their base. */
    val engine: TerminalEngine = TermuxEngine,
    /** What runs a new terminal tab; asked at each. */
    private val tabEngine: () -> TerminalEngine = { engine }
) {
    /** The views tabs show in, while a screen has any. */
    val surfaces = TerminalSurfaces()

    /** Told when a tab asks for attention, and when that's been seen. */
    interface Alerts {
        /** A bell ([title] and [body] null) or an OSC 9/777 notification; [watched] if it was in view, [screenShown] as [shown]. */
        fun alert(tab: Tab, watched: Boolean, screenShown: Boolean, title: String?, body: String?)
        fun seen(tab: Tab)
    }

    @Volatile var alerts: Alerts? = null

    /** Screens started and not yet stopped: a new instance's start can come before the old one's stop. */
    private var screensStarted = 0

    /**
     * Whether the terminal screen is shown, so the selected tab is in view;
     * not whether the app is in front, which a guest window can be instead
     * (`AppForeground`). Readable from any thread.
     */
    @Volatile var shown = false
        private set

    /** A screen's `onStart`, on the main thread. */
    fun screenStarted() {
        screensStarted++
        shown = true
        if (_selectedWindow.value == 0) {
            selectedTab()?.let {
                seen(it)
                surfaces.redraw(it.model)
            }
        }
        // Output that arrived while hidden wasn't drawn.
        surfaces.redrawStale()
    }

    /** That screen's `onStop`, on the main thread. */
    fun screenStopped() {
        screensStarted = (screensStarted - 1).coerceAtLeast(0)
        shown = screensStarted > 0
    }

    /** The default colours of every tab, open and to come; a change resets the colours their programs set. */
    var palette: TerminalPalette = engine.defaultPalette
        set(p) {
            field = p
            for (tab in _tabs.value) tab.model.setTheme(p)
        }

    private var nextId = 0
    val console = Tab(nextId++, Tab.Kind.Console, model(engine, consoleBackend), engine)

    // Started at a default size rather than at the view's first layout, which a
    // hidden activity never gets; attaching to the view resizes it.
    private fun model(engine: TerminalEngine, backend: TerminalBackend): TerminalModel = engine.model(backend, TRANSCRIPT_ROWS, terminalVersion).also {
        it.listener = Events(it)
        it.setTheme(palette)
        it.resize(80, 24, 1, 1)
    }

    private val _tabs = MutableStateFlow(listOf(console))
    val tabs: StateFlow<List<Tab>> = _tabs.asStateFlow()

    private val _selected = MutableStateFlow(console.id)

    /** The selected tab's id, or [NO_TAB], from [follow] or while [led]. */
    val selected: StateFlow<Int> = _selected.asStateFlow()

    /** Bumped when a title, a session's running state or its [Tab.agentId] changes, for the tab row to redraw. */
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** A tab's [Tab.agentId] arrived; from any thread. */
    internal fun idKnown() = _revision.update { it + 1 }

    /** Whether the screen decides by [follow] what a closed tab gives way to. */
    var led = false

    private val _selectedWindow = MutableStateFlow(0)

    /** The guest window shown in place of the selected terminal, or 0. */
    val selectedWindow: StateFlow<Int> = _selectedWindow.asStateFlow()

    private val _picks = MutableStateFlow<Pick?>(null)

    /** The last [Pick], null before the first: a selection someone made, not one that a closed or restored tab brought about. */
    val picks: StateFlow<Pick?> = _picks.asStateFlow()

    private val _consoleOpen = MutableStateFlow(false)

    /** Whether the console is one of the shell's windows: from its [select] until [closeConsole], or another guest's tabs. */
    val consoleOpen: StateFlow<Boolean> = _consoleOpen.asStateFlow()

    /** Ends [consoleOpen]; the console itself goes on. */
    fun closeConsole() {
        _consoleOpen.value = false
    }

    private fun picked(tab: Int?, window: Int, byGuest: Boolean) = _picks.update { Pick((it?.seq ?: 0) + 1, tab, window, byGuest) }

    /** A tab of [kind] on [backend], the first stream of [session], selected; a [Pick] when its [origin] is the person. */
    fun open(kind: Tab.Kind.Pty, backend: TerminalBackend, session: TabSession? = null, origin: Origin = Origin.User): Tab {
        val engine = tabEngine()
        val tab = Tab(nextId++, kind, model(engine, backend), engine, session, origin)
        _tabs.update { it + tab }
        show(tab)
        if (origin == Origin.User) picked(tab.id, 0, byGuest = false)
        return tab
    }

    /**
     * Replaces ended tab [id] with a new one on [backend] in its place, with
     * its id, kind and user title; the old transcript goes. A new [Tab]
     * rather than a changed one: tabs are compared by identity, and an equal
     * list wouldn't reach [tabs]' collectors. Null if [id] isn't an ended tab.
     */
    fun reopen(id: Int, backend: TerminalBackend, session: TabSession? = null): Tab? {
        val old = _tabs.value.firstOrNull { it.id == id }?.takeIf { it.ended } ?: return null
        val tab = Tab(id, old.kind, model(old.engine, backend), old.engine, session, old.origin).apply { userTitle = old.userTitle }
        _tabs.update { list -> list.map { if (it === old) tab else it } }
        alerts?.seen(old)
        return tab
    }

    /**
     * Continues ended tab [id]'s model on [backend] ([TerminalModel.resume]): its screen and scrollback stay and the
     * backend's output follows. Null if [id] isn't an ended tab that can.
     */
    fun resume(id: Int, backend: TerminalBackend): Tab? {
        val tab = _tabs.value.firstOrNull { it.id == id }?.takeIf { it.ended } ?: return null
        if (!tab.model.resume(backend)) return null
        _revision.update { it + 1 }
        return tab
    }

    /** Gives terminal tab [id] the user title [title]; blank clears it, so the shell's title shows again. */
    fun rename(id: Int, title: String) {
        val tab = _tabs.value.firstOrNull { it.id == id }?.takeIf { it.kind != Tab.Kind.Console } ?: return
        tab.userTitle = title.trim()
        _revision.update { it + 1 }
    }

    /** Shows tab [id], picked by the person. */
    fun select(id: Int) {
        show(_tabs.value.firstOrNull { it.id == id } ?: return)
        if (id == console.id) _consoleOpen.value = true
        picked(id, 0, byGuest = false)
    }

    /** Shows guest window [id] in its tab, picked by the person, or by a guest program with [byGuest]. */
    fun selectWindow(id: Int, byGuest: Boolean = false) {
        _selectedWindow.value = id
        picked(null, id, byGuest)
    }

    /**
     * The screen shows terminal [tab], guest [window], or neither (null and 0) by a choice of its own: no [Pick]. With
     * no tab shown, every one's bell asks for attention.
     */
    fun follow(tab: Int?, window: Int) {
        val followed = _tabs.value.firstOrNull { it.id == tab }
        _selected.value = followed?.id ?: NO_TAB
        _selectedWindow.value = window
        if (shown && window == 0) followed?.let(::seen)
    }

    private fun show(tab: Tab) {
        _selected.value = tab.id
        _selectedWindow.value = 0
        if (shown) seen(tab)
    }

    private fun selectedTab(): Tab? = _tabs.value.firstOrNull { it.id == _selected.value }

    /** The guest windows in tabs are now [ids]: a selected one that left gives way to its terminal. */
    fun windowsChanged(ids: Collection<Int>) {
        val w = _selectedWindow.value
        if (w == 0 || w in ids) return
        _selectedWindow.value = 0
        if (shown) selectedTab()?.let(::seen)
    }

    /** The running terminal tabs a guest window can follow: those the agent gave an id. */
    fun windowTargets(): List<Tab> = _tabs.value.filter { it.agentId.isNotEmpty() && it.model.running }

    fun close(id: Int) {
        val tab = _tabs.value.firstOrNull { it.id == id } ?: return
        if (tab.kind == Tab.Kind.Console) return
        tab.model.finish()
        tab.session?.closeForGood()
        val remaining = _tabs.value - tab
        _tabs.value = remaining
        alerts?.seen(tab)
        if (_selected.value != id) return
        // Shown for a moment, the last tab would count as seen.
        if (led) _selected.value = NO_TAB else show(remaining.last())
    }

    /** The guest's streams end: each terminal session ends as a lost link, and its tab stays, to reopen. */
    fun disconnectAll() {
        for (tab in _tabs.value) if (tab.kind != Tab.Kind.Console) tab.model.disconnect()
    }

    /**
     * Takes every terminal tab off the screen without closing its session: each ends as a lost link, which an agent that
     * keeps sessions holds for a reattach, and none is closed for good, as [close] does.
     */
    fun releaseAll() {
        val released = _tabs.value.filter { it.kind != Tab.Kind.Console }
        for (tab in released) tab.model.disconnect()
        _tabs.value -= released.toSet()
        for (tab in released) alerts?.seen(tab)
        closeConsole()
        if (_selected.value != NO_TAB && selectedTab() == null) show(_tabs.value.last())
    }

    private fun seen(tab: Tab) {
        if (tab.attention) {
            tab.attention = false
            _revision.update { it + 1 }
        }
        alerts?.seen(tab)
    }

    private fun attention(model: TerminalModel, title: String?, body: String?) {
        val tab = _tabs.value.firstOrNull { it.model === model } ?: return
        val watched = shown && tab.id == _selected.value && _selectedWindow.value == 0
        if (!watched && !tab.attention) {
            tab.attention = true
            _revision.update { it + 1 }
        }
        alerts?.alert(tab, watched, shown, title, body)
    }

    /** Types the phone's clipboard into [model] as a paste; false if it can't be read, as outside the foreground, or nothing took it. */
    fun pasteClipboard(model: TerminalModel): Boolean {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() ?: return false
        return model.paste(text, submit = false)
    }

    /** The selected tab, or the console when none is. */
    fun current(): Tab = selectedTab() ?: console

    fun all(): List<Tab> = _tabs.value

    private inner class Events(private val model: TerminalModel) : TerminalModel.Listener {
        override fun screenChanged() {
            // Hidden or locked, a redraw per output batch is battery for nothing.
            if (shown) surfaces.redraw(model) else surfaces.markStale(model)
        }

        override fun titleChanged() {
            _revision.update { it + 1 }
        }

        override fun finished() {
            _revision.update { it + 1 }
        }

        override fun copy(text: String) = context.copyToClipboard(text)

        override fun bell() = attention(model, null, null)

        override fun notify(title: String?, body: String) = attention(model, title, body)

        override fun colorsChanged() = surfaces.invalidate()
    }

    companion object {
        /** No tab's id. */
        const val NO_TAB = -1

        private const val TRANSCRIPT_ROWS = 5000
    }
}

/** Puts [text] on the phone's clipboard. */
internal fun Context.copyToClipboard(text: String) {
    val cm = getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("terminal", text))
}

/** The app's tabs, starting with [console]'s; their alerts name [hostname] ([TabAlerts]). */
fun appTabs(context: Context, console: ConsoleLog, appVersion: String, hostname: () -> String?, tabEngine: () -> TerminalEngine): Tabs = Tabs(context, console.backend(), appVersion, tabEngine = tabEngine).apply { alerts = TabAlerts(context, hostname) }
