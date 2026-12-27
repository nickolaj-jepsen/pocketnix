package dev.nickolaj.pocketnix.terminal.termux

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Typeface
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import dev.nickolaj.pocketnix.coreui.Modifier
import dev.nickolaj.pocketnix.terminal.PointerEvent
import dev.nickolaj.pocketnix.terminal.TerminalKeyboard
import dev.nickolaj.pocketnix.terminal.TerminalModel
import dev.nickolaj.pocketnix.terminal.TerminalMouse
import dev.nickolaj.pocketnix.terminal.TerminalSurface
import dev.nickolaj.pocketnix.terminal.TypedInto
import dev.nickolaj.pocketnix.terminal.isModifier
import java.lang.ref.WeakReference

/** A [TerminalSurface] on the vendored [TerminalView]; it draws only [TermuxModel]s. */
internal class TermuxSurface(context: Context, private val client: TerminalSurface.Client) : TerminalSurface {
    private val terminal = TimedView(context).apply {
        setTerminalViewClient(ViewClient())
        setTerminalCursorBlinkerRate(BLINK_MS)
    }

    private val keyboard = TerminalKeyboard(
        terminal,
        object : TypedInto {
            override val attached get() = terminal.mEmulator != null
            override fun type(text: String) = terminal.typeText(text)
            override fun key(keyCode: Int) = terminal.keyDown(keyCode, KeyEvent(KeyEvent.ACTION_DOWN, keyCode)).let {}
            override fun paste(text: String) = model?.paste(text, submit = false).let {}
            override fun write(text: String) = model?.write(text).let {}
        },
        client::pasteRequested
    )

    private val mouse = TerminalMouse(
        context,
        object : TerminalMouse.Target {
            override val selecting get() = terminal.isSelectingText
            override val programGetsMouse get() = terminal.mEmulator?.isMouseTrackingActive == true

            override fun send(what: TerminalMouse.Button, at: PointerEvent) {
                // The emulator writes a release whether or not the program reads the mouse.
                if (!programGetsMouse) return
                val button = if (what == TerminalMouse.Button.MOTION) TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED else TerminalEmulator.MOUSE_LEFT_BUTTON
                terminal.sendMouseEventCode(at.x, at.y, button, what != TerminalMouse.Button.RELEASE)
            }

            override fun onTap(x: Float, y: Float) {
                terminal.requestFocus()
                client.onTap(x, y)
            }

            override fun onContextMenu(x: Float, y: Float) = client.onContextMenu(x, y)

            override fun onPaste() {
                terminal.requestFocus()
                client.pasteRequested()
            }
        }
    )

    // Held here, as the model holds it weakly: models outlive the screen. Detached,
    // the view mustn't start its blinker, which would root it in the Choreographer.
    private val cursorBlink: (Boolean) -> Unit = { if (terminal.isAttachedToWindow) setCursorBlink(it) }

    // As cursorBlink.
    private val typed: () -> Unit = terminal::returnToBottom

    override val view: View get() = terminal

    override var model: TerminalModel? = null
        private set

    override fun attach(model: TerminalModel) {
        settle()
        mouse.release()
        (this.model as? TermuxModel)?.let(::leave)
        this.model = model
        model as TermuxModel
        model.cursorBlink = WeakReference(cursorBlink)
        model.typed = WeakReference(typed)
        terminal.attachSession(model.session)
    }

    override fun detach() {
        settle()
        mouse.release()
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

    override fun settle() = keyboard.settle()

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

        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            if (isModifier(keyCode)) {
                stopTextSelectionMode()
                // Before it uses up a modifier armed on the bar, which is for the key it comes with.
                return false
            }
            if (!event.isSystem) keyboard.settleText()
            return keyDown(keyCode, event)
        }

        override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean {
            settle()
            return super.onKeyMultiple(keyCode, repeatCount, event)
        }

        // As the other modifiers; for a character inputCodePoint's client does it.
        override fun handleKeyCode(keyCode: Int, keyMod: Int) = super.handleKeyCode(keyCode, keyMod).also { if (it) client.readModifier(Modifier.FN) }

        override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
            if (!gainFocus) mouse.release()
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (!hasWindowFocus) mouse.release()
        }

        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            if (!isVisible) mouse.release()
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            mouse.release()
        }

        /** The key alone, ahead of what is still being composed. */
        fun keyDown(keyCode: Int, event: KeyEvent) = super.onKeyDown(keyCode, event)
    }

    private inner class ViewClient : TerminalViewClient {
        override fun onScale(scale: Float) = client.onScale(scale)

        override fun onSingleTapUp(e: MotionEvent?) {
            if (e != null && !mouse.touchpadGesture) client.onTap(e.x, e.y)
        }

        override fun shouldBackButtonBeMappedToEscape() = false
        override fun shouldEnforceCharBasedInput() = true
        override fun shouldUseCtrlSpaceWorkaround() = false
        override fun isTerminalViewSelected() = true
        override fun copyModeChanged(copyMode: Boolean) {}

        override fun onCreateInputConnection() = keyboard.connect()

        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession?) = client.onKeyDown(keyCode, e)

        override fun onAccent(event: KeyEvent, unicodeChar: Int, shortcut: Boolean) = keyboard.onAccent(event, unicodeChar, shortcut).also { if (it) client.readModifier(Modifier.FN) }

        override fun onKeyUp(keyCode: Int, e: KeyEvent) = client.onKeyUp(keyCode, e)

        // True keeps the view from starting a selection.
        override fun onLongPress(event: MotionEvent?) = mouse.touchpadGesture

        override fun onMouseEvent(event: MotionEvent) = mouse.touch(PointerEvent(event))

        override fun onMouseWheel(turn: Float) = mouse.wheel(turn)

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
