package dev.nickolaj.pocketnix.gui

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.agent.open
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The one GUI stream: dials it, says hello, and hands the compositor's
 * messages to [listener] on its own thread, reconnecting with backoff until
 * [stop]. The agent restarting or the compositor closing over an error only
 * costs a reconnect, whose replay restores everything. The compositor answers
 * the stream's Hello itself, so a compositor that is down
 * ([Wire.CODE_UNAVAILABLE]) leaves the link unconnected, [Listener.connected]
 * uncalled, and retrying. One that never answers holds the dial, with no
 * timeout, until it recovers or dies: unconnected either way.
 */
class GuiLink(
    private val appVersion: String,
    private val listener: Listener
) {
    /** Called on the link's thread, in order. */
    interface Listener {
        /** The compositor said hello; messages follow, starting with its replay. */
        fun connected(hello: GuiMessage.Hello)

        fun message(msg: GuiMessage)

        /** The connection [connected] announced ended: null when [stop] ended it. */
        fun disconnected(error: Throwable?)

        /** The agent has the GUI off ([Wire.CODE_DISABLED]): the link stopped until the next [start]. */
        fun disabled(reason: AgentException) {}
    }

    @Volatile private var thread: Thread? = null

    @Volatile private var stream: AgentStream? = null

    @Volatile private var writer: FrameWriter? = null

    val connected: Boolean get() = writer != null

    /**
     * (Re)starts the link; [hashes] asks the compositor for content hashes,
     * [guestRam] offers it this guest's RAM as the app maps it, and
     * [videoSurfaces] VIDEO commits for that many surfaces at once (0: none).
     */
    fun start(dialer: AgentDialer, hashes: Boolean = false, guestRam: Boolean = false, videoSurfaces: Int = 0) {
        stop()
        val t = Thread({ run(dialer, hashes, guestRam, videoSurfaces) }, "gui-link").apply { isDaemon = true }
        thread = t
        t.start()
    }

    /** Stops the link; returns at once, the thread ends on its own. */
    fun stop() {
        val t = thread ?: return
        thread = null
        t.interrupt()
        stream?.let { runCatching { it.close() } }
    }

    /** Queues one frame for the compositor; dropped while not connected. */
    fun send(frame: ByteArray) {
        val w = writer ?: return
        // Pointer, key and touch frames start with their window.
        if (frame.size >= 9 && frame[0] >= GuiWire.POINTER_MOTION && frame[0] <= GuiWire.TOUCH_FRAME) {
            GuiStats.input(ByteBuffer.wrap(frame, 5, 4).int)
        }
        w.send(frame)
    }

    private fun run(dialer: AgentDialer, hashes: Boolean, guestRam: Boolean, videoSurfaces: Int) {
        val me = Thread.currentThread()
        var backoff = MIN_BACKOFF_MS
        var downLogged = false
        // Set from the dial on: [stop] must wake a thread still waiting for the compositor's Hello.
        val dialing = AgentDialer {
            dialer.dial().also {
                stream = it
                if (thread !== me) it.close()
            }
        }
        while (thread === me) {
            var s: AgentStream? = null
            var w: FrameWriter? = null
            var announced = false
            var error: Throwable? = null
            try {
                s = dialing.open(Protocol.hello(Wire.STREAM_GUI, appVersion)).first
                stream = s
                if (thread !== me) break
                w = FrameWriter(s, "gui-writer")
                w.send(Gui.hello(appVersion, hashes, guestRam, videoSurfaces))
                val reader = GuiReader(s.input, video = videoSurfaces > 0)
                val hello = when (val first = reader.next() ?: throw EOFException("the compositor closed before its hello")) {
                    is GuiMessage.Hello -> first
                    is GuiMessage.Error -> throw IOException("the compositor refused: ${first.message}")
                    else -> throw GuiProtocolException("expected hello, got $first")
                }
                if (hello.version !in GuiWire.MIN_VERSION..GuiWire.VERSION) {
                    throw GuiProtocolException("the compositor chose GUI protocol ${hello.version}; the app speaks ${GuiWire.MIN_VERSION}–${GuiWire.VERSION}")
                }
                writer = w
                announced = true
                backoff = MIN_BACKOFF_MS
                downLogged = false
                Log.i(TAG, "connected to ${hello.compositor} (instance ${hello.instance})")
                listener.connected(hello)
                while (true) {
                    val msg = reader.next() ?: break
                    // Stopped: what's still arriving is no one's.
                    if (thread !== me) break
                    if (!guestRam) refusePages(msg)
                    listener.message(msg)
                }
            } catch (e: AgentException) {
                error = e
                // Another config may turn it on, and with it comes another start.
                if (e.code == Wire.CODE_DISABLED) {
                    Log.i(TAG, "the agent has the GUI off: ${e.message}")
                    if (thread === me) runCatching { listener.disabled(e) }.onFailure { Log.w(TAG, "disabled handler failed", it) }
                    break
                }
                if (e.code == Wire.CODE_UNAVAILABLE && !downLogged) {
                    downLogged = true
                    Log.i(TAG, "the compositor is down: ${e.message}")
                }
            } catch (e: GuiProtocolException) {
                error = e
                Log.w(TAG, "protocol error: ${e.message}")
            } catch (e: IOException) {
                // The agent or compositor isn't up yet, or went away.
                error = e
                if (announced) Log.i(TAG, "connection lost: ${e.message}")
            } catch (e: Exception) {
                error = e
                Log.w(TAG, "link failed", e)
            } catch (e: OutOfMemoryError) {
                // A big commit on a small heap: uncaught, it would end this thread and nothing would reconnect.
                error = e
                Log.w(TAG, "link ran out of memory", e)
            } finally {
                // Once stopped, another start's connection may be up by now.
                if (writer === w) writer = null
                w?.close()
                s?.let { runCatching { it.close() } }
                if (stream === s) stream = null
                if (announced) {
                    runCatching { listener.disconnected(if (thread === me) error ?: EOFException("the compositor closed") else null) }
                        .onFailure { Log.w(TAG, "disconnected handler failed", it) }
                }
            }
            try {
                Thread.sleep(backoff)
            } catch (_: InterruptedException) {
                break
            }
            backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    /**
     * Throws for a PAGES commit on a connection not offered guest RAM: page
     * addresses are absolute, so they'd read a local VM running behind a remote.
     */
    private fun refusePages(msg: GuiMessage) {
        if (msg is GuiMessage.Group && msg.commits.any { it.encoding == GuiWire.ENCODING_PAGES }) {
            throw GuiProtocolException("a PAGES commit on a link not offered guest RAM")
        }
    }

    private companion object {
        const val TAG = "GuiLink"
        const val MIN_BACKOFF_MS = 250L
        const val MAX_BACKOFF_MS = 5_000L
    }
}

/** Writes queued frames on its own thread: input comes from the main thread, which mustn't touch a socket. */
internal class FrameWriter(private val s: AgentStream, name: String) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val thread = Thread({ loop() }, name).apply { isDaemon = true }

    init {
        thread.start()
    }

    fun send(frame: ByteArray) {
        queue.add(frame)
    }

    fun close() {
        queue.add(CLOSE)
    }

    private fun loop() {
        try {
            while (true) {
                var f = queue.take()
                if (f === CLOSE) return
                // Batch what's queued into one flush.
                while (f !== CLOSE) {
                    s.output.write(f)
                    f = queue.poll() ?: break
                }
                s.output.flush()
                if (f === CLOSE) return
            }
        } catch (e: IOException) {
            // The reader sees the same connection end, after what the other side sent before it did.
            awaitClose()
            runCatching { s.close() }
        }
    }

    /** Returns once the link has [close]d this, or after [DRAIN_MS]: a reader whose side never ends would hold up the redial. */
    private fun awaitClose() {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_MS)
        while (true) {
            val f = queue.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return
            if (f === CLOSE) return
        }
    }

    private companion object {
        val CLOSE = ByteArray(0)
        const val DRAIN_MS = 2_000L
    }
}
