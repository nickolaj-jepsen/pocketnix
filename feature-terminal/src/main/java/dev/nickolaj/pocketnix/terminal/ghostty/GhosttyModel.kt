package dev.nickolaj.pocketnix.terminal.ghostty

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import dev.nickolaj.pocketnix.terminal.BufferRow
import dev.nickolaj.pocketnix.terminal.LinkAt
import dev.nickolaj.pocketnix.terminal.Paste
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import dev.nickolaj.pocketnix.terminal.TerminalCounters
import dev.nickolaj.pocketnix.terminal.TerminalModel
import dev.nickolaj.pocketnix.terminal.TerminalPalette
import java.io.IOException
import java.lang.ref.Cleaner
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * A [TerminalModel] on libghostty-vt. The native terminal lives from the first
 * [resize] until the model is collected, and an overlapping native call would
 * crash the process, so each holds [lock] whatever thread it comes from.
 */
class GhosttyModel internal constructor(private var backend: TerminalBackend, private val scrollback: Int, version: String) : TerminalModel {
    private val version = version.toByteArray()
    private val lock = Any()
    private var handle = 0L
    private var palette: TerminalPalette? = null

    private val output = OutputQueue(OUTPUT_BYTES)
    private val outputBatch = ByteArray(OUTPUT_BYTES)

    // Replaced by a resume: the input thread of the run before it writes only to its own backend, ending on the old
    // queue's end marker, and counts only against its own pending input.
    private var input = LinkedBlockingQueue<ByteArray>()
    private var pendingInput = AtomicLong()
    private val handler = Handler(Looper.getMainLooper())
    private val drainScheduled = AtomicBoolean()
    private val drain = Runnable { drainOutput() }
    private val dropCopy = Runnable { synchronized(lock) { GhosttyNative.dropCopy(handle) } }
    private val endHold = Runnable { endHeldFrame() }
    private var holdTimed = false

    /** What the backend reported, for the main thread to act on. */
    @Volatile private var exit: Exit? = null

    private class Exit(val status: Int?, val reason: String?)

    override var listener: TerminalModel.Listener? = null
    override val counters = TerminalCounters()

    @Volatile override var running = true
        private set

    @Volatile override var title: String? = null
        private set

    override val mouseTracking: Boolean get() = native(false, GhosttyNative::mouseTracking)
    override val alternateScreen: Boolean get() = native(false, GhosttyNative::alternateScreen)

    private inline fun <T> native(none: T, call: (Long) -> T): T = synchronized(lock) { if (handle == 0L) none else call(handle) }

