package dev.nickolaj.pocketnix.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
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
    origin: Origin = Origin.User
) {
    /** How the tab came to be; a reopen keeps it. */
    var origin: Origin = origin
        internal set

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
            Kind.Console -> "Console"
            is Kind.Pty -> tabTitle(userTitle, model.title, kind.name)
        }

    /** A terminal tab whose session is over; the console never ends. */
    val ended: Boolean get() = kind != Kind.Console && !model.running

    /** Whether it [ended] for good; the session of one that only lost its stream may run on in the guest. */
    val over: Boolean get() = ended && session?.mayRun != true

    /** [TabSession.agentId], "" for the console. */
    val agentId: String get() = session?.agentId.orEmpty()

    /** [TabSession.guest], "" for the console. */
    val host: String get() = session?.guest.orEmpty()

    /** The highest is that of the tab that got the focus last; 0 for one that never had it. */
    internal var lastUsed = 0L

    /** Rang or notified while nobody watched it; cleared when it's shown. */
    @Volatile var attention = false
        internal set
}

/** A terminal tab's title: the [user]'s, else the shell's [osc] title, else the [profile]'s name; blank counts as unset. */
fun tabTitle(user: String, osc: String?, profile: String): String = user.ifBlank { null } ?: osc?.takeIf { it.isNotBlank() } ?: profile

