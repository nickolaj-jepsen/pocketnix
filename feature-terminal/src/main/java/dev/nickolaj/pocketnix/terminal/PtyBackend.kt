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
 * One PTY stream to the agent, from attach to end, running [profile] (null for the default), or [command] in its login shell.
 * With [reattach] it is instead the agent's session of that id, kept through a lost link, whose output it gets from
 * [offset] on; a session the agent no longer has, or an agent that answers with another, ends it as [PtyEnd.Gone].
 */
class PtyBackend(
    private val dialer: AgentDialer,
    private val profile: String?,
    private val appVersion: String,
    private val command: String? = null,
    private val reattach: String? = null,
    private val offset: Long = 0,
    /** Shown once the [reattach] worked, before what the session wrote meanwhile; null for nothing. */
    private val again: String? = null,
    /** Told once [agentTab] holds the id of a session the agent started for this stream; on the stream's thread. */
    private val onId: () -> Unit = {},
    /** What [PtyEnd.text] calls the agent's host; on the stream's thread. */
    private val hostName: () -> String = { TabSession.SOME_HOST },
    /** Told how the stream ended, before [TerminalBackend.Sink.onExit]; on the stream's thread. */
    private val onEnd: (PtyEnd) -> Unit = {}
) : TerminalBackend {
    @Volatile private var stream: AgentStream? = null
    private val connected = CountDownLatch(1)

    // The agent has a reattach's size set, and takes frames, once its replay is out.
    private val replayed = CountDownLatch(1)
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

    override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
        this.sink = sink
        Thread({ run(columns, rows) }, "pty-reader").apply { isDaemon = true }.start()
        if (reattach == null) return
        // The Hello named another size, so this one has a program draw its screen or prompt anew: most do for a size they
        // didn't have. Not at once, as of two changes that come together it sees only the last.
        runCatching {
            sender.execute {
                replayed.await()
                Thread.sleep(SIZES_APART_MS)
            }
        }
        resize(columns, rows, cellWidthPixels, cellHeightPixels)
    }

    private fun run(columns: Int, rows: Int) {
        var end: PtyEnd = PtyEnd.HungUp(kept = false)
        try {
            end = attach(columns, rows)
        } catch (e: AgentException) {
            end = if (reattach != null && e.code == Wire.CODE_NOT_FOUND) PtyEnd.Gone else PtyEnd.Refused(e.message, kept = reattach != null && e.code != Wire.CODE_INVALID)
        } catch (e: IOException) {
            end = when {
                closed.get() -> PtyEnd.HungUp(kept = undialed())
                stream == null -> PtyEnd.Unreachable(e.message, kept = undialed())
                else -> lost()
            }
            if (end !is PtyEnd.HungUp) Log.w(TAG, "pty stream failed", e)
        } catch (e: Exception) {
            // A garbled Hello (JSONException), an engine error: end the tab, not the app.
            end = PtyEnd.Failed(e.message ?: e.javaClass.simpleName, kept = undialed())
        } finally {
            connected.countDown()
            replayed.countDown()
            if (closed.compareAndSet(false, true)) {
                sender.shutdown()
                stream?.let { runCatching { it.close() } }
            }
            if (exited.compareAndSet(false, true)) {
                onEnd(end)
                sink.onExit((end as? PtyEnd.Exited)?.status, end.text(hostName()))
            }
        }
    }

    // A reattach that never got its stream leaves the session as it was.
    private fun undialed() = reattach != null && stream == null

    private fun lost() = PtyEnd.Lost(kept = reattachable && agentTab.isNotEmpty())

    /** Dials, then delivers the session's output until the stream ends. */
    private fun attach(columns: Int, rows: Int): PtyEnd {
        val (s, hello) = dialer.open(
            Protocol.hello(Wire.STREAM_PTY, appVersion) {
                profile?.let { put("profile", it) }
                command?.let { put("command", it) }
                reattach?.let { put("tab", it).put("offset", offset) }
                put("rows", if (reattach == null) rows else (rows - 1).coerceAtLeast(1))
                put("cols", columns)
            }
        )
        reattachable = Protocol.features(hello).serves(Wire.FEATURE_TERMINAL, Wire.TERMINAL_REATTACH_VERSION)
        val tab = hello.optString("tab")
        if (reattach != null && tab != reattach) {
            // An agent that doesn't reattach started a new session instead: end it, as no tab shows it.
            runCatching { s.use { if (reattachable) Frames.write(s.output, Frames.CLOSE, ByteArray(0)) } }
            return PtyEnd.Gone
        }
        stream = s
        agentTab = tab
        if (reattach == null) onId()
        received = hello.optLong("offset")
        // Sent again, so the terminal mustn't answer it; an agent that doesn't say where it ends sends none as such.
        var replay = (hello.optLong("end", received) - received).coerceAtLeast(0)
        // The agent's ring dropped bytes, or this tab shows none of the session yet: the replay doesn't join what the
        // model holds. A replay can start inside an escape sequence, which the model then reads as text: a known limit.
        var joining = reattach == null || received == offset
        if (joining) again?.toByteArray()?.let { sink.onReplay(it, 0, it.size) } else sink.onGap()
        connected.countDown()
        // Closed while dialing: close()'s task, waiting for the stream, hangs it up.
        if (closed.get()) return PtyEnd.HungUp(kept = false)
        if (dropped.get()) {
            runCatching { s.close() }
            return lost()
        }
        while (true) {
            if (replay == 0L) replayed.countDown()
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

                Frames.EXIT -> return PtyEnd.Exited(Frames.exitStatus(f.payload))
            }
        }
        return if (closed.get()) PtyEnd.HungUp(kept = false) else lost()
    }

    override fun write(data: ByteArray, offset: Int, count: Int) {
        connected.await()
        val s = stream ?: throw IOException("not connected")
        for (from in offset until offset + count step Frames.MAX_PAYLOAD) {
            val frame = Frames.encode(Frames.DATA, data, from, minOf(Frames.MAX_PAYLOAD, offset + count - from))
            synchronized(s) {
                s.output.write(frame)
                s.output.flush()
            }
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
        replayed.countDown()
        sender.execute {
            connected.await()
            val s = stream ?: return@execute
            if (reattachable) runCatching { synchronized(s) { Frames.write(s.output, Frames.CLOSE, ByteArray(0)) } }
            runCatching { s.close() }
        }
        sender.shutdown()
    }

    /** The guest's streams end, which the session tells as a lost link, not a program's exit; the agent may keep the session ([PtyEnd.kept]). */
    override fun disconnect() {
        // Before reading the stream: a dial under way sees this once it has one.
        dropped.set(true)
        stream?.let { runCatching { it.close() } }
    }

    companion object {
        internal const val TAG = "PtyBackend"

        /** For how long a reattached session keeps the size its Hello named. */
        private const val SIZES_APART_MS = 100L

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
