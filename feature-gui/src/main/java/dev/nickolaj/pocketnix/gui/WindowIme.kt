package dev.nickolaj.pocketnix.gui

import android.graphics.Matrix
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.SurroundingText
import android.view.inputmethod.TextAttribute
import androidx.annotation.VisibleForTesting
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.ExtraKeys
import dev.nickolaj.pocketnix.coreui.FnKeys
import dev.nickolaj.pocketnix.coreui.KeyAction
import dev.nickolaj.pocketnix.coreui.Modifier
import dev.nickolaj.pocketnix.coreui.Modifiers
import java.lang.ref.WeakReference

/**
 * A window's phone keyboard (docs/gui.md, Input): the InputConnection
 * Android's IME types into. While the window's client has a text input
 * focused, it follows that text input's state and sends `ime` edits;
 * otherwise committed text is typed as keys. It also takes the keyboard
 * button, virtual keyboards' key events and the app's own keys. Main
 * thread only.
 */
internal class WindowIme(
    private val view: View,
    private val window: Int,
    private val session: WindowSession,
    private val input: WindowInput,
    private val zoom: Zoom,
    /** Whether the window shows in [view], so the IME can place things at its text cursor. */
    private val anchored: Boolean = true,
    /** Whether the window may take the view focus, and show or hide the keyboard ([WindowKeyboard]). */
    mayType: () -> Boolean = { true },
    /** Whether the host still shows the window: no connection of a dismissed host's types into it. */
    private val bound: () -> Boolean = { true },
    private val imm: InputMethodManager = view.context.getSystemService(InputMethodManager::class.java),
    private val timer: Timer = MainTimer("window ${window.u}: keyboard")
) {
    private val model = TextInputModel()

    /** The app's own keys' modifiers. */
    val modifiers = Modifiers()

    /** Something is typed into the window. */
    var onTyped: () -> Unit = {}

    // This window's text input, or NONE.
    private var state = TextInputState.NONE

    // Each InputConnection is for one generation: one made before a restart edits nothing.
    private var generation = 0

    // The connection is due a restart, once the view's window has the focus.
    private var stale = false
    private val restartLate = Runnable {
        if (stale) {
            settle()
            restart()
        }
    }
    private var batch = 0

    // The window the keyboard was shown in, for a hide after the view left it. Weak, as a monitor's trackpad outlives its activity.
    private var insets = WeakReference<WindowInsetsController>(null)

    private val keyboard = WindowKeyboard(
        object : WindowKeyboard.Phone {
            override val up get() = view.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
            override val windowFocused get() = view.hasWindowFocus()
            override fun focusView() {
                if (!view.isFocused) view.requestFocus()
            }

            override fun show() {
                insets = WeakReference(view.windowInsetsController)
                imm.showSoftInput(view, 0)
            }

            override fun hide() {
                if (view.isAttachedToWindow) imm.hideSoftInputFromWindow(view.windowToken, 0) else insets.get()?.hide(WindowInsets.Type.ime())
            }

            override fun post(delayMs: Long, block: () -> Unit) {
                timer.schedule(delayMs, Runnable(block))
            }
        },
        mayType
    )
    private var extractToken = -1
    private var monitorCursor = false
    private var reported = IntArray(4) { -2 }
    private val resync = Runnable { resync() }

    // --- The compositor's text input ---

    /** A `text-input` for any window: this one's session starting, changing or ending. */
    fun textInput(s: TextInputState) {
        if (s.active && s.window == window) {
            if (s.session != state.session || !state.active) {
                state = s
                timer.cancel(resync)
                model.reset(if (s.text != null) TextInputModel.Target.CLIENT else TextInputModel.Target.BLIND, s)
                restart()
                keyboard.sessionStarted()
            } else {
                state = s
                when (model.client(s)) {
                    TextInputModel.Agreement.AGREES -> timer.cancel(resync)

                    TextInputModel.Agreement.CAUGHT_UP -> {
                        timer.cancel(resync)
                        // An open batch flushes as it ends.
                        if (batch == 0) flush()
                    }

                    TextInputModel.Agreement.COMPLETED -> {
                        timer.cancel(resync)
                        report()
                    }

                    TextInputModel.Agreement.AHEAD -> {}

                    TextInputModel.Agreement.DISAGREES -> resyncLater()

                    TextInputModel.Agreement.ANSWERED -> {
                        timer.cancel(resync)
                        resync()
                    }
                }
                cursorAnchor()
            }
        } else if (state.active) {
            state = TextInputState.NONE
            timer.cancel(resync)
            model.reset(TextInputModel.Target.KEYS)
            restart()
            keyboard.sessionEnded()
        }
    }

    /** The client's text differs from the copy's for longer than a commit's round trip, or may: it's asked, and then its own wins. */
    private fun resync() {
        if (model.asks) {
            send(listOf(model.ask()))
            timer.schedule(RESYNC_MS - ASK_MS, resync)
            return
        }
        val fixed = model.resync()
        if (fixed == null) {
            // No state showed the keys a held edit waits for, but they've landed by now.
            if (model.held) flush(hold = false)
            return
        }
        val (ops, startOver) = fixed
        send(ops)
        if (startOver) restart() else report()
    }

    private fun resyncLater() {
        timer.cancel(resync)
        timer.schedule(if (model.asks) ASK_MS else RESYNC_MS, resync)
    }

    /** A key, a touch or a button goes to the client that may move its cursor, or change its text. */
    private fun unpredicted() {
        model.unpredicted()
        if (model.asks) resyncLater()
    }

    /**
     * Has the IME start over on the text as it is now, which loses the key being
     * pressed on the phone's keyboard: only where [report] won't do. Without the window's focus
     * Android would end the connection and make no other, which loses hardware keys
     * too, so until the focus is back the old connection types into the new text.
     */
    private fun restart() {
        batch = 0
        reported = IntArray(4) { -2 }
        stale = !view.hasWindowFocus()
        if (stale) return report()
        generation++
        imm.restartInput(view)
    }

    // --- The keyboard button ---

    /**
     * Opens the phone keyboard, on any window, or hides it when it's up.
     * From a menu, whose popup holds window focus, it happens once focus
     * is back.
     */
    fun toggleKeyboard() = keyboard.toggle()

    /** The keyboard went away, by any means. */
    fun keyboardHidden() = keyboard.hidden()

    /** See [WindowKeyboard.dismissed]. */
    fun keyboardDismissed() = keyboard.dismissed()

    /** The window gained or lost Android's window focus: call it before the guest hears. */
    fun windowFocus(focused: Boolean) {
        if (!focused && model.composing) {
            // The client's text input goes with the focus, and a preedit with that. The IME can't be told till it's back.
            settle()
            stale = true
        }
        // While focus listeners run, the IMM may not serve the view yet.
        if (focused && stale) timer.schedule(0, restartLate)
        keyboard.windowFocus(focused, inSession = state.active)
    }

    /** The window's page in the shell gained or lost the strip's focus: call it before the guest hears. */
    fun pageFocus(focused: Boolean) {
        if (!focused) settle()
        keyboard.pageFocus(focused)
    }

    /**
     * A touch or a mouse button goes down on the window: call it before the guest
     * hears. Where it lands the client may leave the field, or move its cursor, and
     * GTK 4 and Qt drop a preedit then.
     */
    fun touched() {
        settle()
        unpredicted()
        keyboard.touched()
    }

    /** What was [touched] is up: only then is it a click, which may move the cursor again. */
    fun lifted() = unpredicted()

    // --- Keys ---

    /**
     * A key event for the window. A virtual keyboard's printable keys are
     * typed as text, its other keys tapped; a hardware keyboard's go
     * through [input] as they are, once the composing text is committed.
     * True when it went to the guest.
     */
    fun key(e: KeyEvent): Boolean {
        if (e.deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD) {
            if (e.isSystem && e.keyCode != KeyEvent.KEYCODE_MENU) return false
            // As the one that Android makes of a mouse's Forward button.
            if (EvdevKeys.code(e.keyCode, e.scanCode, virtual = false) == 0) return false
            if (e.action == KeyEvent.ACTION_DOWN) {
                settle()
                unpredicted()
                onTyped()
            }
            session.typedOn(e.deviceId)
            return input.key(e)
        }
        return virtualKey(e)
    }

    private fun virtualKey(e: KeyEvent): Boolean {
        if (e.isSystem) return false
        if (e.action == KeyEvent.ACTION_MULTIPLE && e.keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            e.characters?.let { type(it, 0) }
            return true
        }
        val c = e.getUnicodeChar(e.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK).inv())
        return virtualKey(e.keyCode, c, e.action == KeyEvent.ACTION_DOWN, e.metaState)
    }

    /** A virtual keyboard's key by its Android key code, [char] being the character it types, or 0. */
    @VisibleForTesting
    internal fun virtualKey(keyCode: Int, char: Int, down: Boolean, metaState: Int): Boolean {
        val printable = char != 0 && char and KeyCharacterMap.COMBINING_ACCENT == 0 && !Character.isISOControl(char)
        if (!printable && EvdevKeys.code(keyCode, 0, true) == 0) return false
        // Clients repeat nothing they're typed, and a tap is down and up at once.
        if (!down) return true
        // The key it goes with has it in its meta state; a tap of its own can open a menu.
        if (EvdevKeys.isModifier(keyCode)) return true
        val mods = EvdevKeys.mods(metaState) and (GuiWire.MOD_CTRL or GuiWire.MOD_ALT or GuiWire.MOD_LOGO)
        if (printable) {
            type(String(Character.toChars(char)), mods)
        } else {
            press(keyCode, mods)
        }
        return true
    }

    /** One extra key, or its swipe-up popup, by name. */
    fun extraKey(name: String) = guard("window ${window.u}: extra key $name") {
        when (val a = ExtraKeys.action(name)) {
            is KeyAction.Toggle -> modifiers.tap(a.modifier)

            is KeyAction.Code -> press(a.keyCode, consumeModifiers())

            is KeyAction.Text -> {
                val fn = modifiers.consume(Modifier.FN)
                val cp = a.text.codePointAt(0)
                when (val f = if (fn && a.text.codePointCount(0, a.text.length) == 1) FnKeys.action(cp) else null) {
                    is KeyAction.Code -> press(f.keyCode, consumeModifiers())
                    is KeyAction.Text -> type(f.text, 0)
                    else -> type(a.text, 0)
                }
            }
        }
    }

    /** The [modifiers]' Ctrl, Alt and Shift as MOD_* bits, a one-shot one used up. */
    private fun consumeModifiers(): Int {
        var m = 0
        if (modifiers.consume(Modifier.CTRL)) m = m or GuiWire.MOD_CTRL
        if (modifiers.consume(Modifier.ALT)) m = m or GuiWire.MOD_ALT
        if (modifiers.consume(Modifier.SHIFT)) m = m or GuiWire.MOD_SHIFT
        return m
    }

    /**
     * Text from a key, or from the IME while one of the [modifiers] is on, as
     * the terminal takes it: Fn maps the first character (FnKeys); with Ctrl
     * or Alt (the event's [mods], or the [modifiers]') it's a key combination;
     * else an edit like the IME's own, upper-cased by Shift.
     */
    private fun type(text: String, mods: Int) {
        if (text.isEmpty() || !modifiers.consume(Modifier.FN)) return typeText(text, mods)
        val first = text.offsetByCodePoints(0, 1)
        when (val f = FnKeys.action(text.codePointAt(0))) {
            is KeyAction.Code -> press(f.keyCode, mods or consumeModifiers())
            is KeyAction.Text -> typeText(f.text, mods)
            else -> typeText(text.substring(0, first), mods)
        }
        if (first < text.length) typeText(text.substring(first), mods)
    }

    private fun typeText(text: String, mods: Int) {
        onTyped()
        var m = mods
        if (modifiers.active(Modifier.CTRL) || modifiers.active(Modifier.ALT)) {
            m = m or consumeModifiers()
        }
        if (m and (GuiWire.MOD_CTRL or GuiWire.MOD_ALT or GuiWire.MOD_LOGO) != 0) {
            settle()
            unpredicted()
            // The keysym's level gives Shift: Ctrl+Shift+C is Ctrl with "C".
            input.type(if (m and GuiWire.MOD_SHIFT != 0) text.uppercase() else text, m and GuiWire.MOD_SHIFT.inv())
            return
        }
        model.finishComposingText()
        model.commitText(shifted(text), 1)
        flush()
    }

    /** [text] with the [modifiers]' Shift: its first character upper-cased, or all of it while Shift is locked or held. */
    private fun shifted(text: String): String {
        if (text.isEmpty() || !modifiers.consume(Modifier.SHIFT)) return text
        if (modifiers.active(Modifier.SHIFT)) return text.uppercase()
        val first = text.offsetByCodePoints(0, 1)
        return text.substring(0, first).uppercase() + text.substring(first)
    }

    /** A non-printing key (an Android key code) as a tap, the composing text committed first. */
    private fun press(keyCode: Int, mods: Int) {
        settle()
        val code = EvdevKeys.code(keyCode, 0, true)
        if (code == 0) return
        val predicted = mods == 0
        when {
            predicted && keyCode == KeyEvent.KEYCODE_DEL -> model.deleteKey(forward = false)
            predicted && keyCode == KeyEvent.KEYCODE_FORWARD_DEL -> model.deleteKey(forward = true)
            predicted && keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> model.moveKey(right = false)
            predicted && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> model.moveKey(right = true)
            keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER -> model.newLine()
            else -> model.unpredicted()
        }
        if (model.asks) resyncLater()
        input.tap(code, 1, mods)
        onTyped()
        report()
    }

    /** Commits the composing text and sends whatever is pending, before a key or a touch that acts where it stands. */
    private fun settle() {
        model.finishComposingText()
        // The key that follows can't wait with a held edit, and mustn't overtake it.
        flush(hold = false)
    }

    // --- The InputConnection ---

    /** For [view]'s onCreateInputConnection. */
    fun connect(out: EditorInfo): InputConnection {
        if (stale) {
            // The new connection knows nothing of what the old one composes.
            settle()
            stale = false
            generation++
        }
        val s = state
        if (s.active) {
            val (type, options) = editorType(s.purpose, s.hints)
            out.inputType = type
            out.imeOptions = options or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        } else {
            // No text field: what's typed becomes keys at once, so no suggestions to compose.
            out.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            out.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION or
                EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        out.initialSelStart = model.selectionStart
        out.initialSelEnd = model.selectionEnd
        out.setInitialSurroundingText(model.text)
        return Connection(generation)
    }

    private fun flush(hold: Boolean = true) {
        val was = model.held
        val ops = model.flush(hold)
        send(ops)
        // What the client disagreed about is from before these edits: it has a round trip to answer them.
        if ((model.held && !was) || (model.disagrees && ops.any { it is TextInputModel.Op.Edit })) resyncLater()
        report()
    }

    private fun send(ops: List<TextInputModel.Op>) {
        for (op in ops) {
            when (op) {
                is TextInputModel.Op.Edit -> if (state.active) {
                    val serial = session.nextImeSerial()
                    model.lastSerial = serial
                    session.send(Gui.ime(state.session, serial, op.edit))
                }

                is TextInputModel.Op.Type -> input.type(op.text)

                is TextInputModel.Op.Key -> input.tap(op.key, op.count, op.mods)
            }
        }
    }

    /** Tells the IME where the selection and composing text are, as an editor does after every change. */
    private fun report() {
        val now = intArrayOf(model.selectionStart, model.selectionEnd, model.composeStart, model.composeEnd)
        if (!now.contentEquals(reported)) {
            reported = now
            imm.updateSelection(view, now[0], now[1], now[2], now[3])
            cursorAnchor()
        }
        if (extractToken >= 0) imm.updateExtractedText(view, extractToken, extracted())
    }

    private fun extracted(): ExtractedText = ExtractedText().apply {
        text = model.text
        startOffset = 0
        partialStartOffset = -1
        partialEndOffset = -1
        selectionStart = model.selectionStart
        selectionEnd = model.selectionEnd
        flags = if ("multiline" in state.hints) 0 else ExtractedText.FLAG_SINGLE_LINE
    }

    /** The cursor's place on screen, for an IME that asked to follow it. */
    private fun cursorAnchor() {
        if (!monitorCursor) return
        val b = CursorAnchorInfo.Builder()
            .setSelectionRange(model.selectionStart, model.selectionEnd)
        if (model.composing) b.setComposingText(model.composeStart, model.text.substring(model.composeStart, model.composeEnd))
        state.cursorRect?.let { r ->
            val left = zoom.x + r.x * zoom.scale
            val top = zoom.y + r.y * zoom.scale
            val bottom = zoom.y + (r.y + r.height) * zoom.scale
            b.setInsertionMarkerLocation(left, top, bottom, bottom, CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION)
        }
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        b.setMatrix(Matrix().apply { setTranslate(loc[0].toFloat(), loc[1].toFloat()) })
        imm.updateCursorAnchorInfo(view, b.build())
    }

    fun release() {
        // The next surface's IME knows nothing of the word being composed.
        guard("window ${window.u}: last edit") { settle() }
        timer.cancel(resync)
        timer.cancel(restartLate)
        keyboard.release()
        generation++
    }

    /**
     * One IME connection. Every edit goes to the model, and the client
     * hears of it once the outermost batch ends; a connection from before a
     * restart does nothing, nor does one of a view that lost the window.
     */
    private inner class Connection(private val gen: Int) : BaseInputConnection(view, true) {
        private val live: Boolean get() = gen == generation && bound()

        private inline fun edit(what: String, typed: Boolean = true, block: () -> Unit): Boolean {
            if (!live) return false
            guard("window ${window.u}: ime $what") {
                if (typed) onTyped()
                block()
                if (batch == 0) flush()
            }
            return true
        }

        override fun beginBatchEdit(): Boolean {
            if (!live) return false
            batch++
            return true
        }

        override fun endBatchEdit(): Boolean {
            if (!live) return false
            if (batch > 0 && --batch == 0) guard("window ${window.u}: ime batch") { flush() }
            return batch > 0
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean = edit("commit") {
            val t = text?.toString().orEmpty()
            when {
                // Return in a single-line field is its action; in any field it's what a keyboard's Return does.
                t == "\n" -> press(KeyEvent.KEYCODE_ENTER, consumeModifiers())

                latched() -> typeLatched(t)

                else -> model.commitText(t, newCursorPosition)
            }
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean = commitText(text, newCursorPosition)

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean = edit("compose") {
            val t = text?.toString().orEmpty()
            if (latched()) {
                // The new character only: what the IME composed before it is committed as it was.
                val old = if (model.composing) model.text.substring(model.composeStart, model.composeEnd) else ""
                typeLatched(if (t.startsWith(old)) t.substring(old.length) else t)
            } else {
                model.setComposingText(t, newCursorPosition)
            }
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean = setComposingText(text, newCursorPosition)

        override fun setComposingRegion(start: Int, end: Int): Boolean = edit("region", typed = false) { model.setComposingRegion(start, end) }

        override fun setComposingRegion(start: Int, end: Int, textAttribute: TextAttribute?): Boolean = setComposingRegion(start, end)

        // Keyboards call it as they hide, too.
        override fun finishComposingText(): Boolean = edit("finish", typed = false) { model.finishComposingText() }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = edit("delete") { model.deleteSurroundingText(beforeLength, afterLength) }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean = edit("delete") { model.deleteSurroundingTextInCodePoints(beforeLength, afterLength) }

        override fun setSelection(start: Int, end: Int): Boolean {
            var ok = false
            edit("select") { ok = model.setSelection(start, end) }
            return ok
        }

        override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
            var ok = false
            edit("replace") { ok = model.replaceText(start, end, text, newCursorPosition) }
            return ok
        }

        override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? = if (live) model.textBeforeCursor(length) else null

        override fun getTextAfterCursor(length: Int, flags: Int): CharSequence? = if (live) model.textAfterCursor(length) else null

        override fun getSelectedText(flags: Int): CharSequence? = if (live) model.selectedText() else null

        override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): SurroundingText? {
            if (!live) return null
            return guard("window ${window.u}: surrounding text", null) {
                val before = model.textBeforeCursor(beforeLength)
                val after = model.textAfterCursor(afterLength)
                val start = model.selectionStart - before.length
                val t = model.text.substring(start, model.selectionEnd + after.length)
                SurroundingText(t, model.selectionStart - start, model.selectionEnd - start, start)
            }
        }

        override fun getCursorCapsMode(reqModes: Int): Int = if (live) guard("window ${window.u}: caps mode", 0) { TextUtils.getCapsMode(model.text, model.selectionStart, reqModes) } else 0

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
            if (!live) return null
            if (flags and GET_EXTRACTED_TEXT_MONITOR != 0) extractToken = request?.token ?: -1
            return extracted()
        }

        override fun getEditable() = null

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (!live) return false
            guard("window ${window.u}: ime key") { if (handedBack(event.deviceId, event.scanCode)) key(event) else virtualKey(event) }
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            if (!live) return false
            guard("window ${window.u}: ime action") { press(KeyEvent.KEYCODE_ENTER, 0) }
            return true
        }

        override fun performContextMenuAction(id: Int): Boolean {
            if (!live) return false
            val key = when (id) {
                android.R.id.selectAll -> KEY_A
                android.R.id.cut -> KEY_X
                android.R.id.copy -> KEY_C
                android.R.id.paste -> KEY_V
                else -> return false
            }
            guard("window ${window.u}: ime menu action") {
                settle()
                unpredicted()
                input.tap(key, 1, GuiWire.MOD_CTRL)
                onTyped()
            }
            return true
        }

        override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean {
            if (!live || !anchored) return false
            monitorCursor = cursorUpdateMode and InputConnection.CURSOR_UPDATE_MONITOR != 0
            if (cursorUpdateMode and InputConnection.CURSOR_UPDATE_IMMEDIATE != 0) {
                val was = monitorCursor
                monitorCursor = true
                guard("window ${window.u}: cursor anchor") { cursorAnchor() }
                monitorCursor = was
            }
            return true
        }

        override fun commitCompletion(text: CompletionInfo?): Boolean = text?.text?.let { commitText(it, 1) } ?: false

        override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean = live

        override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = false

        override fun clearMetaKeyStates(states: Int): Boolean = live

        override fun closeConnection() {
            if (live) guard("window ${window.u}: ime close") { settle() }
            batch = 0
            super.closeConnection()
        }

        /** Whether one of the [modifiers] is on for the next character. */
        private fun latched(): Boolean = Modifier.entries.any(modifiers::active)

        /** Text typed with the latched [modifiers] (see [type]), and no composing text left behind. */
        private fun typeLatched(t: String) {
            settle()
            type(t, 0)
            // The IME still composes what it thinks it typed: tell it there's no composing text.
            reported = IntArray(4) { -2 }
        }
    }

    companion object {
        // Longer than a client's round trip for an edit, so a commit that crossed one isn't taken for a change.
        private const val RESYNC_MS = 200L

        // Of RESYNC_MS, how long a client that disagrees has before it's asked.
        private const val ASK_MS = 60L

        private const val KEY_A = 30
        private const val KEY_X = 45
        private const val KEY_C = 46
        private const val KEY_V = 47

        /**
         * Whether a key that an input method sends is a hardware keyboard's, handed back unused. One of its own names the
         * virtual keyboard, though Gboard's have a scan code. Without a scan code a key has no place on the guest's keyboard.
         */
        fun handedBack(deviceId: Int, scanCode: Int): Boolean = deviceId != KeyCharacterMap.VIRTUAL_KEYBOARD && scanCode != 0

        /** EditorInfo's inputType and imeOptions for a text input's content purpose and hints. */
        fun editorType(purpose: String, hints: Set<String>): Pair<Int, Int> {
            var type = when (purpose) {
                "digits" -> InputType.TYPE_CLASS_NUMBER

                "number" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED

                "pin" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD

                "phone" -> InputType.TYPE_CLASS_PHONE

                "date" -> InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE

                "time" -> InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME

                "datetime" -> InputType.TYPE_CLASS_DATETIME

                "url" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI

                "email" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS

                "name" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME

                "password" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD

                // A terminal takes keys as typed: no suggestions to compose.
                "terminal" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

                else -> InputType.TYPE_CLASS_TEXT
            }
            var options = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            if (type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT) {
                if ("hidden-text" in hints && purpose != "password") {
                    type = type and InputType.TYPE_MASK_VARIATION.inv() or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                if ("spellcheck" in hints) type = type or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
                if ("completion" in hints) type = type or InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE
                when {
                    "uppercase" in hints -> type = type or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                    "titlecase" in hints -> type = type or InputType.TYPE_TEXT_FLAG_CAP_WORDS
                    "auto-capitalization" in hints -> type = type or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                }
                if ("multiline" in hints) type = type or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                if ("sensitive-data" in hints) type = type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            if ("sensitive-data" in hints || "hidden-text" in hints) options = options or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            if ("latin" in hints) options = options or EditorInfo.IME_FLAG_FORCE_ASCII
            return type to options
        }
    }
}
