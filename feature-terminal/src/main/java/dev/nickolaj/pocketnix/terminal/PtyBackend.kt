package dev.nickolaj.pocketnix.terminal

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.agent.open
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** A terminal tab: one PTY stream to the agent, running [profile] (null for the default), or [command] in its login shell. */
class PtyBackend(
    private val dialer: AgentDialer,
    private val profile: String?,
    private val appVersion: String,
    private val command: String? = null
) : TerminalBackend {
    @Volatile private var stream: AgentStream? = null
    private val connected = CountDownLatch(1)
    private val closed = AtomicBoolean(false)
    private val exited = AtomicBoolean(false)
    private val dropped = AtomicBoolean(false)

    // Resizes come from the main thread, which mustn't block on the socket.
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "pty-resize").apply { isDaemon = true } }
    private lateinit var sink: TerminalBackend.Sink

    /** The agent's id for the session (`POCKETNIX_TAB` in its environment), "" until its Hello arrives. */
    @Volatile var agentTab = ""
        private set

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
                    put("rows", rows)
                    put("cols", columns)
                }
            )
            stream = s
            agentTab = hello.optString("tab")
            connected.countDown()
            // Closed while dialing: close() found no stream to close.
            if (closed.get()) {
                runCatching { s.close() }
                return
            }
            if (dropped.get()) {
                runCatching { s.close() }
                reason = CONNECTION_LOST
                return
            }
            while (true) {
                val f = Frames.read(s.input) ?: break
                when (f.type) {
                    Frames.DATA -> if (!sink.onOutput(f.payload, 0, f.payload.size)) break

                    Frames.EXIT -> {
                        status = Frames.exitStatus(f.payload)
                        break
                    }
                }
            }
            if (status == null && !closed.get()) reason = CONNECTION_LOST
        } catch (e: AgentException) {
            reason = "The agent refused the session: ${e.message}"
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
            close()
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

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sender.shutdown()
        stream?.let { runCatching { it.close() } }
    }

    /** The guest's streams end, which the session tells as a lost link, not a program's exit. */
    override fun disconnect() {
        // Before reading the stream: a dial under way sees this once it has one.
        dropped.set(true)
        stream?.let { runCatching { it.close() } }
    }

    private companion object {
        const val TAG = "PtyBackend"
        const val CONNECTION_LOST = "Connection to the guest lost"
    }
}
