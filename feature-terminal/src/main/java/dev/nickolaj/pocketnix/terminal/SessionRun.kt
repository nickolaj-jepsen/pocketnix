package dev.nickolaj.pocketnix.terminal

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** An engine's emulator as a [SessionRun] drives it, on the main thread alone. */
internal interface RunEngine {
    /** The most one [take] gets. */
    val sliceBytes: Int

    /** How long one main-thread message goes on taking slices; 0 for one slice a message. */
    val messageNs: Long

    /** Takes in the first [count] of [bytes], telling the run what they cause ([SessionRun.reply] and the rest). */
    fun take(bytes: ByteArray, count: Int)

    /** What the output taken since the last call left to show. */
    fun frame(): Frame

    /** Lets go of a program's hold on the screen (DECSET 2026), if there is one. */
    fun endHold()

    /** Leaves a sequence the output stopped inside, which would swallow what follows. */
    fun abortSequence()

    /** [TerminalBackend.toTextEnd] of the engine's terminal. */
    fun toTextEnd(): String

    enum class Frame {
        SHOWN,

        /** A program holds the screen for a frame it hasn't finished. */
        HELD,

        /** It finished one, to show, and holds the screen for the next. */
        HELD_AGAIN
    }
}

/** Where a [SessionRun] gets its turns on the main thread. */
internal interface RunScheduler {
    fun post(message: Runnable)
    fun postDelayed(message: Runnable, ms: Long)
    fun cancel(message: Runnable)
}

private class MainThread : RunScheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun post(message: Runnable) {
        handler.post(message)
    }

    override fun postDelayed(message: Runnable, ms: Long) {
        handler.postDelayed(message, ms)
    }

    override fun cancel(message: Runnable) = handler.removeCallbacks(message)
}

/**
 * A terminal's session on one backend after another: the bytes between the backend's threads and [engine], when each gets
 * its turn on the main thread, what the output may cause, and how the session ends. On the main thread, where nothing a
 * backend, the engine or the listener throws gets out: an app crash powers off the VM.
 */
