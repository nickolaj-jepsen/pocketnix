package dev.nickolaj.pocketnix.terminal

import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.TextAttribute

/** The terminal a phone's keyboard types into. */
internal interface TypedInto {
    /** False while no terminal shows: what's typed then is dropped. */
    val attached: Boolean

    /** Types [text] character by character, with the modifiers. */
    fun type(text: String)

    /** Types Android key [keyCode], with the modifiers, though the keyboard may still be composing. */
    fun key(keyCode: Int)

    fun paste(text: String)

    /** Types [text] as it is, without the modifiers. */
    fun write(text: String)
}

/**
 * What a phone's keyboard types, in the order it does. The text it is composing shows nowhere and waits in [held], until
 * the keyboard commits it, or something comes that it has to be there for.
 */
internal class KeyboardText(private val terminal: TypedInto, private val held: Held, private val deadKeys: DeadKeys) {
    /** The text the connection holds for the keyboard. */
    interface Held {
        /** Empties it. */
        fun take(): String

        /** Tells the keyboard that the [length] characters it was composing aren't its own any more. */
        fun tellTaken(length: Int)
    }

    /** What's [held] is final. */
    fun commit() = send(held.take())

    /** Types what is still being composed, ahead of a key or a paste. */
    fun settle() {
        val text = held.take()
        if (text.isEmpty()) return
        held.tellTaken(text.length)
        send(text)
    }

    /** The keyboard deletes [count] characters before what's [held], which stays. */
    fun delete(count: Int) = repeat(count) { terminal.key(KeyEvent.KEYCODE_DEL) }

    private fun send(text: String) {
        if (text.isEmpty() || !terminal.attached) return
        deadKeys.settle()
        if (Paste.isPasted(text)) terminal.paste(text) else terminal.type(text.replace("\r\n", "\n"))
    }
}

/** The connection a phone's keyboard gets from [view], whichever engine's it is, to type into [terminal]. */
internal class TerminalKeyboard(
    private val view: View,
    private val terminal: TypedInto,
    /** The keyboard's own Paste. */
    private val pasteClipboard: () -> Unit
) {
    private val deadKeys = DeadKeys(KeyCharacterMap::getDeadChar, terminal::write)
    private var connection: Connection? = null

    /** For [view]'s onCreateInputConnection. */
    fun connect(): InputConnection = Connection().also { connection = it }

    /** See [TerminalSurface.settle]. */
    fun settle() {
        settleText()
        deadKeys.settle()
    }

    /** See [KeyboardText.settle]. */
    fun settleText() {
        connection?.text?.settle()
    }

    /** See [DeadKeys.press]; [event]'s key types [char]. */
    fun onAccent(event: KeyEvent, char: Int, shortcut: Boolean): Boolean = deadKeys.press(char, event.keyCode == KeyEvent.KEYCODE_DEL, shortcut, event.repeatCount > 0)

    private inner class Connection :
        BaseInputConnection(view, true),
        KeyboardText.Held {
        val text = KeyboardText(terminal, this, deadKeys)

        override fun take(): String {
            val held = editable ?: return ""
            removeComposingSpans(held)
            return held.toString().also { held.clear() }
        }

        // Not restartInput, which loses the key being pressed on the phone's keyboard.
        override fun tellTaken(length: Int) {
            val imm = view.context.getSystemService(InputMethodManager::class.java) ?: return
            // The manager passes on only what differs from what it was told last, and nothing told it of the composing.
            imm.updateSelection(view, length, length, 0, length)
            imm.updateSelection(view, 0, 0, -1, -1)
        }

        override fun finishComposingText(): Boolean {
            super.finishComposingText()
            text.commit()
            return true
        }

        override fun commitText(committed: CharSequence?, newCursorPosition: Int): Boolean {
            super.commitText(committed, newCursorPosition)
            text.commit()
            return true
        }

        override fun replaceText(start: Int, end: Int, replacement: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean {
            super.replaceText(start, end, replacement, newCursorPosition, textAttribute)
            text.commit()
            return true
        }

        // The keyboard sees no text after the cursor, so it has none to delete there. Samsung's asks for more than one
        // before it with its spell check on.
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            text.delete(beforeLength)
            return super.deleteSurroundingText(beforeLength, afterLength)
        }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
            text.delete(beforeLength)
            return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
        }

        // The base class posts the key, which text committed after it would overtake. A shortcut goes that way still: it may
        // be the shell's.
        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.isSystem || event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return super.sendKeyEvent(event)
            view.dispatchKeyEvent(event)
            return true
        }

        override fun performContextMenuAction(id: Int): Boolean {
            if (id != android.R.id.paste && id != android.R.id.pasteAsPlainText) return super.performContextMenuAction(id)
            pasteClipboard()
            return true
        }
    }
}

/** Whether key [keyCode] only changes what others type. */
internal fun isModifier(keyCode: Int): Boolean = KeyEvent.isModifierKey(keyCode) || keyCode == KeyEvent.KEYCODE_CAPS_LOCK || keyCode == KeyEvent.KEYCODE_SCROLL_LOCK
