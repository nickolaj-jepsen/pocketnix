package dev.nickolaj.pocketnix.terminal.termux

import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.nickolaj.pocketnix.coreui.Modifier
import dev.nickolaj.pocketnix.terminal.TerminalModel
import dev.nickolaj.pocketnix.terminal.TerminalSurface
import java.lang.ref.WeakReference

/** A [TerminalSurface] on the vendored [TerminalView]; it draws only [TermuxModel]s. */
internal class TermuxSurface(context: Context, private val client: TerminalSurface.Client) : TerminalSurface {
    private val terminal = TimedView(context).apply {
        setTerminalViewClient(ViewClient())
        setTerminalCursorBlinkerRate(BLINK_MS)
    }

    // Held here, as the model holds it weakly: models outlive the screen. Detached,
    // the view mustn't start its blinker, which would root it in the Choreographer.
    private val cursorBlink: (Boolean) -> Unit = { if (terminal.isAttachedToWindow) setCursorBlink(it) }

    // As cursorBlink.
    private val typed: () -> Unit = terminal::returnToBottom

    override val view: View get() = terminal

    override var model: TerminalModel? = null
        private set

    override fun attach(model: TerminalModel) {
        (this.model as? TermuxModel)?.let(::leave)
        this.model = model
        model as TermuxModel
        model.cursorBlink = WeakReference(cursorBlink)
        model.typed = WeakReference(typed)
        terminal.attachSession(model.session)
    }

    override fun detach() {
        (model as? TermuxModel)?.let(::leave)
        model = null
        terminal.detachSession()
    }

    private fun leave(model: TermuxModel) {
        model.cursorBlink = null
        model.typed = null
    }

    override fun screenChanged() = terminal.onScreenUpdated()

    override fun setTextSize(px: Int) = terminal.setTextSize(px)

    override fun setTypeface(typeface: Typeface) = terminal.setTypeface(typeface)

    private fun setCursorBlink(enabled: Boolean) = terminal.setTerminalCursorBlinkerState(enabled, true)

    override fun typeKey(keyCode: Int) = terminal.onKeyDown(keyCode, KeyEvent(KeyEvent.ACTION_DOWN, keyCode)).let {}

    override fun typeCodePoint(codePoint: Int) = terminal.inputCodePoint(TerminalView.KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD, codePoint, false, false)

    override fun hyperlinkAt(x: Float, y: Float): String? = terminal.getHyperlinkAt(x, y)

    override val storedSelection: String? get() = terminal.storedSelectedText

    override fun clearStoredSelection() = terminal.unsetStoredSelectedText()

    override fun clearSelection(): Boolean = terminal.isSelectingText.also { if (it) terminal.stopTextSelectionMode() }

    override fun select(startRow: Int, startColumn: Int, endRow: Int, endColumn: Int): String? = terminal.copyCells(startRow, startColumn, endRow, endColumn)

    // New terminal features go on the ghostty engine only; Termux's emulator keeps no OSC 133 marks.
    override val jumpsToPrompts: Boolean get() = false

    override fun jumpToPrompt(delta: Int) = Unit

    private companion object {
        const val BLINK_MS = 500
    }

    private inner class TimedView(context: Context) : TerminalView(context, null) {
        override fun onDraw(canvas: Canvas) {
            val start = System.nanoTime()
            super.onDraw(canvas)
            model?.let {
                it.counters.drew(start)
                client.drawn()
            }
        }
    }

    private inner class ViewClient : TerminalViewClient {
        override fun onScale(scale: Float) = client.onScale(scale)

        override fun onSingleTapUp(e: MotionEvent?) {
            if (e != null) client.onTap(e.x, e.y)
        }

        override fun shouldBackButtonBeMappedToEscape() = false
        override fun shouldEnforceCharBasedInput() = true
        override fun shouldUseCtrlSpaceWorkaround() = false
        override fun isTerminalViewSelected() = true
        override fun copyModeChanged(copyMode: Boolean) {}

        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession?) = client.onKeyDown(keyCode, e)

        override fun onKeyUp(keyCode: Int, e: KeyEvent) = client.onKeyUp(keyCode, e)

        override fun onLongPress(event: MotionEvent?) = false

        override fun onContextMenu(x: Float, y: Float) = client.onContextMenu(x, y)

        override fun onCopySelection(text: String) = client.copy(text)

        override fun onPasteRequested() = client.pasteRequested()

        override fun readControlKey() = client.readModifier(Modifier.CTRL)
        override fun readAltKey() = client.readModifier(Modifier.ALT)
        override fun readShiftKey() = client.readModifier(Modifier.SHIFT)
        override fun readFnKey() = client.fnActive()

        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession) = client.onCodePoint(codePoint, ctrlDown)

        override fun onEmulatorSet() = setCursorBlink(true)

        override fun logError(tag: String?, message: String?) = Log.e(tag, message ?: "").let {}
        override fun logWarn(tag: String?, message: String?) = Log.w(tag, message ?: "").let {}
        override fun logInfo(tag: String?, message: String?) = Log.i(tag, message ?: "").let {}
        override fun logDebug(tag: String?, message: String?) = Log.d(tag, message ?: "").let {}
        override fun logVerbose(tag: String?, message: String?) = Log.v(tag, message ?: "").let {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Log.e(tag, message, e).let {}
        override fun logStackTrace(tag: String?, e: Exception?) = Log.e(tag, "", e).let {}
    }
}