internal class SessionRun(
    private val engine: RunEngine,
    backend: TerminalBackend,
    private val counters: TerminalCounters,
    private val scheduler: RunScheduler = MainThread(),
    private val listener: () -> TerminalModel.Listener?
) {
    private var attach = Attach(backend)

    /** Columns, rows and a cell's pixels; null until the session starts. */
    var size: List<Int>? = null
        private set

    @Volatile var running = true
        private set

    private val slice = ByteArray(engine.sliceBytes)
    private val scheduled = AtomicBoolean()
    private val message = Runnable { drainMessage() }
    private val holdTimeout = Runnable { endHeldFrame() }
    private var holdTimed = false

    // What the engine takes in is sent again from before the attach: its program asked long ago.
    private var replaying = false

    // The last of each in a message: each is a call into Android a few bytes can ask for, and the later one replaces the earlier.
    private var copy: String? = null
    private var notification: Pair<String?, String>? = null

    private class Exit(val status: Int?, val reason: String?)

    /** One backend's time with the session. A later one shares no queue with it, so nothing left over reaches the other. */
    private inner class Attach(val backend: TerminalBackend) : TerminalBackend.Sink {
        val output = OutputQueue(OUTPUT_BYTES)
        val input = Input(backend)
        val exit = AtomicReference<Exit?>()

        override fun onOutput(data: ByteArray, offset: Int, count: Int) = queue(data, offset, count, replay = false)

        override fun onReplay(data: ByteArray, offset: Int, count: Int) = queue(data, offset, count, replay = true)

        private fun queue(data: ByteArray, offset: Int, count: Int, replay: Boolean): Boolean {
            if (exit.get() != null) return false
            return output.write(data, offset, count, replay, queued = ::schedule)
        }

        override fun onExit(status: Int?, reason: String?) {
            if (exit.compareAndSet(null, Exit(status, reason))) schedule()
        }
    }

    /** What's typed, on its way to [backend] on a thread of its own, as its write may block. */
    private class Input(private val backend: TerminalBackend) {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private val pending = AtomicLong()

        @Volatile private var closed = false
        private var dropping = false

        fun start() = Thread(::pump, "terminal-input").apply { isDaemon = true }.start()

        private fun pump() {
            try {
                while (true) {
                    val chunk = queue.take()
                    if (chunk === END) return
                    pending.addAndGet(-chunk.size.toLong())
                    backend.write(chunk, 0, chunk.size)
                }
            } catch (t: Throwable) {
                if (!closed) failed(t)
            }
        }

        // What the backend had written of the chunk is unknown, so nothing can follow it. Left running, the session would
        // show output and take no key: as a lost link its tab says so, and Enter there brings it back.
        private fun failed(t: Throwable) {
            Log.w(TAG, "the backend's write failed: $t")
            closed = true
            // A program's end cuts its input off too, and is on its way behind the output: it closes this.
            do {
                val left = queue.poll(END_WAIT_MS, TimeUnit.MILLISECONDS)
                if (left === END) return
            } while (left != null)
            try {
                backend.disconnect()
            } catch (t: Throwable) {
                Log.e(TAG, "the backend's disconnect failed", t)
            }
        }

        fun send(bytes: ByteArray) {
            if (bytes.isEmpty() || closed) return
            if (pending.addAndGet(bytes.size.toLong()) > MAX_PENDING_INPUT) {
                pending.addAndGet(-bytes.size.toLong())
                if (!dropping) Log.w(TAG, "the backend isn't taking input: dropping it past $MAX_PENDING_INPUT bytes")
                dropping = true
                return
            }
            dropping = false
            queue.offer(bytes)
        }

        fun close() {
            closed = true
            queue.clear()
            queue.offer(END)
        }
    }

    /** The terminal's size: the first starts the backend, for which the engine has to be ready, and a change is told to it. */
    fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        val old = size
        val new = listOf(columns, rows, cellWidthPixels, cellHeightPixels)
        size = new
        if (old == null) {
            start(new)
        } else if (running && old != new) {
            guarded("the backend's resize") { attach.backend.resize(columns, rows, cellWidthPixels, cellHeightPixels) }
        }
    }

    private fun start(size: List<Int>) {
        val a = attach
        a.input.start()
        try {
            a.backend.start(size[0], size[1], size[2], size[3], a)
        } catch (e: Exception) {
            Log.e(TAG, "the backend's start failed", e)
            a.onExit(null, "The session didn't start: ${e.message}\nPress Enter to close")
        }
    }

    /** [TerminalModel.resume]. */
    fun resume(backend: TerminalBackend): Boolean {
        val at = size
        if (running || at == null) return false
        attach = Attach(backend)
        running = true
        start(at)
        // One that ended in its start ran nothing, so nobody is to see it running.
        if (attach.exit.get() != null) drainMessage()
        return true
    }

    /** [TerminalModel.finish]. */
    fun finish() {
        if (running) guarded("the backend's close") { attach.backend.close() }
    }

    /** [TerminalModel.disconnect]. */
    fun disconnect() {
        if (running) guarded("the backend's disconnect") { attach.backend.disconnect() }
    }

    /** Sends the session [bytes] of input without waiting on a backend that isn't reading, as a console before the guest's tty is up. */
    fun send(bytes: ByteArray) {
        if (running) attach.input.send(bytes)
    }

    /** The engine answers a query in its output. */
    fun reply(bytes: ByteArray) {
        if (!replaying) send(bytes)
    }

    fun bell() {
        if (!replaying) tell { bell() }
    }

    fun notify(title: String?, body: String) {
        if (!replaying) notification = title to body
    }

    fun copy(text: String) {
        if (!replaying) copy = text
    }

    fun titleChanged() = tell { titleChanged() }

    fun colorsChanged() = tell { colorsChanged() }

    /** The view moved over the screen; unlike [screenShown], it leaves a hold on. */
    fun viewMoved() = tell { screenChanged() }

    /** The engine's screen may be shown, whatever held it: after its output, or a change of its own. */
    fun screenShown() {
        if (holdTimed) scheduler.cancel(holdTimeout)
        holdTimed = false
        tell { screenChanged() }
    }

    private fun schedule() {
        if (scheduled.compareAndSet(false, true)) scheduler.post(message)
    }

    /** Takes in all the backend delivered, and the end if it was reported, as the main thread's messages do: android.jar's stub `Handler` never runs one. */
    @VisibleForTesting
    fun drainOutput() {
        do drainMessage() while (scheduled.get())
    }

    /** One message on the main thread: what's queued, as far as the engine's bounds go, and the end once nothing is left. */
    @VisibleForTesting
    fun drainMessage() {
        scheduled.set(false)
        if (!running) return
        val output = attach.output
        val exit = attach.exit.get()
        // A backend still delivering past its end can't put that off.
        if (exit != null) output.close()
        val start = System.nanoTime()
        var n = 0
        do {
            val read = output.read(slice)
            if (read == 0) break
            replaying = output.replayed
            take(slice, read)
            replaying = false
            n += read
        } while (System.nanoTime() - start < engine.messageNs)
        if (n > 0) {
            counters.appended(n, start, System.nanoTime())
            deliverBatch()
            showFrame()
        }
        if (!output.isEmpty) {
            schedule()
        } else if (exit != null) {
            end(exit)
        }
    }

    private fun take(bytes: ByteArray, count: Int) {
        try {
            engine.take(bytes, count)
        } catch (t: Throwable) {
            // A guest chose these bytes: they are what's lost.
            Log.e(TAG, "the emulator failed on a batch of output", t)
            guarded("aborting a sequence") { engine.abortSequence() }
        }
    }

    private fun deliverBatch() {
        val text = copy
        val told = notification
        copy = null
        notification = null
        if (text != null) tell { copy(text) }
        if (told != null) tell { notify(told.first, told.second) }
    }

    private fun showFrame() = guarded("showing a frame") {
        when (engine.frame()) {
            RunEngine.Frame.SHOWN -> screenShown()

            RunEngine.Frame.HELD -> if (!holdTimed) timeHold()

            RunEngine.Frame.HELD_AGAIN -> {
                screenShown()
                timeHold()
            }
        }
    }

    private fun timeHold() {
        holdTimed = true
        scheduler.postDelayed(holdTimeout, MAX_HOLD_MS)
    }

    /** A program has held the screen for too long: it may have died mid-frame. */
    @VisibleForTesting
    fun endHeldFrame() {
        guarded("ending a hold") { engine.endHold() }
        screenShown()
    }

    private fun end(exit: Exit) {
        running = false
        attach.input.close()
        guarded("the backend's close") { attach.backend.close() }
        guarded("aborting a sequence") { engine.abortSequence() }
        guarded("ending a hold") { engine.endHold() }
        guarded("going below the text") { show(engine.toTextEnd()) }
        show("\r\n[${exit.reason?.replace("\n", "\r\n") ?: "${describe(exit.status)} - press Enter to close"}]")
        screenShown()
        tell { finished() }
    }

    private fun show(text: String) = text.toByteArray().let { take(it, it.size) }

    private fun describe(status: Int?): String = when {
        status == null || status == 0 -> "Process completed"
        status > 0 -> "Process completed (code $status)"
        else -> "Process completed (signal ${-status})"
    }

    private inline fun tell(event: TerminalModel.Listener.() -> Unit) = guarded("the listener") { listener()?.event() }

    private inline fun guarded(what: String, action: () -> Unit) {
        try {
            action()
        } catch (t: Throwable) {
            Log.e(TAG, "$what failed", t)
        }
    }

    internal companion object {
        private const val TAG = "SessionRun"
        private val END = ByteArray(0)
        private const val OUTPUT_BYTES = 64 * 1024

        /** Input held for a backend that isn't reading: room for a large paste. */
        const val MAX_PENDING_INPUT = 8 shl 20

        /** How long a session whose input broke has to end by itself before it's disconnected. */
        private const val END_WAIT_MS = 1000L

        /** How long a program may hold the screen; it can't push this back without showing a frame. */
        const val MAX_HOLD_MS = 1000L
    }
}
