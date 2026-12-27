package dev.nickolaj.pocketnix.terminal

import android.graphics.Typeface
import android.view.KeyEvent
import android.view.View
import dev.nickolaj.pocketnix.coreui.Modifier

/**
 * One reusable view that draws the [attach]ed model and takes its input, on the
 * main thread. It belongs to the screen, and models outlive it. Its engine's
 * models only ([TerminalEngine]).
 */
interface TerminalSurface {
    val view: View

    /** The model shown, null before the first [attach] and after a [detach]. */
    val model: TerminalModel?

    /** Shows [model], sized to the view once that has a size; through [TerminalSurfaces.attach], so that no other surface has it. */
    fun attach(model: TerminalModel)

    /** Lets go of the model, which neither gets this view's input or size nor is drawn by it any more; the view is blank. */
    fun detach()

    /** The attached model's text changed. */
    fun screenChanged()

    /** Sets the text size in pixels, which can resize the model. */
    fun setTextSize(px: Int)

    /** Sets the typeface, which can resize the model. */
    fun setTypeface(typeface: Typeface)

    /** Types what still waits to be: what the phone's keyboard is composing, and a dead key's accent. What is typed next follows it. */
    fun settle()

    /** Types Android key [keyCode] as if pressed, modifiers and [Client] included. */
    fun typeKey(keyCode: Int)

    /** Types [codePoint] as the soft keyboard would. */
    fun typeCodePoint(codePoint: Int)

    /** The OSC 8 link at view-relative pixels, or null. */
    fun hyperlinkAt(x: Float, y: Float): String?

    /** The text selected when the context menu was asked for, until [clearStoredSelection]. */
    val storedSelection: String?

    fun clearStoredSelection()

    /** Ends the selection being made, without copying it; false when there was none. */
    fun clearSelection(): Boolean

    /**
     * Selects from one cell to another, inclusive, as dragging the handles would,
     * and takes the selection's Copy, through [Client.copy], which ends it. Rows
     * count from the first on screen, scrollback's being negative, as
     * [TerminalModel.hyperlinks]' do. Answers the text, or null with nothing copied
     * when the view has no size yet or a row isn't there.
     */
    fun select(startRow: Int, startColumn: Int, endRow: Int, endColumn: Int): String?

    /** Whether [jumpToPrompt] can move: the engine keeps the prompts a shell marks with OSC 133. */
    val jumpsToPrompts: Boolean

    /** Brings the prompt [delta] prompts back (negative) or on to the top of the view; nothing without marks. */
    fun jumpToPrompt(delta: Int)

    /** What the screen answers for the view. */
    interface Client {
        /** The attached model was drawn, on screen or into a picture. */
        fun drawn()

        /** A pinch by [scale]: returns the scale still to apply, 1 once it took effect. */
        fun onScale(scale: Float): Float

        /**
         * A tap at view-relative pixels, outside a selection, whether or not the program also got it as a click
         * ([TerminalModel.mouseTracking]). The second of a double tap is none, and an engine may leave out one that only
         * stopped a fling.
         */
        fun onTap(x: Float, y: Float)

        /** A key before the terminal sees it; true if it's been used. */
        fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean

        /** As [onKeyDown]. */
        fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean

        /** The context menu is wanted at view-relative pixels: More… on a selection, or a right-click. */
        fun onContextMenu(x: Float, y: Float)

        /** The user copied [text] from the surface. */
        fun copy(text: String)

        /** The user asked to paste, in the surface; never from guest output. */
        fun pasteRequested()

        /** Whether [modifier] applies to the key being typed, using it up if it's one-shot. */
        fun readModifier(modifier: Modifier): Boolean

        /** Whether the next [onCodePoint] may combine with Fn, which that call uses up. */
        fun fnActive(): Boolean

        /** A code point before the terminal sees it; true if it's been used. */
        fun onCodePoint(codePoint: Int, ctrlDown: Boolean): Boolean
    }
}
