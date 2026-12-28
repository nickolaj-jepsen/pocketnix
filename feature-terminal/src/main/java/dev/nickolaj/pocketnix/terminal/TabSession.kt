package dev.nickolaj.pocketnix.terminal

import dev.nickolaj.pocketnix.agent.AgentDialer

/**
 * A terminal tab's session in the guest, for the tab's whole life: the streams that carry it, one after another, and what
 * the agent holds of it between them.
 */
class TabSession internal constructor(
    /** The id of the guest it runs in. */
    val guest: String,
    private val profile: String,
    private val command: String?,
    private val appVersion: String,
    /** The agent of the session's guest, null while it can't be reached. */
    private val dialer: () -> AgentDialer?,
    /** Ends a session the agent holds without a stream, over the dialer given: its id, and the bytes read of it. */
    private val endHeld: (AgentDialer, String, Long) -> Unit,
    /** A session the agent already runs, for the tab to show from its kept output's start; null to start one. */
    existing: String? = null,
    /** Told when [agentId] is known; on the stream's thread. */
    private val onId: () -> Unit = {},
    /** What the person calls the guest; from any thread. */
    val hostName: () -> String = { SOME_HOST }
) {
    private class Held(
        val tab: String,
        val read: Long,
        /** The tab's model has the line that says its stream was lost. */
        val told: Boolean
    )

    // Streams end on their own threads; the rest comes from the main thread.
    private val lock = Any()
    private var stream: PtyBackend? = null
    private var streamDialer: AgentDialer? = null
    private var held: Held? = existing?.let { Held(it, 0, told = false) }
    private var lastId = existing.orEmpty()
    private var closed = false
    private var cut = false
    private var stopped = false
    private var end: PtyEnd? = null

    /** The agent's id for the session (`POCKETNIX_TAB`), "" until it answers and once it no longer has the session. */
    val agentId: String get() = synchronized(lock) { stream?.agentTab ?: lastId }

    /** Whether its tab was closed, and not only taken off the screen. */
    internal val closedForGood: Boolean get() = synchronized(lock) { closed }

    /** Whether no stream carries the session and the agent may still hold it, so the next [attach] continues it. */
    val canContinue: Boolean get() = synchronized(lock) { held != null && !closed }

    /** Whether the agent may still run it: it [canContinue], and no stop of the guest took it along. */
    val mayRun: Boolean get() = synchronized(lock) { held != null && !closed && !stopped }

    /** The guest stopped and took its sessions along, as far as anyone can tell: an agent that lists this one says otherwise. */
    internal fun guestStopped() = synchronized(lock) { stopped = true }

    /** What ended it, in a few words, once it's over. */
    val endedBy: String get() = synchronized(lock) { if (stopped && held != null) "${hostName()} stopped" else end?.brief ?: PtyEnd.ENDED }

    /** Whether it's over though neither its program ended nor the person closed it: the agent lost it, can't keep one, or never started it. */
    val cutOff: Boolean get() = synchronized(lock) { cut }

    /**
     * The next stream, for the tab's [model], if it has one yet, to run on: the held session's, from the bytes read of it,
     * else a new session's. Null while the agent can't be reached.
     */
    internal fun attach(model: TerminalModel? = null): TerminalBackend? = attach(anew = false, model)

    private fun attach(anew: Boolean, model: TerminalModel?): TerminalBackend? {
        val dialer = dialer() ?: return null
        return synchronized(lock) {
            val from = held.takeUnless { anew }
            held = null
            cut = false
            stopped = false
            streamDialer = dialer
            // A full-screen program draws its own screen anew.
            val again = CONNECTED_AGAIN.takeIf { from?.told == true && model?.alternateScreen == false }
            PtyBackend(dialer, profile, appVersion, command, from?.tab, from?.read ?: 0, again, onId, hostName, ::ended).also { stream = it }
        }
    }

    /** After a session that's over, a new one's stream, whose output the tab's [model] shows below what that left. Null as [attach]. */
    internal fun attachBelow(model: TerminalModel): TerminalBackend? {
        val next = attach(anew = true, model) ?: return null
        val below = TerminalBackend.below(model)
        return object : TerminalBackend by next {
            override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
                sink.onReplay(below, 0, below.size)
                next.start(columns, rows, cellWidthPixels, cellHeightPixels, sink)
            }
        }
    }

    private fun ended(end: PtyEnd) {
        val left = synchronized(lock) {
            val s = stream ?: return
            stream = null
            lastId = if (end == PtyEnd.Gone) "" else s.agentTab
            held = if (end.kept) Held(s.agentTab, s.received, told = true) else null
            this.end = end
            cut = !end.kept && end !is PtyEnd.Exited && end !is PtyEnd.HungUp
            if (closed) takeHeld() else null
        }
        left?.invoke()
    }

    /** The agent is known not to have the held session: what the tab's model runs on to say so. */
    internal fun gone(): TerminalBackend = synchronized(lock) {
        held = null
        lastId = ""
        cut = true
        end = PtyEnd.Gone
        object : TerminalBackend {
            override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) = sink.onExit(null, PtyEnd.Gone.text(hostName()))
            override fun write(data: ByteArray, offset: Int, count: Int) = Unit
            override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
            override fun close() = Unit
        }
    }

    /** The tab is closed, after its model's [TerminalModel.finish]: a session the agent holds, or that an attach under way leaves held, ends too. */
    fun closeForGood() {
        synchronized(lock) {
            closed = true
            takeHeld()
        }?.invoke()
    }

    // To run outside the lock.
    private fun takeHeld(): (() -> Unit)? {
        val h = held ?: return null
        val d = streamDialer ?: return null
        held = null
        return { endHeld(d, h.tab, h.read) }
    }

    companion object {
        /** A guest's name where it isn't known. */
        const val SOME_HOST = "the host"

        /** Follows the line of a lost stream ([PtyEnd.text]) once the session goes on. */
        private const val CONNECTED_AGAIN = "\r\n[Connected again]\r\n"
    }
}
