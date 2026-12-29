package dev.nickolaj.pocketnix.terminal

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * The terminal tabs' sessions in the active guest, on the main thread: which session a tab opens, continues or gets back
 * when the link returns, and the closes the app still owes an agent it couldn't reach. A tab needs nothing from the
 * control link, so tabs open and reopen while it's down.
 */
class GuestSessions(
    private val tabs: Tabs,
    private val control: ControlChannel,
    /** The active guest's agent, null while none runs. */
    private val dialer: () -> AgentDialer?,
    private val appVersion: String,
    /** The active guest's id: whose agent a close is owed to. */
    private val guestId: () -> String,
    private val idleAnswerMs: Long = IDLE_ANSWER_MS,
    /** [TabSession.hostName] of the active guest. */
    private val hostName: () -> String = { TabSession.SOME_HOST },
    /** Whether a guest left with no running tab gets one, asked each time; after a no, [ensureTab] is the caller's. */
    private val firstTab: () -> Boolean = { true }
) {
    private val owed = OwedCloses(appVersion)

    // The restore under way.
    private var restoring: Job? = null

    // The tabs that ran as the link came up: their streams are older, and may end as lost only now, with no next link to
    // continue them.
    private val older = HashSet<Int>()

    // The tabs of [reopenLater], in the order asked for.
    private val wanted = LinkedHashSet<Int>()

    init {
        tabs.onEnded = { tab -> if (older.remove(tab.id)) keepOn(tab) }
    }

    private val _restored = MutableStateFlow(false)

    /**
     * Whether every session the guest's agent keeps has its tab, so that one without a tab is gone: the agent listed them
     * on this link, or keeps none. False from a new link or guest until then, and after a list that failed.
     */
    val restored: StateFlow<Boolean> = _restored.asStateFlow()

    private val link: ControlChannel.Link.Up? get() = control.link.value as? ControlChannel.Link.Up

    /** Whether the agent runs a session on without a stream, for a tab to continue it later; false while there is no link to say so. */
    val kept: Boolean get() = link?.serves(Wire.FEATURE_TERMINAL, Wire.TERMINAL_REATTACH_VERSION) == true

    // An agent known not to serve terminals counts as none.
    private fun reachable(): AgentDialer? = if (link?.serves(Wire.FEATURE_TERMINAL) == false) null else dialer()

    private fun session(kind: Tab.Kind.Pty, existing: String? = null): TabSession {
        val guest = guestId()
        return TabSession(guest, kind.profile, kind.command, appVersion, ::reachable, { dialer, tab, read -> owed.close(guest, dialer, tab, read) }, existing, tabs::idKnown, hostName)
    }

    /** A new tab running [profile], or [command] when set; null while the agent can't be reached. */
    fun open(profile: String? = null, command: String? = null): Tab? = open(Tab.Kind.Pty(profile ?: defaultProfile(), command), null, Origin.User)

    private fun defaultProfile() = control.config.value?.defaultProfile?.takeIf { it.isNotEmpty() } ?: "shell"

    /** Whether a new tab runs [profile] unless told otherwise. Any may be the one while there is no link to say so. */
    fun isDefault(profile: String): Boolean = control.config.value == null || profile == defaultProfile()

    private fun open(kind: Tab.Kind.Pty, existing: String?, origin: Origin): Tab? {
        val session = session(kind, existing)
        return tabs.open(kind, session.attach() ?: return null, session, origin)
    }

    /**
     * Starts ended tab [id] again: its session, if the agent may still hold it, else a new one of its profile and command
     * below its old text. A tab left on a full-screen program's screen, which has nowhere below, gives its place to a new
     * [Tab] instead. Null if it can't.
     */
    fun reopen(id: Int): Tab? {
        wanted -= id
        val tab = tabs.all().firstOrNull { it.id == id && it.ended } ?: return null
        val kind = tab.kind as? Tab.Kind.Pty ?: return null
        tab.session?.takeIf { it.mayRun }?.let { return tabs.resume(id, it.attach(tab.model) ?: return null) }
        tab.session?.takeIf { !tab.model.alternateScreen }?.let { return tabs.resume(id, it.attachBelow(tab.model) ?: return null) }
        val session = session(kind)
        return tabs.reopen(id, session.attach() ?: return null, session)
    }

    /** Ended tab [id] is to [reopen] with this guest's next link, once the tabs have their sessions back. */
    fun reopenLater(id: Int) {
        wanted += id
    }

    /** The person stops the guest: no tab of [reopenLater] is to start with its next link, which may be much later. */
    fun reopenNone() = wanted.clear()

    /**
     * The link is up: the tabs get back the sessions an agent that keeps them holds, in [scope], those of [reopenLater]
     * start again, and a guest left with no running tab gets a first one, if [firstTab] says so by then: the shell used
     * last that was cut off starts again, below its old text, else a new one opens. Cancelled, it does nothing more.
     */
    fun linkUp(scope: CoroutineScope) {
        // One at a time: two would each give a listed session a tab, or reattach a tab twice.
        val previous = restoring
        previous?.cancel()
        _restored.value = false
        older.clear()
        tabs.all().filter { it.kind is Tab.Kind.Pty && it.model.running }.mapTo(older) { it.id }
        val up = link
        if (up?.serves(Wire.FEATURE_TERMINAL, Wire.TERMINAL_REATTACH_VERSION) != true) {
            // It keeps no sessions, so those of dropped tabs are gone.
            if (up != null) {
                continueTabs(emptyList())
                reopenWanted()
            }
            openFirst()
            // Without a link nothing is known of the agent.
            _restored.value = up != null
            return
        }
        restoring = scope.launch {
            previous?.join()
            restore()
        }
    }

    /** Another guest is active: whose sessions have tabs isn't known until its link is up. */
    fun guestChanged() {
        restoring?.cancel()
        _restored.value = false
        older.clear()
        wanted.clear()
    }

    /** The app itself ends the tabs' streams next: none is to go on by itself. */
    fun streamsEnd() = older.clear()

    /**
     * The tabs of [reopenLater] and the first tab that [firstTab] held back, now that it says yes: the latter opened unless
     * one runs. While the link is down or the tabs are being restored it does nothing, as both end in asking for them.
     */
    fun ensureTab() {
        if (link == null || restoring?.isActive == true) return
        reopenWanted()
        openFirst()
    }

    /** Guest [id] is removed: its agent is out of reach for good, so nothing would deliver the closes owed to it. */
    fun forget(id: String) = owed.forget(id)

    /** The ids of the sessions of guest [id] whose close is still owed to its agent. */
    internal fun owedCloses(id: String): List<String> = owed.of(id)

    // A boot lands in a shell, not the console; a reconnect keeps the tabs it has.
    private fun openFirst() {
        // One still wanted starts with the next link, and this would stand beside it.
        if (!firstTab() || anyRunning() || wanted.isNotEmpty()) return
        val shell = Tab.Kind.Pty(defaultProfile())
        // Else each restart of the agent would leave a dead page. No full-screen program's: its text would go with its screen.
        val left = tabs.open().filter { it.kind == shell && it.ended && it.session?.cutOff == true && !it.model.alternateScreen && tabs.hasNewEngine(it) }.maxByOrNull { it.lastUsed }
        if (left == null) {
            open(shell, null, Origin.First)
        } else {
            left.session?.attachBelow(left.model)?.let { tabs.resume(left.id, it) }?.let { tabs.onStartedAgain?.invoke(it) }
        }
    }

    private fun reopenWanted() {
        // On a link that dropped while the agent was asked they'd only fail: they start with the next. And where the first
        // tab is held back, one of these would do the harm too: a VM that a job booted would stay on.
        if (link == null || !firstTab()) return
        // None stays wanted, also not one that couldn't: the person sees it ended, and may have changed their mind by the next link.
        val started = wanted.toList().mapNotNull(::reopen)
        started.lastOrNull()?.let { tabs.onStartedAgain?.invoke(it) }
    }

    private fun anyRunning() = tabs.all().any { it.kind is Tab.Kind.Pty && it.model.running }

    private suspend fun restore() {
        val dialer = reachable() ?: return
        val hadRunning = anyRunning()
        val shown = tabs.all().mapTo(HashSet()) { it.agentId }
        // Before the list, which would give a closed tab's session a tab again.
        owed.deliver(guestId(), dialer)
        val live = try {
            // Not one whose tab closed while the agent answered.
            liveSessions().filter { s -> s.tab !in shown || tabs.all().any { it.agentId == s.tab } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sessions: ${e.message}")
            reopenWanted()
            openFirst()
            return
        }
        val continued = continueTabs(live)
        val opened = openUnshown(live)
        reopenWanted()
        if (!hadRunning && continued + opened == 0) openFirst()
        // An agent lost meanwhile left listed sessions without a tab.
        _restored.value = reachable() != null
    }

    private fun keepOn(tab: Tab) {
        if (kept) tab.session?.takeIf { it.canContinue }?.attach(tab.model)?.let { tabs.resume(tab.id, it) }
    }

    /** Continues each dropped tab on its session, or ends it as gone when [live] lacks that; how many continue. */
    private fun continueTabs(live: List<Live>): Int = tabs.all().count { tab ->
        val session = tab.session?.takeIf { tab.ended && it.canContinue } ?: return@count false
        val listed = live.any { it.tab == session.agentId }
        val stream = (if (listed) session.attach(tab.model) else session.gone()) ?: return@count false
        tabs.resume(tab.id, stream) != null && listed
    }

    /** A tab for each of [live] that none shows, as after an app restart, up to [Wire.MAX_SESSIONS] of them; how many opened. */
    private fun openUnshown(live: List<Live>): Int {
        val shown = tabs.all().mapTo(HashSet()) { it.agentId }
        val unshown = live.filter { shown.add(it.tab) }
        if (unshown.size > Wire.MAX_SESSIONS) Log.w(TAG, "sessions: no tab for ${unshown[Wire.MAX_SESSIONS].tab} and the rest, past ${Wire.MAX_SESSIONS}")
        return unshown.take(Wire.MAX_SESSIONS).count { open(Tab.Kind.Pty(it.profile.ifEmpty { "shell" }, it.command.ifEmpty { null }), it.tab, Origin.Restored) != null }
    }

    /** Whether the agent says that [tab]'s session is a shell at its prompt, with nothing else in it; false when it can't say, or not in time. */
    suspend fun idle(tab: Tab): Boolean {
        val id = tab.agentId
        if (id.isEmpty() || !kept) return false
        return withTimeoutOrNull(idleAnswerMs) {
            runSuspendCatching { liveSessions().any { it.tab == id && it.idle } }.onFailure { Log.w(TAG, "idle: ${it.message}") }.getOrDefault(false)
        } ?: false
    }

    private class Live(val tab: String, val profile: String, val command: String, val idle: Boolean)

    /** The agent's live sessions, in its order; an entry that isn't one, or is out of bounds, is left out. */
    private suspend fun liveSessions(): List<Live> {
        val a = control.call(JSONObject().put("type", Wire.TYPE_SESSIONS)).optJSONArray("sessions") ?: return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            val s = a.optJSONObject(i) ?: return@mapNotNull null
            val live = Live(s.optString("tab"), s.optString("profile"), s.optString("command"), s.optBoolean("idle"))
            live.takeIf { it.tab.isNotEmpty() && it.tab.length <= MAX_TAB_ID_CHARS && it.profile.length <= MAX_PROFILE_CHARS && it.command.length <= MAX_COMMAND_CHARS }
        }
    }

    internal companion object {
        const val TAG = "GuestSessions"

        /** The person waits for this one, and a page swiped away comes back by itself after `PageHolder`'s `REFUSED_MS`. */
        const val IDLE_ANSWER_MS = 700L

        /** The longest session id, profile and command a sessions answer may give: anything longer is no session. */
        const val MAX_TAB_ID_CHARS = 128
        const val MAX_PROFILE_CHARS = 256
        const val MAX_COMMAND_CHARS = 16 * 1024
    }
}

