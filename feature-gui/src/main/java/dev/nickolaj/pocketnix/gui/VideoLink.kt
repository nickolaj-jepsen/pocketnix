package dev.nickolaj.pocketnix.gui

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.open
import java.io.IOException
import org.json.JSONObject

/**
 * The one video stream: dials it, and hands the bridge's messages to
 * [listener] on its own thread, redialing with backoff until [stop], a
 * refusal or a [close]. A stream that ends with no message leaves the desktop
 * running, so a redial comes back to it with a keyframe.
 */
internal class VideoLink(private val listener: Listener) {
    /** Called on the link's thread, in order. */
    interface Listener {
        /** The bridge answered; units follow. */
        fun connected(answer: VideoAnswer)

        fun message(msg: VideoMessage)

        /** The connection [connected] announced ended: null when [stop] or [close] ended it. */
        fun disconnected(error: Throwable?)

        /** The agent or the bridge refused the stream; the link stopped until the next [start]. */
        fun refused(reason: AgentException)

        /** The stream that carried [close] ended, or none could be opened; the link stopped until the next [start]. */
        fun closed()
    }

    @Volatile private var thread: Thread? = null

    @Volatile private var stream: AgentStream? = null

    @Volatile private var writer: FrameWriter? = null

    @Volatile private var closing = false

    /** A stream has been answered and is up. */
    val connected: Boolean get() = writer != null

    /** The link is dialing, connected or waiting to redial. */
    val running: Boolean get() = thread != null

    /** (Re)starts the link; [hello] makes each dial's Hello. */
    fun start(dialer: AgentDialer, hello: () -> JSONObject) {
        stop()
        closing = false
        val t = Thread({ run(dialer, hello) }, "video-link").apply { isDaemon = true }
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

    /** Queues one frame for the bridge; dropped while not connected. */
    fun send(frame: ByteArray) {
        writer?.send(frame)
    }

    /** Sends `close` on the stream that's up, or on the next one a running link opens; then the link ends with the stream. */
    fun close() {
        closing = true
        writer?.send(Video.close())
        // A link waiting to redial redials now.
        thread?.interrupt()
    }

    private fun run(dialer: AgentDialer, hello: () -> JSONObject) {
        val me = Thread.currentThread()
        var backoff = MIN_BACKOFF_MS
        // Set from the dial on: [stop] must wake a thread still waiting for the answer.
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
            var ended = false
            try {
                val (opened, reply) = dialing.open(hello())
                s = opened
                stream = opened
                if (thread !== me) break
                val answer = VideoAnswer.parse(reply)
                w = FrameWriter(opened, "video-writer")
                writer = w
                if (closing) w.send(Video.close())
                announced = true
                backoff = MIN_BACKOFF_MS
                Log.i(TAG, "connected: ${answer.width}x${answer.height} at ${answer.scale} (instance ${answer.instance})")
                listener.connected(answer)
                val reader = VideoReader(opened.input, answer.width, answer.height)
                while (true) {
                    val msg = reader.next() ?: break
                    // Stopped: what's still arriving is no one's.
                    if (thread !== me) break
                    listener.message(msg)
                }
                ended = closing
            } catch (e: AgentException) {
                error = e
                Log.i(TAG, "refused: ${e.code} ${e.message}")
                if (thread === me && !closing) {
                    thread = null
                    runCatching { listener.refused(e) }.onFailure { Log.w(TAG, "refusal handler failed", it) }
                    return
                }
                ended = closing
            } catch (e: IOException) {
                // The agent or bridge isn't up yet, or went away, or the stream broke its rules.
                error = e
                if (announced) Log.i(TAG, "connection lost: ${e.message}")
                ended = closing && announced
            } catch (e: Exception) {
                error = e
                Log.w(TAG, "link failed", e)
            } catch (e: OutOfMemoryError) {
                // A big unit on a small heap: uncaught, it would end this thread and nothing would redial.
                error = e
                Log.w(TAG, "link ran out of memory", e)
            } finally {
                // Once stopped, another start's stream may be up by now.
                if (writer === w) writer = null
                w?.close()
                s?.let { runCatching { it.close() } }
                if (stream === s) stream = null
                if (announced) {
                    val told = if (thread === me && !closing) error ?: IOException("the bridge closed") else null
                    runCatching { listener.disconnected(told) }.onFailure { Log.w(TAG, "disconnected handler failed", it) }
                }
            }
            if (ended && thread === me) {
                thread = null
                runCatching { listener.closed() }.onFailure { Log.w(TAG, "closed handler failed", it) }
                return
            }
            try {
                Thread.sleep(backoff)
            } catch (_: InterruptedException) {
                // [close] wants the next dial now; [stop] ends the loop.
                continue
            }
            backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private companion object {
        const val TAG = "VideoLink"
        const val MIN_BACKOFF_MS = 250L
        const val MAX_BACKOFF_MS = 5_000L
    }
}
