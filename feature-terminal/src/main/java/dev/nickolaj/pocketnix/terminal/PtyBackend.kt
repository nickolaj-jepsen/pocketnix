package dev.nickolaj.pocketnix.terminal

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.agent.open
import dev.nickolaj.pocketnix.agent.serves
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A terminal tab: one PTY stream to the agent, running [profile] (null for the default), or [command] in its login shell.
 * With [reattach] it is instead the agent's session of that id, kept through a lost link, whose output it gets from
 * [offset] on; a session the agent no longer has, or an agent that answers with another, ends it with [SESSION_GONE].
 */
class PtyBackend(
    private val dialer: AgentDialer,
    private val profile: String?,
    private val appVersion: String,
    private val command: String? = null,
    private val reattach: String? = null,
    private val offset: Long = 0,
    /** Told the id of a kept session, and the bytes read of it, whose close the agent couldn't be reached to take: for a later [closeKept]. */
    private val undelivered: (String, Long) -> Unit = { _, _ -> }
) : TerminalBackend {
    @Volatile private var stream: AgentStream? = null
    private val connected = CountDownLatch(1)
    private val closed = AtomicBoolean(false)
    private val exited = AtomicBoolean(false)
    private val dropped = AtomicBoolean(false)

    // Resizes and the close come from the main thread, which mustn't block on the socket.
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "pty-resize").apply { isDaemon = true } }
    private lateinit var sink: TerminalBackend.Sink

    /** The agent's id for the session (`POCKETNIX_TAB` in its environment): [reattach], or "" until its Hello arrives. */
    @Volatile var agentTab = reattach ?: ""
        private set

    /**
     * The session's output offset this stream has reached: what a reattach names to get only what follows. A reattach
     * starts at its [offset], so a dial that fails leaves the next one asking for the same.
     */
    @Volatile var received = if (reattach != null) offset else 0L
        private set

    /** Whether the agent keeps the session through a lost link: it serves [Wire.TERMINAL_REATTACH_VERSION]. */
    @Volatile private var reattachable = false

    /**
     * The stream ended as a lost link, or a reattach couldn't be made, and the agent keeps the session [agentTab] for a
     * reattach; set before [TerminalBackend.Sink.onExit].
     */
    @Volatile var resumable = false
        private set

    private val keptEnded = AtomicBoolean(false)

    // A refusal that a later attempt won't change.
    private var refusedForGood = false

    override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
        this.sink = sink
        Thread({ run(columns, rows) }, "pty-reader").apply { isDaemon = true }.start()
    }

    private fun run(columns: Int, rows: Int) {
        var status: Int? = null
        var reason: String? = null
        try {
            val (s, hello) = dialer.open(
                Protocol.hello(Wire.STREAM_PTY, appVersion) {
                    profile?.let { put("profile", it) }
                    command?.let { put("command", it) }
                    reattach?.let { put("tab", it).put("offset", offset) }
                    put("rows", rows)
                    put("cols", columns)
                }
            )
            reattachable = Protocol.features(hello).serves(Wire.FEATURE_TERMINAL, Wire.TERMINAL_REATTACH_VERSION)
            val tab = hello.optString("tab")
            if (reattach != null && tab != reattach) {
                // An agent that doesn't reattach started a new session instead: end it, as no tab shows it.
                runCatching { s.use { if (reattachable) Frames.write(s.output, Frames.CLOSE, ByteArray(0)) } }
                reason = SESSION_GONE
                return
            }
            stream = s
            agentTab = tab
            received = hello.optLong("offset")
            // Sent again, so the terminal mustn't answer it; an agent that doesn't say where it ends sends none as such.
            var replay = (hello.optLong("end", received) - received).coerceAtLeast(0)
            // The agent's ring dropped bytes, or this tab shows none of the session yet: the replay doesn't join what the
            // model holds. A replay can start inside an escape sequence, which the model then reads as text: a known limit.
            var joining = reattach == null || received == offset
            if (!joining) sink.onGap()
            connected.countDown()
            // Closed while dialing: close()'s task, waiting for the stream, hangs it up.
            if (closed.get()) return
            if (dropped.get()) {
                runCatching { s.close() }
                reason = CONNECTION_LOST
                return
            }
            while (true) {
                val f = Frames.read(s.input) ?: break
                when (f.type) {
                    Frames.DATA -> {
                        val size = f.payload.size
                        received += size
                        var from = 0
                        if (!joining) {
                            // Not inside a character: its first bytes went with the gap.
                            while (from < size && f.payload[from].toInt() and 0xc0 == 0x80) from++
                            joining = from < size
                        }
                        val live = maxOf(from, minOf(replay, size.toLong()).toInt())
                        replay -= minOf(replay, size.toLong())
                        if (from < live && !sink.onReplay(f.payload, from, live - from)) break
                        if (live < size && !sink.onOutput(f.payload, live, size - live)) break
                    }

                    Frames.EXIT -> {
                        status = Frames.exitStatus(f.payload)
                        break
                    }
                }
            }
            if (status == null && !closed.get()) reason = CONNECTION_LOST
        } catch (e: AgentException) {
            refusedForGood = reattach != null && e.code == Wire.CODE_INVALID
            reason = if (reattach != null && e.code == Wire.CODE_NOT_FOUND) SESSION_GONE else "The agent refused the session: ${e.message}"
        } catch (e: IOException) {
            if (!closed.get()) {
                Log.w(TAG, "pty stream failed", e)
                reason = if (stream == null) "Couldn't reach the agent: ${e.message}" else CONNECTION_LOST
            }
        } catch (e: Exception) {
            // A garbled Hello (JSONException), an engine error: end the tab, not the app.
            reason = "Session failed: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            connected.countDown()
            if (closed.compareAndSet(false, true)) {
                sender.shutdown()
                stream?.let { runCatching { it.close() } }
            }
            resumable = when {
                reason == CONNECTION_LOST -> reattachable && agentTab.isNotEmpty()

                // The dial failed, which leaves the session as it was.
                reattach != null && stream == null -> reason != null && reason != SESSION_GONE && !refusedForGood

                else -> false
            }
            if (exited.compareAndSet(false, true)) sink.onExit(status, reason)
        }
    }

    override fun write(data: ByteArray, offset: Int, count: Int) {
        connected.await()
        val s = stream ?: throw IOException("not connected")
        val frame = Frames.encode(Frames.DATA, data, offset, count)
        synchronized(s) {
            s.output.write(frame)
            s.output.flush()
        }
    }

    override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        if (closed.get()) return
        // A close racing this can shut the executor down first; the resize no longer matters then.
        runCatching {
            sender.execute {
                connected.await()
                val s = stream ?: return@execute
                runCatching {
                    // A winsize's pixels are the whole terminal's, not a cell's.
                    synchronized(s) { Frames.write(s.output, Frames.RESIZE, Frames.resize(rows, columns, columns * cellWidthPixels, rows * cellHeightPixels)) }
                }
            }
        }
    }

    /** Hangs the session up: an agent that keeps sessions through a lost link is told so before the stream ends. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sender.execute {
            connected.await()
            val s = stream ?: run {
                // Closed while a reattach dialed, and the dial failed: the session may be kept still.
                if (reattach != null && keptEnded.compareAndSet(false, true)) endKept(reattach)
                return@execute
            }
            if (reattachable) runCatching { synchronized(s) { Frames.write(s.output, Frames.CLOSE, ByteArray(0)) } }
            runCatching { s.close() }
        }
        sender.shutdown()
    }

    /** The tab is gone: a session the agent kept for it ([resumable]) is told to close, best effort. */
    override fun discard() {
        if (resumable && keptEnded.compareAndSet(false, true)) endKept(agentTab)
    }

    /** Sends session [tab] [Frames.CLOSE] as [closeKept] does, off the caller's thread; an agent that can't be reached is told to [undelivered]. */
    private fun endKept(tab: String) {
        resumable = false
        Thread({ if (!closeKept(dialer, appVersion, tab, received)) undelivered(tab, received) }, "pty-close").apply { isDaemon = true }.start()
    }

    /** The guest's streams end, which the session tells as a lost link, not a program's exit; the agent may keep the session ([resumable]). */
    override fun disconnect() {
        // Before reading the stream: a dial under way sees this once it has one.
        dropped.set(true)
        stream?.let { runCatching { it.close() } }
    }

    companion object {
        internal const val TAG = "PtyBackend"
        const val CONNECTION_LOST = "Connection to the guest lost"
        const val SESSION_GONE = "The guest no longer has this session"

        /** How long [closeKept] waits for the agent to end its stream. */
        const val KEPT_CLOSE_MS = 5_000L

        /**
         * Reattaches session [tab] only to send it [Frames.CLOSE], after [offset] bytes read; blocks for at most about
         * [limitMs] past the dial. False when the agent couldn't be reached or refused for a reason that may pass, true
         * when nothing is left to deliver: it took the close, has no such session, or can't keep sessions; a stream it
         * answers with another session is ended.
         */
        fun closeKept(dialer: AgentDialer, appVersion: String, tab: String, offset: Long, limitMs: Long = KEPT_CLOSE_MS): Boolean = try {
            val (s, hello) = dialer.open(Protocol.hello(Wire.STREAM_PTY, appVersion) { put("tab", tab).put("offset", offset) })
            val keeps = Protocol.features(hello).serves(Wire.FEATURE_TERMINAL, Wire.TERMINAL_REATTACH_VERSION)
            // A stream the agent doesn't end must not hold the caller.
            val limit = Thread {
                try {
                    Thread.sleep(limitMs)
                    runCatching { s.close() }
                } catch (_: InterruptedException) {
                    // The close was taken in time.
                }
            }.apply { isDaemon = true }
            limit.start()
            try {
                s.use {
                    // An agent that can't keep sessions has none to close; a session it answers with instead was started
                    // for this stream, and no tab shows it.
                    if (keeps) Frames.write(s.output, Frames.CLOSE, ByteArray(0))
                    if (keeps && hello.optString("tab") == tab) {
                        // Until the agent ends the stream: one closed sooner can fail the replay ahead of the close, which
                        // would leave the session detached. Its end, or the limit's close of it, is no failure.
                        runCatching { while (Frames.read(s.input) != null) Unit }
                    }
                }
            } finally {
                limit.interrupt()
            }
            true
        } catch (e: AgentException) {
            e.code == Wire.CODE_NOT_FOUND || e.code == Wire.CODE_INVALID
        } catch (_: IOException) {
            false
        }
    }
}
