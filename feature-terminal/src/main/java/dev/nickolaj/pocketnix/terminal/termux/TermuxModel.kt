package dev.nickolaj.pocketnix.terminal.termux

import android.util.Log
import android.view.KeyEvent
import androidx.annotation.VisibleForTesting
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalBuffer
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import dev.nickolaj.pocketnix.terminal.BufferRow
import dev.nickolaj.pocketnix.terminal.LinkAt
import dev.nickolaj.pocketnix.terminal.Paste
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import dev.nickolaj.pocketnix.terminal.TerminalCounters
import dev.nickolaj.pocketnix.terminal.TerminalModel
import dev.nickolaj.pocketnix.terminal.TerminalPalette
import java.lang.ref.WeakReference

/** A [TerminalModel] on a vendored [TerminalSession]. */
class TermuxModel internal constructor(backend: TerminalBackend, scrollbackRows: Int, private val version: String) : TerminalModel {
    internal val session = TerminalSession(backend.forTermux(), scrollbackRows, Client())
    private var palette: TerminalPalette? = null

    /** The view showing this model, told when the emulator's cursor state changes, as its blinker must follow. */
    internal var cursorBlink: WeakReference<(Boolean) -> Unit>? = null

    override var listener: TerminalModel.Listener? = null
    override val counters = TerminalCounters()
    override val running: Boolean get() = session.isRunning
    override val title: String? get() = session.title
    override val mouseTracking: Boolean get() = session.emulator?.isMouseTrackingActive == true
    override val alternateScreen: Boolean get() = session.emulator?.isAlternateBufferActive == true

    override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
        val first = session.emulator == null
        session.updateSize(columns, rows, cellWidthPixels, cellHeightPixels)
        if (first) palette?.let(::applyTheme)
    }

    override fun write(text: String) = session.write(text)

    override fun paste(text: String, submit: Boolean): Boolean {
        val emulator = session.emulator ?: return false
        if (!session.isRunning) return false
        if (text.isEmpty() && !submit) return true
        session.write(Paste.encode(text, emulator.isBracketedPasteMode, submit))
        return true
    }

    override fun key(keyCode: Int, metaState: Int): Boolean {
        val emulator = session.emulator ?: return false
        val code = KeyHandler.getCode(keyCode, keyMods(metaState), emulator.isCursorKeysApplicationMode, emulator.isKeypadApplicationMode) ?: return false
        session.write(code)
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
        if (session.emulator != null) session.reset()
    }

    override fun resume(backend: TerminalBackend): Boolean = session.resume(backend.forTermux())

    override fun finish() = session.finishIfRunning()

    override fun disconnect() = session.disconnect()

    /** Hands the emulator the output and end its backend delivered, as the main thread's handler does: android.jar's stub `Handler` never runs a message. */
    @VisibleForTesting
    fun drainOutput() = session.drainOutput()

    private inner class Client : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            listener?.screenChanged()
        }

        override fun onTitleChanged(changedSession: TerminalSession) {
            listener?.titleChanged()
        }

        override fun onSessionFinished(finishedSession: TerminalSession) {
            listener?.finished()
        }

        override fun onOutputTaken(bytes: Int, startNanos: Long, endNanos: Long) = counters.appended(bytes, startNanos, endNanos)

        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
            listener?.copy(text ?: return)
        }

        override fun onBell(session: TerminalSession) {
            listener?.bell()
        }

        override fun onNotify(session: TerminalSession, title: String?, body: String) {
            listener?.notify(title, body)
        }

        override fun onColorsChanged(session: TerminalSession) {
            listener?.colorsChanged()
        }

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
