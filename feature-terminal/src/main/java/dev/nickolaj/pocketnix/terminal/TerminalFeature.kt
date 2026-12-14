package dev.nickolaj.pocketnix.terminal

import android.graphics.Typeface
import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Theme
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.FeatureUi
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestScoped
import dev.nickolaj.pocketnix.core.Knob
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The terminal tabs and the module's theme, on the main thread.
 *
 * Each attach gives a guest with no running terminal a first tab, and applies
 * the config's theme and font. A tab needs nothing from the control link, so
 * tabs open, run and reopen while it's down, and a link's drop leaves them to
 * their own streams. The guest's stop ends their streams, as a stop that only
 * disconnects leaves the agent running: the tabs stay, ended, and a tab whose
 * stream was lost reopens on its session if the agent kept it. A switch of guest
 * takes them off the screen without closing their sessions, which come back as tabs
 * when that guest is attached again, and takes the next guest's saved colours. An agent without the
 * terminal feature gets no tabs and no theme.
 */
class TerminalFeature(
    val tabs: Tabs,
    private val fonts: FontCache,
    private val control: ControlChannel,
    /** The active guest's agent, null while none runs: [FeatureHost.dialer], reachable before the first attach. */
    private val dialer: () -> AgentDialer?,
    private val appVersion: String,
    /** The active guest's last module colours, applied at once: the agent answers long after the first frame. */
    private val savedColors: () -> Map<String, String>?,
    private val saveColors: (Map<String, String>) -> Unit,
    override val knobs: List<Knob<*>> = emptyList(),
    private val loadTypeface: (File) -> Typeface? = Typeface::createFromFile,
    /** The active guest's id: whose agent a close the app owes is for. */
    private val guestId: () -> String = { "" },
    /** The tabs' links and shares; null without a screen. */
    val actions: TerminalActions? = null,
    /** Builds its part of the main screen; null for none. */
    uiOf: ((TerminalFeature) -> FeatureUi)? = null
) : Feature,
    GuestScoped {
    override val id = Wire.FEATURE_TERMINAL

    override val ui: FeatureUi? by lazy { uiOf?.invoke(this) }

    private val _typeface = MutableStateFlow<Typeface?>(null)

    /** The module's font, or null for the default monospace. */
    val typeface: StateFlow<Typeface?> = _typeface.asStateFlow()

    private val _themeRevision = MutableStateFlow(0)

    /** Bumped when the module's colors change, for views to redraw. */
    val themeRevision: StateFlow<Int> = _themeRevision.asStateFlow()

    /** The terminal's background colour; [themeRevision] says when it changed. */
    val background: Int get() = tabs.palette.background

    /** The terminal's text colour; [themeRevision] says when it changed. */
    val foreground: Int get() = tabs.palette.foreground

    /** Where the terminal colours came from: default, saved or module. */
    private var themeSource = "default"

    // What an agent restart mustn't apply again: it would reset the colours a running tab's program set.
    private var applied: Theme? = null

    init {
        savedColors()?.let { applyColors(it, "saved") }
    }

    private val unserved: Boolean get() = (control.link.value as? ControlChannel.Link.Up)?.serves(id) == false

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        if (unserved) return
        scope.launch {
            host.control.config.map { it?.theme }.collect { theme ->
                if (theme == null || theme == applied) return@collect
                applied = theme
                applyColors(theme.colors, "module")
                saveColors(theme.colors)
                loadFont(theme.font, theme.fontSha256)
            }
        }
        val reattaches = (control.link.value as? ControlChannel.Link.Up)?.serves(id, Wire.TERMINAL_REATTACH_VERSION) == true
        if (reattaches) {
            // One at a time: two would each give a listed session a tab, or reattach a tab twice.
            val previous = restoring
            restoring = scope.launch {
                previous?.cancelAndJoin()
                restoreSessions()
            }
        } else {
            openFirstTab()
        }
    }

    // A boot lands in a shell, not the console; a reconnect keeps the tabs it has.
    private fun openFirstTab() {
        if (tabs.all().none { it.kind is Tab.Kind.Pty && it.model.running }) openTab()
    }

    // The restore under way, on the main thread.
    private var restoring: Job? = null

    /**
     * On the link's return to an agent that keeps sessions: delivers the closes it missed, then reattaches each dropped tab
     * to its session, continuing its model from the bytes read, or ends it with [PtyBackend.SESSION_GONE] when the agent
     * has none; a live session no tab shows, as after an app restart, gets a tab that replays the session's kept output,
     * up to [MAX_RESTORED_TABS] of them. A guest with no session at all gets a first tab. Cancelled, it does nothing more.
     */
    private suspend fun restoreSessions() {
        val dialer = dialer() ?: return
        val guest = guestId()
        val hadRunning = tabs.all().any { it.kind is Tab.Kind.Pty && it.model.running }
        for (close in synchronized(undeliveredCloses) { owed(guest).toList() }) {
            // Kept until known delivered: a cancellation here leaves it for the next restore.
            if (withContext(Dispatchers.IO) { PtyBackend.closeKept(dialer, appVersion, close.first, close.second) }) {
                synchronized(undeliveredCloses) { owed(guest).remove(close) }
            }
        }
        val live = try {
            liveSessions()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sessions: ${e.message}")
            null
        }
        if (live == null) {
            openFirstTab()
            return
        }
        var started = 0
        for (tab in tabs.all()) {
            val kind = tab.kind as? Tab.Kind.Pty ?: continue
            val old = backends[tab.id]?.takeIf { tab.ended && it.resumable } ?: continue
            val next = if (live.any { it.tab == old.agentTab }) backend(kind.profile, kind.command, old.agentTab, old.received) else Gone
            if (next == null) continue
            if (tabs.resume(tab.id, next) { (next as? PtyBackend)?.agentTab.orEmpty() } == null) continue
            if (next is PtyBackend) {
                track(tab.id, next)
                started++
            } else {
                backends.remove(tab.id)
            }
        }
        // A resumed tab's id is its session's from the resume on, before the agent answers.
        val taken = tabs.all().mapTo(HashSet()) { it.agentId }
        var opened = 0
        for (session in live) {
            if (!taken.add(session.tab)) continue
            if (opened == MAX_RESTORED_TABS) {
                Log.w(TAG, "sessions: no tab for ${session.tab} and the rest, past $MAX_RESTORED_TABS")
                break
            }
            val kind = Tab.Kind.Pty(session.profile.ifEmpty { "shell" }, session.command.ifEmpty { null })
            // From the ring's start: a replay that doesn't start there is a gap the backend starts the model over at.
            val backend = backend(kind.profile, kind.command, session.tab) ?: continue
            tabs.open(kind, backend) { backend.agentTab }.also { track(it.id, backend) }
            opened++
            started++
        }
        if (!hadRunning && started == 0) openFirstTab()
    }

    private class Live(val tab: String, val profile: String, val command: String)

    /** The agent's live sessions, in its order; an entry that isn't one, or is out of bounds, is left out. */
    private suspend fun liveSessions(): List<Live> {
        val a = control.call(JSONObject().put("type", Wire.TYPE_SESSIONS)).optJSONArray("sessions") ?: return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val s = a.optJSONObject(i) ?: return@mapNotNull null
            val live = Live(s.optString("tab"), s.optString("profile"), s.optString("command"))
            live.takeIf { it.tab.isNotEmpty() && it.tab.length <= MAX_TAB_ID_CHARS && it.profile.length <= MAX_PROFILE_CHARS && it.command.length <= MAX_COMMAND_CHARS }
        }
    }

    /** What a tab whose session the agent no longer has continues on: it ends at once with the reason. */
    private object Gone : TerminalBackend {
        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) = sink.onExit(null, PtyBackend.SESSION_GONE)
        override fun write(data: ByteArray, offset: Int, count: Int) = throw IOException("the session is gone")
        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
        override fun close() = Unit
    }

    /**
     * Per guest id, the sessions whose tab was closed while that guest's agent couldn't be reached, and the bytes read of
     * each: closed on that guest's next attach, and never sent to another guest's agent.
     */
    private val undeliveredCloses = HashMap<String, MutableList<Pair<String, Long>>>()

    private fun owed(guest: String): MutableList<Pair<String, Long>> = undeliveredCloses.getOrPut(guest) { mutableListOf() }

    /** The ids of the sessions of [guest] whose close is still owed to its agent. */
    internal fun owedCloses(guest: String): List<String> = synchronized(undeliveredCloses) { owed(guest).map { it.first } }

    override fun detach(closeWindows: Boolean) {
        if (!closeWindows) return
        applied = null
        tabs.disconnectAll()
    }

    // Its agent is out of reach for good, so nothing would deliver them.
    override fun guestRemoved(guest: GuestRecord) {
        synchronized(undeliveredCloses) { undeliveredCloses.remove(guest.id) }
    }

    override fun guestChanged(guest: GuestRecord) {
        // The old guest's sessions go on in its agent, and come back as tabs when it is attached again.
        tabs.releaseAll()
        _typeface.value = null
        val saved = savedColors()
        applyColors(saved.orEmpty(), if (saved != null) "saved" else "default")
    }

    /** A new terminal tab running [profile], or [command] when set; null while the agent can't be reached. */
    fun openTab(profile: String? = null, command: String? = null): Tab? {
        val cfg = control.config.value
        val name = profile ?: cfg?.defaultProfile?.takeIf { it.isNotEmpty() } ?: "shell"
        val backend = backend(name, command) ?: return null
        return tabs.open(Tab.Kind.Pty(name, command), backend) { backend.agentTab }.also { track(it.id, backend) }
    }

    /**
     * Starts ended tab [id] again ([Tabs.reopen]): its session, if the agent kept it through a lost link, else a new
     * session of its profile and command; null if it can't.
     */
    fun reopenTab(id: Int): Tab? {
        val kind = tabs.all().firstOrNull { it.id == id && it.ended }?.kind as? Tab.Kind.Pty ?: return null
        val kept = backends[id]?.takeIf { it.resumable }
        if (kept != null) {
            // The model is still there: it continues from the bytes it has read.
            val backend = backend(kind.profile, kind.command, kept.agentTab, kept.received) ?: return null
            return tabs.resume(id, backend) { backend.agentTab }?.also { track(id, backend) }
        }
        val backend = backend(kind.profile, kind.command) ?: return null
        return tabs.reopen(id, backend) { backend.agentTab }?.also { track(id, backend) }
    }

    /** Starts every ended terminal tab again, each in its place. */
    fun reopenEndedTabs() {
        for (tab in tabs.all().filter { it.ended }) reopenTab(tab.id)
    }

    private fun backend(profile: String, command: String?, reattach: String? = null, offset: Long = 0): PtyBackend? {
        if (unserved) return null
        val guest = guestId()
        return dialer()?.let {
            PtyBackend(it, profile, appVersion, command, reattach, offset) { tab, read -> synchronized(undeliveredCloses) { owed(guest) += tab to read } }
        }
    }

    /** Each terminal tab's backend, by tab id: whether its session can be reattached. */
    private val backends = HashMap<Int, PtyBackend>()

    private fun track(id: Int, backend: PtyBackend) {
        val open = tabs.all().mapTo(HashSet()) { it.id }
        backends.keys.retainAll(open)
        backends[id] = backend
    }

    /** The user's shell history for the command palette, newest first; empty while the agent can't be reached. */
    suspend fun history(): List<String> = runCatching {
        val h = control.call(JSONObject().put("type", Wire.TYPE_HISTORY).put("limit", HISTORY_LIMIT))
        val a = h.optJSONArray("entries") ?: return@runCatching emptyList()
        (0 until a.length()).map { a.getString(it) }
    }.onFailure { Log.w(TAG, "history: ${it.message}") }.getOrDefault(emptyList())

    /**
     * Debug builds, over adb, on the main thread: opens a tab once the agent
     * is up and types [input] into it, as [debugType] does; returns its id.
     * Throws when the tab can't open.
     */
    suspend fun debugOpenTab(profile: String?, input: String, enter: Boolean): Int {
        control.link.first { it is ControlChannel.Link.Up }
        val tab = openTab(profile?.takeIf { it.isNotEmpty() }) ?: error("the VM stopped")
        debugType(tab.id, input, enter)
        return tab.id
    }

    /** Debug builds, over adb: types [input] into tab [id], then Enter if [enter]; throws without such a tab. */
    fun debugType(id: Int, input: String, enter: Boolean) {
        val tab = tabs.all().firstOrNull { it.id == id } ?: error("no tab $id")
        val text = if (enter) "$input\r" else input
        if (text.isNotEmpty()) tab.model.write(text)
    }

    /**
     * Debug builds, over adb, on the main thread: shows tab [id], selects its cells
     * as [TerminalSurface.select] does and returns the text copied. Throws without
     * such a tab, or for a row that isn't there; waits for a screen to show the tab.
     */
    suspend fun debugSelect(id: Int, startRow: Int, startColumn: Int, endRow: Int, endColumn: Int): String = shownSurface(id).select(startRow, startColumn, endRow, endColumn) ?: error("tab $id has no row $startRow or $endRow")

    /** Debug builds, over adb, on the main thread: shows tab [id] and takes the selection's Paste; throws as [debugSelect], or when the clipboard can't be read. */
    suspend fun debugPaste(id: Int) {
        val model = shownSurface(id).model ?: error("no tab $id")
        if (!tabs.pasteClipboard(model)) error("the clipboard can't be read, or tab $id has ended")
    }

    // A locked phone never gets here: nothing lays a view out.
    private suspend fun shownSurface(id: Int): TerminalSurface {
        val tab = tabs.all().firstOrNull { it.id == id } ?: error("no tab $id")
        tabs.select(id)
        while (true) {
            val surface = tabs.surface
            if (surface != null && surface.model === tab.model && surface.view.isLaidOut) return surface
            delay(SHOWN_POLL_MS)
        }
    }

    /**
     * Debug builds, over adb, from any thread: whether the screen is [Tabs.shown],
     * the selected tab and `nowNs` (`System.nanoTime`), and each tab's engine, whether
     * it runs and its [TerminalCounters], under `tabs` by id.
     */
    fun debugStats(): JSONObject = JSONObject().apply {
        put("shown", tabs.shown)
        put("selected", tabs.selected.value)
        put("selectedWindow", tabs.selectedWindow.value)
        put("nowNs", System.nanoTime())
        val each = JSONObject()
        for (tab in tabs.all()) {
            val c = tab.model.counters
            each.put(
                tab.id.toString(),
                JSONObject()
                    .put("engine", tab.engine.id)
                    .put("running", tab.model.running)
                    .put("bytesAppended", c.bytesAppended)
                    .put("appends", c.appends)
                    .put("appendNs", c.appendNs)
                    .put("lastAppendAtNs", c.lastAppendAtNs)
                    .put("draws", c.draws)
                    .put("drawNs", c.drawNs)
            )
        }
        put("tabs", each)
    }

    /** The control dump's line for the terminal's colours. */
    fun themeLine(): String = "theme background=#%06x source=$themeSource".format(background and 0xffffff)

    /**
     * The control dump's tab lines, which `pocketnix control wait` parses: for
     * every tab (only tab [only] if given; throws without it), its header and
     * then the last [lines] of its transcript as `|<id>| <line>`. They aren't
     * [dump]'s because each dump picks [only] and [lines].
     */
    fun tabLines(only: Int?, lines: Int): List<String> = buildList {
        val shown = tabs.all().filter { only == null || it.id == only }
        if (shown.isEmpty()) error("no tab $only")
        for (tab in shown) {
            add("tab ${tab.id} ${tab.kind} '${tab.title}' running=${tab.model.running}")
            for (line in tab.model.transcript(TerminalModel.Screen.ACTIVE).lines().takeLast(lines)) add("|${tab.id}| $line")
        }
    }

    private fun applyColors(colors: Map<String, String>, source: String) {
        themeSource = source
        tabs.palette = tabs.engine.defaultPalette.with(colors)
        _themeRevision.value++
    }

    private suspend fun loadFont(path: String?, sha: String?) {
        if (path == null || sha == null) {
            _typeface.value = null
            return
        }
        val dialer = dialer() ?: return
        val file = withContext(Dispatchers.IO) {
            runCatching { fonts.get(dialer, sha) }.onFailure { Log.w(TAG, "font: ${it.message}") }.getOrNull()
        } ?: return
        _typeface.value = runCatching { loadTypeface(file) }.onFailure { Log.w(TAG, "font: ${it.message}") }.getOrNull()
    }

    internal companion object {
        const val TAG = "TerminalFeature"
        const val HISTORY_LIMIT = 1000
        const val SHOWN_POLL_MS = 20L

        /** The most tabs a restore opens for sessions the agent lists and no tab shows. */
        const val MAX_RESTORED_TABS = 32

        /** The longest session id, profile and command a sessions answer may give: anything longer is no session. */
        const val MAX_TAB_ID_CHARS = 128
        const val MAX_PROFILE_CHARS = 256
        const val MAX_COMMAND_CHARS = 16 * 1024
    }
}
