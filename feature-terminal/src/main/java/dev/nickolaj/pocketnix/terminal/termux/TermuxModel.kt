package dev.nickolaj.pocketnix.terminal.termux

import android.util.Log
import android.view.KeyEvent
import androidx.annotation.VisibleForTesting
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalBuffer
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.nickolaj.pocketnix.terminal.BufferRow
import dev.nickolaj.pocketnix.terminal.LinkAt
import dev.nickolaj.pocketnix.terminal.Paste
import dev.nickolaj.pocketnix.terminal.RunEngine
import dev.nickolaj.pocketnix.terminal.SessionRun
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import dev.nickolaj.pocketnix.terminal.TerminalCounters
import dev.nickolaj.pocketnix.terminal.TerminalModel
import dev.nickolaj.pocketnix.terminal.TerminalPalette
import java.lang.ref.WeakReference

/** A [TerminalModel] on a vendored [TerminalSession]. */
class TermuxModel internal constructor(backend: TerminalBackend, scrollbackRows: Int, private val version: String) : TerminalModel {
    internal val session = TerminalSession(Host(), Output(), scrollbackRows, Client())
    private var palette: TerminalPalette? = null

    /** The view showing this model, told when the emulator's cursor state changes, as its blinker must follow. */
    internal var cursorBlink: WeakReference<(Boolean) -> Unit>? = null

    /** The view showing this model, told of what is typed or pasted here and not in the view, which tells itself. */
    internal var typed: WeakReference<() -> Unit>? = null

    override var listener: TerminalModel.Listener? = null
    override val counters = TerminalCounters()
    private val run = SessionRun(Engine(), backend, counters) { listener }
    override val running: Boolean get() = run.running
    override val title: String? get() = session.emulator?.title
    override val mouseTracking: Boolean get() = session.emulator?.isMouseTrackingActive == true
    override val alternateScreen: Boolean get() = session.emulator?.isAlternateBufferActive == true