/**
 * The closes of sessions no stream carries: each is owed to its guest's agent, and never sent to another's, until that
 * agent took it or has no such session. Any thread.
 */
private class OwedCloses(private val appVersion: String) {
    private class Close(val tab: String, val read: Long)

    private val byGuest = HashMap<String, MutableList<Close>>()

    /** Owes [guest] the close of [tab] and tries to deliver it over [dialer], off the caller's thread. */
    fun close(guest: String, dialer: AgentDialer, tab: String, read: Long) {
        val close = Close(tab, read)
        synchronized(byGuest) { byGuest.getOrPut(guest) { mutableListOf() } += close }
        Thread({ send(guest, dialer, close) }, "pty-close").apply { isDaemon = true }.start()
    }

    /** Tries each close owed to [guest] once; one that isn't known delivered, as on a cancellation, stays owed. */
    suspend fun deliver(guest: String, dialer: AgentDialer) {
        for (close in synchronized(byGuest) { byGuest[guest].orEmpty().toList() }) withContext(Dispatchers.IO) { send(guest, dialer, close) }
    }

    private fun send(guest: String, dialer: AgentDialer, close: Close) {
        if (PtyBackend.closeKept(dialer, appVersion, close.tab, close.read)) synchronized(byGuest) { byGuest[guest]?.remove(close) }
    }

    fun of(guest: String): List<String> = synchronized(byGuest) { byGuest[guest].orEmpty().map { it.tab } }

    fun forget(guest: String) {
        synchronized(byGuest) { byGuest.remove(guest) }
    }
}