    override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        size = intArrayOf(columns, rows, cellWidthPixels, cellHeightPixels)
        if (synchronized(lock) { handle != 0L }) {
            if (running) backend.resize(columns, rows, cellWidthPixels, cellHeightPixels)
            native(Unit) { GhosttyNative.resize(it, columns, rows, cellWidthPixels, cellHeightPixels) }
            takeEvents()
        } else {
            start(columns, rows, cellWidthPixels, cellHeightPixels)
        }
    }

    private fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        val created = GhosttyNative.create(columns, rows, cellWidthPixels, cellHeightPixels, scrollback, version)
        if (created == 0L) {
            Log.e(TAG, "no memory for a terminal")
            return
        }
        synchronized(lock) { handle = created }
        CLEANER.register(this, Free(created))
        palette?.let(::applyTheme)
        startInput()
        backend.start(columns, rows, cellWidthPixels, cellHeightPixels, Sink())
    }

    private fun startInput() {
        val queue = input
        val pending = pendingInput
        val to = backend
        Thread({ writeInput(queue, pending, to) }, "GhosttyInput").apply { isDaemon = true }.start()
    }

    // The terminal's size last known, for a resumed backend to start at.
    private var size = intArrayOf(0, 0, 0, 0)

    // Holds no model, or the model could never be collected.
    private class Free(private val handle: Long) : Runnable {
        override fun run() = GhosttyNative.free(handle)
    }

    private inner class Sink : TerminalBackend.Sink {
        override fun onOutput(data: ByteArray, offset: Int, count: Int): Boolean {
            if (count == 0) return running
            return output.write(data, offset, count, queued = ::scheduleDrain)
        }

        override fun onReplay(data: ByteArray, offset: Int, count: Int): Boolean {
            if (count == 0) return running
            return output.write(data, offset, count, replay = true, queued = ::scheduleDrain)
        }

        override fun onExit(status: Int?, reason: String?) {
            exit = Exit(status, reason)
            scheduleDrain()
        }
    }

    private fun scheduleDrain() {
        if (drainScheduled.compareAndSet(false, true)) handler.post(drain)
    }

    /** Takes in what the backend delivered, as the main thread does: android.jar's stub `Handler` never runs a message. */
    @VisibleForTesting
    fun drainOutput() {
        drainScheduled.set(false)
        // A replay's end splits a read: what follows it is taken in the same message.
        var n = 0
        while (n < OUTPUT_BYTES) {
            val read = output.read(outputBatch, OUTPUT_BYTES - n)
            if (read == 0) break
            feedOutput(read, output.replayed)
            n += read
        }
        if (n > 0) {
            // Output inside a synchronized update shows when its close arrives, in one piece, or when the program has been too long about it.
            if (native(false, GhosttyNative::synchronizedOutput)) {
                if (!holdTimed) {
                    holdTimed = true
                    handler.postDelayed(endHold, MAX_HOLD_MS)
                }
            } else {
                handler.removeCallbacks(endHold)
                holdTimed = false
                listener?.screenChanged()
            }
        }
        if (!output.isEmpty) scheduleDrain()
        exit?.let(::end)
    }

    /** Lets go of a program's hold on the screen. As [drainOutput], for a test: the stub `Handler` runs no timer. */
    @VisibleForTesting
    fun endHeldFrame() {
        holdTimed = false
        native(Unit, GhosttyNative::endHold)
        listener?.screenChanged()
    }

    private fun end(exit: Exit) {
        if (!running) return
        // Closed first: a backend still delivering can't keep the main thread here.
        output.close()
        while (true) {
            val n = output.read(outputBatch)
            if (n == 0) break
            feedOutput(n, output.replayed)
        }
        running = false
        input.offer(END_OF_INPUT)
        backend.close()
        // CAN: the output can have stopped inside a sequence, which would swallow this.
        val banner = "\u0018\r\n[${describeExit(exit)} - press Enter]".toByteArray()
        feed(banner, banner.size)
        listener?.screenChanged()
        listener?.finished()
    }

    // TerminalSession.describeExit's words, for a tab to end the same on either engine.
    private fun describeExit(exit: Exit): String {
        exit.reason?.let { return it }
        val status = exit.status ?: return "Process completed"
        return when {
            status > 0 -> "Process completed (code $status)"
            status < 0 -> "Process completed (signal ${-status})"
            else -> "Process completed"
        }
    }

    private fun feedOutput(count: Int, replay: Boolean) {
        val start = System.nanoTime()
        feed(outputBatch, count, replay)
        counters.appended(count, start, System.nanoTime())
    }

    /**
     * Takes [bytes] in; a [replay]'s answers, bell, notifications and clipboard writes are dropped, as its program made
     * them long ago, while its title and colours apply.
     */
    private fun feed(bytes: ByteArray, count: Int, replay: Boolean = false) {
        native(Unit) { GhosttyNative.write(it, bytes, 0, count) }
        takeEvents(replay)
    }

    private fun takeEvents(replay: Boolean = false) {
        for (event in GhosttyEvent.decode(native(null, GhosttyNative::takeEvents))) {
            when (event) {
                is GhosttyEvent.Reply -> if (!replay) send(event.bytes)

                GhosttyEvent.Bell -> if (!replay) listener?.bell()

                GhosttyEvent.Title -> {
                    refreshTitle()
                    listener?.titleChanged()
                }

                is GhosttyEvent.Notify -> if (!replay) listener?.notify(event.title, event.body)

                is GhosttyEvent.Copy -> if (!replay) listener?.copy(event.text)

                GhosttyEvent.Colors -> listener?.colorsChanged()

                GhosttyEvent.Frame -> listener?.screenChanged()
            }
        }
    }

    private fun refreshTitle() {
        title = native(null, GhosttyNative::title)?.let { String(it) }
    }

    private fun writeInput(input: LinkedBlockingQueue<ByteArray>, pending: AtomicLong, backend: TerminalBackend) {
        try {
            while (true) {
                val chunk = input.take()
                if (chunk === END_OF_INPUT) return
                pending.addAndGet(-chunk.size.toLong())
                backend.write(chunk, 0, chunk.size)
            }
        } catch (_: IOException) {
            // The backend reports the end through onExit.
        } catch (_: InterruptedException) {
            // As above.
        }
    }

    // Never blocks the main thread on a backend that isn't reading, as a console before the guest's tty is up.
    private fun send(bytes: ByteArray) {
        if (bytes.isEmpty() || !running) return
        if (pendingInput.addAndGet(bytes.size.toLong()) > MAX_PENDING_INPUT) {
            pendingInput.addAndGet(-bytes.size.toLong())
            Log.w(TAG, "dropping ${bytes.size} bytes of input: the session isn't reading")
            return
        }
        input.offer(bytes)
    }

    override fun write(text: String) = send(text.toByteArray())

    override fun paste(text: String, submit: Boolean): Boolean {
        val bracketed = synchronized(lock) {
            if (handle == 0L) return false
            GhosttyNative.bracketedPaste(handle)
        }
        if (!running) return false
        if (text.isEmpty() && !submit) return true
        write(Paste.encode(text, bracketed, submit))
        return true
    }

    override fun key(keyCode: Int, metaState: Int): Boolean {
        val code = native(null) { GhosttyNative.key(it, keyCode, metaState) } ?: return false
        send(code)
        return true
    }

    // A read of the primary screen under the alternate works on a copy of the whole terminal: the reads of one
    // main-thread message share it, and it goes with the next.
    private inline fun <T> read(screen: TerminalModel.Screen, none: T, read: (Long, Boolean) -> T): T = synchronized(lock) {
        if (handle == 0L) return none
        val main = screen == TerminalModel.Screen.MAIN
        if (main && GhosttyNative.alternateScreen(handle)) handler.post(dropCopy)
        read(handle, main)
    }

    override fun transcript(screen: TerminalModel.Screen): String = read(screen, null, GhosttyNative::transcript)?.let { String(it).trim() }.orEmpty()

    override fun scrollbackRows(screen: TerminalModel.Screen): Int = read(screen, 0, GhosttyNative::scrollbackRows)

    override fun rows(screen: TerminalModel.Screen): List<BufferRow> {
        val b = wrap(read(screen, null, GhosttyNative::rows) ?: return emptyList())
        return buildList {
            while (b.hasRemaining()) {
                val wraps = b.get().toInt() != 0
                val text = ByteArray(b.getInt()).also { b.get(it) }
                add(BufferRow(String(text), wraps))
            }
        }
    }

    override fun hyperlinks(screen: TerminalModel.Screen): List<LinkAt> {
        val b = wrap(read(screen, null, GhosttyNative::links) ?: return emptyList())
        return buildList {
            while (b.hasRemaining()) {
                val row = b.getInt()
                val column = b.getInt()
                val url = ByteArray(b.getInt()).also { b.get(it) }
                add(LinkAt(String(url), row, column))
            }
        }
    }

    /** See [GhosttyNative.render]; 0 before the first [resize]. */
    internal fun render(buffer: ByteBuffer, full: Boolean): Int = native(0) { GhosttyNative.render(it, buffer, full) }

    /** Sends the program a mouse event, as its modes encode it: `ghostty_shim.h`'s `pn_mouse`. */
    internal fun mouse(action: Int, button: Int, x: Float, y: Float, metaState: Int) {
        native(null) { GhosttyNative.mouse(it, action, button, x, y, metaState) }?.let(::send)
    }

    internal fun scroll(rows: Int) = native(Unit) { GhosttyNative.scroll(it, rows) }

    internal fun scrollToBottom() = native(Unit, GhosttyNative::scrollToBottom)

    internal fun scrollToPrompt(delta: Int) = native(Unit) { GhosttyNative.scrollToPrompt(it, delta) }

    internal fun select(startRow: Int, startColumn: Int, endRow: Int, endColumn: Int): Boolean = native(false) { GhosttyNative.select(it, startRow, startColumn, endRow, endColumn) }

    internal fun selectWord(row: Int, column: Int): Boolean = native(false) { GhosttyNative.selectWord(it, row, column) }

    internal fun clearSelection() = native(Unit, GhosttyNative::clearSelection)

    internal fun selectionText(): String? = native(null, GhosttyNative::selectionText)?.let { String(it) }

    internal fun hyperlinkAt(row: Int, column: Int): String? = native(null) { GhosttyNative.hyperlinkAt(it, row, column) }?.let { String(it) }

    override fun setTheme(palette: TerminalPalette) {
        this.palette = palette
        applyTheme(palette)
    }

    private fun applyTheme(palette: TerminalPalette) {
        val native = palette.indexed.copyOf(GhosttyEngine.INDEXED_COLORS + 3)
        native[GhosttyEngine.INDEXED_COLORS] = palette.foreground
        native[GhosttyEngine.INDEXED_COLORS + 1] = palette.background
        native[GhosttyEngine.INDEXED_COLORS + 2] = palette.cursor
        native(Unit) { GhosttyNative.setTheme(it, native) }
    }

    override fun reset() {
        synchronized(lock) {
            if (handle == 0L) return
            GhosttyNative.reset(handle)
        }
        takeEvents()
        refreshTitle()
        listener?.screenChanged()
    }

    override fun resume(backend: TerminalBackend): Boolean {
        if (running || synchronized(lock) { handle == 0L }) return false
        this.backend = backend
        exit = null
        output.reopen()
        // Input the ended run left unsent, a "press Enter" among it, isn't for this session.
        input = LinkedBlockingQueue()
        pendingInput = AtomicLong()
        running = true
        startInput()
        backend.start(size[0], size[1], size[2], size[3], Sink())
        return true
    }

    override fun finish() {
        if (running) backend.close()
    }

    override fun disconnect() {
        if (running) backend.disconnect()
    }

    private companion object {
        const val TAG = "GhosttyModel"

        // TerminalSession's bounds on a tab's output and input.
        const val OUTPUT_BYTES = 64 * 1024
        const val MAX_PENDING_INPUT = 16L shl 20

        // The library's docs' figure: a program can hold the screen no longer, and can't push this back.
        const val MAX_HOLD_MS = 1000L
        val END_OF_INPUT = ByteArray(0)
        val CLEANER: Cleaner = Cleaner.create()
    }
}