    override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        val first = session.emulator == null
        session.updateSize(columns, rows, cellWidthPixels, cellHeightPixels)
        if (first) palette?.let(::applyTheme)
    }

    override fun write(text: String) {
        session.write(text)
        if (running) typed?.get()?.invoke()
    }

    override fun paste(text: String, submit: Boolean): Boolean {
        val emulator = session.emulator ?: return false
        if (!running) return false
        if (text.isEmpty() && !submit) return true
        write(Paste.encode(text, emulator.isBracketedPasteMode, submit))
        return true
    }

    override fun key(keyCode: Int, metaState: Int): Boolean {
        val emulator = session.emulator ?: return false
        val code = KeyHandler.getCode(keyCode, keyMods(metaState), emulator.isCursorKeysApplicationMode, emulator.isKeypadApplicationMode) ?: return false
        write(code)
        return true
    }

    private fun keyMods(metaState: Int): Int {
        var mods = 0
        if (metaState and KeyEvent.META_SHIFT_ON != 0) mods = mods or KeyHandler.KEYMOD_SHIFT
        if (metaState and KeyEvent.META_ALT_ON != 0) mods = mods or KeyHandler.KEYMOD_ALT
        if (metaState and KeyEvent.META_CTRL_ON != 0) mods = mods or KeyHandler.KEYMOD_CTRL
        return mods
    }

    private fun buffer(screen: TerminalModel.Screen): TerminalBuffer? = session.emulator?.let { if (screen == TerminalModel.Screen.MAIN) it.mainBuffer else it.screen }

    override fun transcript(screen: TerminalModel.Screen): String = buffer(screen)?.transcriptText.orEmpty()

    override fun scrollbackRows(screen: TerminalModel.Screen): Int = buffer(screen)?.activeTranscriptRows ?: 0

    override fun rows(screen: TerminalModel.Screen): List<BufferRow> {
        val b = buffer(screen) ?: return emptyList()
        return (-b.activeTranscriptRows until b.screenRows).map { r -> BufferRow(b.getSelectedText(0, r, b.columns, r, false), b.getLineWrap(r)) }
    }

    override fun hyperlinks(screen: TerminalModel.Screen): List<LinkAt> = buffer(screen)?.hyperlinks?.map { LinkAt(it.url, it.row, it.col) }.orEmpty()

    override fun setTheme(palette: TerminalPalette) {
        this.palette = palette
        applyTheme(palette)
    }

    private fun applyTheme(palette: TerminalPalette) {
        session.emulator?.mColors?.setDefaults(palette.forTermux())
    }

    override fun reset() {
        val emulator = session.emulator ?: return
        emulator.reset()
        // Shown here: the next hold isn't one begun again.
        emulator.takeSynchronizedOutputRelease()
        run.screenShown()
    }

    override fun resume(backend: TerminalBackend): Boolean = run.resume(backend)

    override fun finish() = run.finish()

    override fun disconnect() = run.disconnect()

    /** [SessionRun.drainOutput]. */
    @VisibleForTesting
    fun drainOutput() = run.drainOutput()

    private inner class Engine : RunEngine {
        // A few bytes of output can cost a screenful of work: what's between two messages, as input, gets its turn. An
        // app-not-responding kill powers off the VM.
        override val sliceBytes = 4 * 1024
        override val messageNs = 0L

        override fun take(bytes: ByteArray, count: Int) = session.emulator.append(bytes, count)

        override fun frame(): RunEngine.Frame {
            val released = session.emulator.takeSynchronizedOutputRelease()
            return when {
                !session.emulator.isSynchronizedOutput -> RunEngine.Frame.SHOWN
                released -> RunEngine.Frame.HELD_AGAIN
                else -> RunEngine.Frame.HELD
            }
        }

        override fun endHold() {
            session.emulator.endSynchronizedOutput()
            session.emulator.takeSynchronizedOutputRelease()
        }

        override fun abortSequence() = session.emulator.abortSequence()

        override fun toTextEnd() = TerminalBackend.toTextEnd(this@TermuxModel)
    }

    private inner class Host : TerminalSession.Host {
        override fun write(data: ByteArray, offset: Int, count: Int) = run.send(data.copyOfRange(offset, offset + count))

        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = run.resize(columns, rows, cellWidthPixels, cellHeightPixels)
    }

    /** What the emulator's output causes. */
    private inner class Output : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) = run.reply(data.copyOfRange(offset, offset + count))

        override fun titleChanged(oldTitle: String?, newTitle: String?) = run.titleChanged()

        override fun onCopyTextToClipboard(text: String?) {
            run.copy(text ?: return)
        }

        // A guest asking to read the clipboard gets nothing.
        override fun onPasteTextFromClipboard() = Unit

        override fun onBell() = run.bell()

        override fun onColorsChanged() = run.colorsChanged()

        override fun onNotify(title: String?, body: String) = run.notify(title, body)
    }

    private inner class Client : TerminalSessionClient {
        override fun onTerminalCursorStateChange(state: Boolean) {
            cursorBlink?.get()?.invoke(state)
        }

        override fun getTerminalCursorStyle(): Int? = null

        override fun getTerminalVersionString(): String = version

        override fun logError(tag: String?, message: String?) = Log.e(tag, message ?: "").let {}
        override fun logWarn(tag: String?, message: String?) = Log.w(tag, message ?: "").let {}
        override fun logInfo(tag: String?, message: String?) = Log.i(tag, message ?: "").let {}
        override fun logDebug(tag: String?, message: String?) = Log.d(tag, message ?: "").let {}
        override fun logVerbose(tag: String?, message: String?) = Log.v(tag, message ?: "").let {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Log.e(tag, message, e).let {}
        override fun logStackTrace(tag: String?, e: Exception?) = Log.e(tag, "", e).let {}
    }
}