/**
 * The open terminal tabs, and which of them the shell currently focuses ([focused]).
 * The console comes first and stays.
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
    /** Whether [tab] has the engine that a new one would get. */
    fun hasNewEngine(tab: Tab): Boolean = tab.engine.id == tabEngine().id

    /** The views tabs show in, while a screen has any. */
    val surfaces = TerminalSurfaces()

    /** Told when a tab asks for attention, and when that's been seen. */
    interface Alerts {
        /** A bell ([title] and [body] null) or an OSC 9/777 notification; [watched] if it was in view, [screenShown] as [shown]. */
        fun alert(tab: Tab, watched: Boolean, screenShown: Boolean, title: String?, body: String?)
        fun seen(tab: Tab)
    }

    @Volatile var alerts: Alerts? = null

    /** Called at each [select], with its [types][select]. */
    @Volatile var onSelectTab: ((Tab, types: Boolean) -> Unit)? = null

    /** Called as a terminal tab's session ends, before anything else hears of it: the tab may continue at once. */
    @Volatile var onEnded: ((Tab) -> Unit)? = null

    /** Called for an ended tab that started again by itself, as the terminal a guest gets once it's up. */
    @Volatile var onStartedAgain: ((Tab) -> Unit)? = null

    /** Screens started and not yet stopped: a new instance's start can come before the old one's stop. */
    private var screensStarted = 0

    /**
     * Whether the shell is on screen, so the focused tab is in view; not
     * whether the app is in front, which a popped-out guest window can be
     * instead (`AppForeground`). Readable from any thread.
     */
    @Volatile var shown = false
        private set

    /** A screen's `onStart`, on the main thread. */
    fun screenStarted() {
        screensStarted++
        shown = true
        focusedTab()?.let {
            seen(it)
            surfaces.redraw(it.model)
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

    private val _focused = MutableStateFlow(NO_TAB)

    /** The focused tab's id as reported by the shell, or [NO_TAB] when no terminal or console has focus. */
    val focused: StateFlow<Int> = _focused.asStateFlow()

    /** Bumped when a title, a session's running state or its [Tab.agentId] changes, which [tabs] doesn't tell. */
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** A tab's [Tab.agentId] arrived; from any thread. */
    internal fun idKnown() = _revision.update { it + 1 }

    private val _consoleOpen = MutableStateFlow(false)

    /** Whether the console is one of the shell's windows: from its [select] until [closeConsole], or another guest's tabs. */
    val consoleOpen: StateFlow<Boolean> = _consoleOpen.asStateFlow()

    /** Ends [consoleOpen]; the console itself goes on. */
    fun closeConsole() {
        _consoleOpen.value = false
    }

    /** A tab of [kind] on [backend], the first stream of [session]. The shell focuses new [Origin.User] tabs itself. */
    fun open(kind: Tab.Kind.Pty, backend: TerminalBackend, session: TabSession? = null, origin: Origin = Origin.User): Tab {
        val engine = tabEngine()
        val tab = Tab(nextId++, kind, model(engine, backend), engine, session, origin)
        _tabs.update { it + tab }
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
        val tab = Tab(id, old.kind, model(old.engine, backend), old.engine, session, old.origin).apply {
            userTitle = old.userTitle
            lastUsed = old.lastUsed
        }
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

    /**
     * Gives terminal tab [id] the user title [title]; blank clears it, so the shell's title shows again. Left as [shown],
     * what the person was given to change, it changes nothing: that may be the shell's title, which is to stay live.
     */
    fun rename(id: Int, title: String, shown: String? = null) {
        if (title.trim() == shown?.trim()) return
        val tab = _tabs.value.firstOrNull { it.id == id }?.takeIf { it.kind != Tab.Kind.Console } ?: return
        tab.userTitle = title.trim()
        _revision.update { it + 1 }
    }

    /** Asks the shell to show tab [id], picked by the person: with the keyboard, if it [types] in it at once. One that is [closing] stays. */
    fun select(id: Int, types: Boolean = false) {
        val tab = _tabs.value.firstOrNull { it.id == id } ?: return
        if (_closing.value?.id == id) keep()
        if (id == console.id) _consoleOpen.value = true
        onSelectTab?.invoke(tab, types)
    }

    /**
     * Records that the shell focuses tab [tabId], or null when no tab has focus.
     * Clears attention when the tab is on screen.
     */
    fun focusChanged(tabId: Int?) {
        val focused = tabId?.let { id -> _tabs.value.firstOrNull { it.id == id } }
        focused?.lastUsed = ++uses
        _focused.value = focused?.id ?: NO_TAB
        if (shown) focused?.let(::seen)
    }

    private var uses = 0L

    private fun focusedTab(): Tab? = _tabs.value.firstOrNull { it.id == _focused.value }

    private val _closing = MutableStateFlow<Tab?>(null)

    /** The tab that [closeSoon] took off the screen: one of [tabs] still, with its session running, until [keep] or [settle]. */
    val closing: StateFlow<Tab?> = _closing.asStateFlow()

    /** Takes tab [id] off the screen as [close] does, to close at the next [settle]. There is one such tab: another closes now. */
    fun closeSoon(id: Int) {
        val tab = _tabs.value.firstOrNull { it.id == id } ?: return
        if (tab.kind == Tab.Kind.Console || _closing.value?.id == id) return
        settle()
        _closing.value = tab
        alerts?.seen(tab)
        if (_focused.value == id) _focused.value = NO_TAB
    }

    /** The [closing] tab stays, in its place and without the focus. */
    fun keep() {
        _closing.value?.origin = Origin.Restored
        _closing.value = null
    }

    /** Closes the [closing] tab. */
    fun settle() {
        close(_closing.value?.id ?: return)
    }

    /** Closes tab [id]. What shows after it is the strip's to decide, reported back via [focusChanged]. */
    fun close(id: Int) {
        val tab = _tabs.value.firstOrNull { it.id == id } ?: return
        if (tab.kind == Tab.Kind.Console) return
        tab.model.finish()
        tab.session?.closeForGood()
        _tabs.value -= tab
        // After: before, it would be back for a moment.
        if (_closing.value?.id == id) _closing.value = null
        alerts?.seen(tab)
        if (_focused.value == id) _focused.value = NO_TAB
    }

    /** The guest's streams end: each terminal session ends as a lost link, and its tab stays, to reopen. */
    fun disconnectAll() {
        for (tab in _tabs.value) if (tab.kind != Tab.Kind.Console) tab.model.disconnect()
    }

    /** [disconnectAll] for a guest that stopped and took its sessions along. */
    fun guestStopped() {
        for (tab in _tabs.value) tab.session?.guestStopped()
        // Those whose stream ended before this are only now over.
        _revision.update { it + 1 }
        disconnectAll()
    }

    /**
     * Takes every terminal tab off the screen without closing its session: each ends as a lost link, which an agent that
     * keeps sessions holds for a reattach, and none is closed for good, as [close] does. But the [closing] one is closed.
     */
    fun releaseAll() {
        settle()
        val released = _tabs.value.filter { it.kind != Tab.Kind.Console }
        for (tab in released) tab.model.disconnect()
        _tabs.value -= released.toSet()
        for (tab in released) alerts?.seen(tab)
        closeConsole()
        if (focusedTab() == null) _focused.value = NO_TAB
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
        val watched = shown && tab.id == _focused.value
        if (!watched && !tab.attention) {
            tab.attention = true
            _revision.update { it + 1 }
        }
        alerts?.alert(tab, watched, shown, title, body)
    }

    /** Whether [pasteClipboard] has something to paste and [model] a program to take it. */
    fun canPaste(model: TerminalModel): Boolean = model.running && context.getSystemService(ClipboardManager::class.java)?.hasPrimaryClip() == true

    /** Types the phone's clipboard into [model] as a paste, after what its keyboard still composes; false if it can't be read, as outside the foreground, or nothing took it. */
    fun pasteClipboard(model: TerminalModel): Boolean {
        surfaces.surfaceOf(model)?.settle()
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return false
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() ?: return false
        return model.paste(text, submit = false)
    }

    fun all(): List<Tab> = _tabs.value

    /** [all] but the [closing] one. */
    fun open(): List<Tab> = _tabs.value.filter { it.id != _closing.value?.id }

    private inner class Events(private val model: TerminalModel) : TerminalModel.Listener {
        override fun screenChanged() {
            // Hidden or locked, a redraw per output batch is battery for nothing.
            if (shown) surfaces.redraw(model) else surfaces.markStale(model)
        }

        override fun titleChanged() {
            _revision.update { it + 1 }
        }

        override fun finished() {
            _tabs.value.firstOrNull { it.model === model && it.kind != Tab.Kind.Console }?.let { onEnded?.invoke(it) }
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

/** The app's tabs, starting with [console]'s; their alerts name [hostName] and tag [guestId] ([TabAlerts]). */
fun appTabs(
    context: Context,
    console: ConsoleLog,
    appVersion: String,
    hostName: () -> String,
    guestId: () -> String = { GuestRecord.LOCAL_ID },
    tabEngine: () -> TerminalEngine
): Tabs = Tabs(context, console.backend(), appVersion, tabEngine = tabEngine).apply { alerts = TabAlerts(context, hostName, guestId) }
