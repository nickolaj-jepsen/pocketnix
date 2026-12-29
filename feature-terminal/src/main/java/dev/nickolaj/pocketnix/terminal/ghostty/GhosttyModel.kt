package dev.nickolaj.pocketnix.terminal.ghostty

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.VisibleForTesting
import dev.nickolaj.pocketnix.terminal.BufferRow
import dev.nickolaj.pocketnix.terminal.LinkAt
import dev.nickolaj.pocketnix.terminal.Paste
import dev.nickolaj.pocketnix.terminal.RunEngine
import dev.nickolaj.pocketnix.terminal.SessionRun
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import dev.nickolaj.pocketnix.terminal.TerminalCounters
import dev.nickolaj.pocketnix.terminal.TerminalModel
import dev.nickolaj.pocketnix.terminal.TerminalPalette
import java.lang.ref.Cleaner
import java.nio.ByteBuffer

/**
 * A [TerminalModel] on libghostty-vt. The native terminal lives from the first
 * [resize] until the model is collected, and an overlapping native call would
 * crash the process, so each holds [lock] whatever thread it comes from.
 */
class GhosttyModel internal constructor(backend: TerminalBackend, private val scrollback: Int, version: String) : TerminalModel {
    private val version = version.toByteArray()
    private val lock = Any()
    private var handle = 0L
    private var palette: TerminalPalette? = null

    private val handler = Handler(Looper.getMainLooper())
    private val dropCopy = Runnable { synchronized(lock) { GhosttyNative.dropCopy(handle) } }

    override var listener: TerminalModel.Listener? = null
    override val counters = TerminalCounters()

    private val engine = Engine()
    private val run = SessionRun(engine, backend, counters) { listener }
    override val running: Boolean get() = run.running

    /** How often [scrollToBottom] ran. */
    internal var returnsToBottom = 0
        private set

    @Volatile override var title: String? = null
        private set

    override val mouseTracking: Boolean get() = native(false, GhosttyNative::mouseTracking)
    override val alternateScreen: Boolean get() = native(false, GhosttyNative::alternateScreen)

    private inline fun <T> native(none: T, call: (Long) -> T): T = synchronized(lock) { if (handle == 0L) none else call(handle) }

    override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        val started = synchronized(lock) { handle != 0L }
        if (!started && !create(columns, rows, cellWidthPixels, cellHeightPixels)) return
        run.resize(columns, rows, cellWidthPixels, cellHeightPixels)
        if (started) {
            native(Unit) { GhosttyNative.resize(it, columns, rows, cellWidthPixels, cellHeightPixels) }
            takeEvents()
        }
    }

    private fun create(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int): Boolean {
        val created = GhosttyNative.create(columns, rows, cellWidthPixels, cellHeightPixels, scrollback, version)
        if (created == 0L) {
            Log.e(TAG, "no memory for a terminal")
            return false
        }
        synchronized(lock) { handle = created }
        CLEANER.register(this, Free(created))
        palette?.let(::applyTheme)
        return true
    }

    // Holds no model, or the model could never be collected.
    private class Free(private val handle: Long) : Runnable {
        override fun run() = GhosttyNative.free(handle)
    }

    private inner class Engine : RunEngine {
        // Bytes don't bound the time: two can clear the scrollback or reflow it. A message takes slices this small until its
        // time is up, so input gets its turn: an app-not-responding kill powers off the VM.
        override val sliceBytes = 256
        override val messageNs = 8_000_000L

        // A hold ended since the last [frame].
        var released = false

        private var alternate = false

        override fun take(bytes: ByteArray, count: Int) {
            native(Unit) { GhosttyNative.write(it, bytes, 0, count) }
            takeEvents()
        }

        override fun frame(): RunEngine.Frame {
            leaveScrollback()
            val shown = released
            released = false
            return when {
                !native(false, GhosttyNative::synchronizedOutput) -> RunEngine.Frame.SHOWN
                shown -> RunEngine.Frame.HELD_AGAIN
                else -> RunEngine.Frame.HELD
            }
        }

        // The primary screen keeps its place in the scrollback under a program's own, which would hide the prompt it left.
        private fun leaveScrollback() {
            val was = alternate
            alternate = alternateScreen
            if (was && !alternate) scrollToBottom()
        }

        override fun endHold() = native(Unit, GhosttyNative::endHold)

        override fun abortSequence() = take(CAN, CAN.size)

        override fun toTextEnd() = TerminalBackend.toTextEnd(this@GhosttyModel)
    }

    /** [SessionRun.drainOutput]. */
    @VisibleForTesting
    fun drainOutput() = run.drainOutput()

    /** [SessionRun.drainMessage]. */
    @VisibleForTesting
    internal fun drainMessage() = run.drainMessage()

    /** [SessionRun.endHeldFrame]. */
    @VisibleForTesting
    fun endHeldFrame() = run.endHeldFrame()

    private fun takeEvents() {
        for (event in GhosttyEvent.decode(native(null, GhosttyNative::takeEvents))) {
            when (event) {
                is GhosttyEvent.Reply -> run.reply(event.bytes)

                GhosttyEvent.Bell -> run.bell()

                GhosttyEvent.Title -> {
                    refreshTitle()
                    run.titleChanged()
                }

                is GhosttyEvent.Notify -> run.notify(event.title, event.body)

                is GhosttyEvent.Copy -> run.copy(event.text)

                GhosttyEvent.Colors -> run.colorsChanged()

                GhosttyEvent.Frame -> engine.released = true
            }
        }
    }

    private fun refreshTitle() {
        title = native(null, GhosttyNative::title)?.let { String(it) }
    }

    override fun write(text: String) = sendTyped(text.toByteArray())

    // Shows what's typed.
    private fun sendTyped(bytes: ByteArray) {
        run.send(bytes)
        if (scrollToBottom()) run.viewMoved()
    }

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

    override fun key(keyCode: Int, metaState: Int): Boolean = key(keyCode, metaState, ::sendTyped)

    /** Up or down for a scroll, which isn't typing. */
    internal fun scrollKey(keyCode: Int) = key(keyCode, 0, run::send)

    private inline fun key(keyCode: Int, metaState: Int, send: (ByteArray) -> Unit): Boolean {
        send(native(null) { GhosttyNative.key(it, keyCode, metaState) } ?: return false)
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
        native(null) { GhosttyNative.mouse(it, action, button, x, y, metaState) }?.let(run::send)
    }

    internal fun scroll(rows: Int) = native(Unit) { GhosttyNative.scroll(it, rows) }

    /** Shows the newest rows, unless there's a selection; true if the view moved. */
    internal fun scrollToBottom(): Boolean {
        returnsToBottom++
        return native(false, GhosttyNative::scrollToBottom)
    }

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
        // Shown here: the next hold isn't one begun again.
        engine.released = false
        refreshTitle()
        run.screenShown()
    }

    override fun resume(backend: TerminalBackend): Boolean {
        if (!run.resume(backend)) return false
        // A program that asked for its size in-band (DECSET 2048), as Neovim does, ignores the signal that has others draw
        // anew. libghostty tells it at a resize to the same size too, and no program that didn't ask.
        val size = run.size
        if (alternateScreen && size != null) {
            native(Unit) { GhosttyNative.resize(it, size[0], size[1], size[2], size[3]) }
            takeEvents()
        }
        return true
    }

    override fun finish() = run.finish()

    override fun disconnect() = run.disconnect()

    private companion object {
        const val TAG = "GhosttyModel"

        val CAN = byteArrayOf(0x18)
        val CLEANER: Cleaner = Cleaner.create()
    }
}
