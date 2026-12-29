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
import dev.nickolaj.pocketnix.core.runSuspendCatching
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The terminal tabs and the module's theme, on the main thread.
 *
 * Each attach gives the tabs their sessions back ([GuestSessions.linkUp]) and applies
 * the config's theme and font. A link's drop leaves the tabs to
 * their own streams. The guest's stop ends those, as a stop that only
 * disconnects leaves the agent running: the tabs stay, ended. A switch of guest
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
    /** The active guest's id, for [GuestSessions]. */
    guestId: () -> String = { "" },
    /** The tabs' links and shares; null without a screen. */
    val actions: TerminalActions? = null,
    /** Builds its part of the main screen; null for none. */
    uiOf: ((TerminalFeature) -> FeatureUi)? = null,
    /** Whether the guest may get its first tab unasked, for [GuestSessions]; [ensureTab] when that becomes true. */
    firstTab: () -> Boolean = { true },
    /** How long [idle] waits for the agent, in ms. */
    idleAnswerMs: Long = GuestSessions.IDLE_ANSWER_MS,
    /** The active guest's name, for [GuestSessions]. */
    hostName: () -> String = { TabSession.SOME_HOST }
) : Feature,
    GuestScoped {
    override val id = Wire.FEATURE_TERMINAL

    /** The tabs' sessions in the guest. */
    private val sessions = GuestSessions(tabs, control, dialer, appVersion, guestId, idleAnswerMs, hostName, firstTab)

    /** [GuestSessions.restored]. */
    val restored: StateFlow<Boolean> get() = sessions.restored

    /** [GuestSessions.kept]. */
    val keepsSessions: Boolean get() = sessions.kept

    // The guest is the phone's VM, whose stop ends its sessions; one of a machine only disconnects.
    private var stopEnds = false

    /** Whether the agent may still run the session of a tab whose stream was lost, for the next link to continue: a stop of the VM would end it. */
    val runsDetached: Boolean get() = tabs.open().any { it.session?.mayRun == true }

    private val _guest = MutableStateFlow(guestId())

    /** The id of the guest whose tabs [tabs] has. It changes last in a switch, once [tabs] and [restored] have let go of the old guest's. */
    val guest: StateFlow<String> = _guest.asStateFlow()

    override val ui: FeatureUi? by lazy { uiOf?.invoke(this) }

    private val _typeface = MutableStateFlow<Typeface?>(null)

    /** The module's font, or null for the default monospace. */
    val typeface: StateFlow<Typeface?> = _typeface.asStateFlow()

    private val _themeRevision = MutableStateFlow(0)

    /** Bumped when the module's colors change, for views to redraw. */
    val themeRevision: StateFlow<Int> = _themeRevision.asStateFlow()

    /** The terminal's background colour; [themeRevision] says when it changed. */
    val background: Int get() = tabs.palette.background

    /** Where the terminal colours came from: default, saved or module. */
    private var themeSource = "default"

    // What an agent restart mustn't apply again: it would reset the colours a running tab's program set.
    private var applied: Theme? = null

    init {
        savedColors()?.let { applyColors(it, "saved") }
    }

    private val unserved: Boolean get() = (control.link.value as? ControlChannel.Link.Up)?.serves(id) == false

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        stopEnds = host.engine.value.localDisk
        if (!unserved) {
            scope.launch {
                host.control.config.map { it?.theme }.collect { theme ->
                    if (theme == null || theme == applied) return@collect
                    applied = theme
                    applyColors(theme.colors, "module")
                    saveColors(theme.colors)
                    loadFont(theme.font, theme.fontSha256)
                }
            }
        }
        // Also for an agent without terminals, which has no session to restore.
        sessions.linkUp(scope)
    }

    override fun detach(closeWindows: Boolean) {
        if (!closeWindows) return
        applied = null
        sessions.streamsEnd()
        if (stopEnds) tabs.guestStopped() else tabs.disconnectAll()
    }

    override fun guestRemoved(guest: GuestRecord) = sessions.forget(guest.id)

    override fun guestChanged(guest: GuestRecord) {
        // The old guest's sessions go on in its agent, and come back as tabs when it is attached again.
        sessions.guestChanged()
        tabs.releaseAll()
        _guest.value = guest.id
        _typeface.value = null
        val saved = savedColors()
        applyColors(saved.orEmpty(), if (saved != null) "saved" else "default")
    }

    /** [GuestSessions.open]. */
    fun openTab(profile: String? = null, command: String? = null): Tab? = sessions.open(profile, command)

    /** [openTab] for the person, who is about to type in it. */
    fun openTabToType(profile: String? = null): Tab? = openTab(profile)?.also { tabs.select(it.id, types = true) }

    /** [GuestSessions.isDefault]. */
    fun isDefaultProfile(profile: String): Boolean = sessions.isDefault(profile)

    /** [GuestSessions.ensureTab]. */
    fun ensureTab() = sessions.ensureTab()

    /** Whether the active guest runs, as far as its agent's dialer tells. */
    val guestRuns: Boolean get() = dialer() != null

    /** [GuestSessions.reopen]. */
    fun reopenTab(id: Int): Tab? = sessions.reopen(id)

    /** [GuestSessions.reopenLater]. */
    fun reopenTabLater(id: Int) = sessions.reopenLater(id)

    /** [GuestSessions.reopenNone]. */
    fun reopenNoTab() = sessions.reopenNone()

    /** [GuestSessions.idle]. */
    suspend fun idle(tab: Tab): Boolean = sessions.idle(tab)

    /** How many tabs are [Tab.over]. */
    val endedTabs: Flow<Int> = combine(tabs.tabs, tabs.closing, tabs.revision) { _, _, _ -> tabs.open().count { it.over } }.distinctUntilChanged()

    /** Starts every ended terminal tab again, each in its place, and tries those that lost their stream. */
    fun reopenEndedTabs() {
        for (tab in tabs.open().filter { it.ended }) reopenTab(tab.id)
    }

    /** Closes the [endedTabs]. */
    fun closeEndedTabs() {
        for (tab in tabs.open().filter { it.over }) tabs.close(tab.id)
    }

    /** The user's shell history for the command palette, newest first; empty while the agent can't be reached. */
    suspend fun history(): List<String> = runSuspendCatching {
        val h = control.call(JSONObject().put("type", Wire.TYPE_HISTORY).put("limit", HISTORY_LIMIT))
        val a = h.optJSONArray("entries") ?: return@runSuspendCatching emptyList()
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

    /** Debug builds, over adb, on the main thread: ends every tab's stream as a lost link does. */
    fun debugDrop() {
        sessions.streamsEnd()
        tabs.disconnectAll()
    }

    // A locked phone never gets here: nothing lays a view out.
    private suspend fun shownSurface(id: Int): TerminalSurface {
        val tab = tabs.all().firstOrNull { it.id == id } ?: error("no tab $id")
        tabs.select(id)
        while (true) {
            tabs.surfaces.surfaceOf(tab.model)?.takeIf { it.view.isLaidOut }?.let { return it }
            delay(SHOWN_POLL_MS)
        }
    }

    /**
     * Debug builds, over adb, from any thread: whether the screen is [Tabs.shown],
     * the focused tab, [selectedWindow] (0 when no GUI window has focus), and `nowNs` (`System.nanoTime`),
     * and each tab's engine, whether it runs and its [TerminalCounters], under `tabs` by id.
     */
    fun debugStats(selectedWindow: Int = 0): JSONObject = JSONObject().apply {
        put("shown", tabs.shown)
        put("selected", tabs.focused.value)
        put("selectedWindow", selectedWindow)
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

    override fun stats(): JSONObject = debugStats()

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
            runSuspendCatching { fonts.get(dialer, sha) }.onFailure { Log.w(TAG, "font: ${it.message}") }.getOrNull()
        } ?: return
        _typeface.value = runCatching { loadTypeface(file) }.onFailure { Log.w(TAG, "font: ${it.message}") }.getOrNull()
    }

    internal companion object {
        const val TAG = "TerminalFeature"
        const val HISTORY_LIMIT = 1000
        const val SHOWN_POLL_MS = 20L
    }
}
