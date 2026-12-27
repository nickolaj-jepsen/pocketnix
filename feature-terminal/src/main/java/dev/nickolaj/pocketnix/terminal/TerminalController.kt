package dev.nickolaj.pocketnix.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.annotation.VisibleForTesting
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.ExtraKeys
import dev.nickolaj.pocketnix.coreui.FnKeys
import dev.nickolaj.pocketnix.coreui.KeyAction
import dev.nickolaj.pocketnix.coreui.Modifier
import dev.nickolaj.pocketnix.coreui.Modifiers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One view that shows a tab, always of the same engine: feeds it extra keys
 * and the state of [modifiers], which other controllers may share.
 */
internal class TerminalController(
    private val context: Context,
    private val tabs: Tabs,
    private val settings: TerminalSettings,
    val modifiers: Modifiers
) {
    private var container: FrameLayout? = null
    private var typeface: Typeface? = null

    /** Made with the first tab, whose engine it is; null before that. */
    private var surface: TerminalSurface? = null

    /** Whether the view is on screen, as [TerminalSurfaces.setVisible]. */
    var visible = false
        set(on) {
            field = on
            surface?.let { tabs.surfaces.setVisible(it, on) }
        }

    /** Whether the view is the one the person works in. Otherwise it takes neither the view focus nor keys, and leaves the keyboard alone. */
    var active = false
        set(on) {
            // Told again, it mustn't let go of a key held in another view, which shares [modifiers].
            if (field == on) return
            field = on
            container?.descendantFocusability = focusability()
            if (!on) {
                modifiers.releaseHeld()
                keyboardAwaitsWindow = false
            }
        }

    // Android ignores a keyboard asked for while a menu still has the window focus.
    private var keyboardAwaitsWindow = false

    // The Enter still held was for an ended tab: its repeats aren't for the program that a reopen brings back.
    private var enterUsed = false

    /** Whether the view keeps the screen on while it shows. */
    var keepScreenOn = false
        set(on) {
            field = on
            container?.keepScreenOn = on
        }

    /** The view the surface is in, while there is one. */
    val view: View? get() = container

    /** The model the view has; null before the first [show], and once another view took it. */
    val model: TerminalModel? get() = surface?.model

    private var textSize = settings.textSize.takeIf { it > 0 }
        ?: (DEFAULT_TEXT_DP * context.resources.displayMetrics.density).toInt()

    /** Opens a link the user tapped. */
    var onOpenLink: (String) -> Unit = {}

    /** The terminal's context menu is wanted at view-relative pixels: More… on a selection, or a right-click. */
    var onContextMenu: (x: Float, y: Float) -> Unit = { _, _ -> }

    /** The user changed the text size, to these pixels. */
    var onTextSize: (px: Int) -> Unit = {}

    /** Enter in ended tab [id][Tab.id], whose session the agent may still hold: the person wants it back. */
    var onReopen: (id: Int) -> Unit = {}

    /** Takes the keyboard that [showKeyboard] opens for a text field beside the terminal; false to leave it to the terminal. */
    var takesKeyboard: () -> Boolean = { false }

    /** See [TerminalSurface.Client.drawn]. */
    var onDrawn: () -> Unit = {}

    /** Enter, or its key repeating, before the terminal sees it; true if an ended tab used it. */
    @VisibleForTesting
    fun enter(repeated: Boolean): Boolean {
        if (!repeated) enterUsed = false
        if (enterUsed) return true
        val model = surface?.model
        val tab = tabs.all().firstOrNull { it.model === model }
        if (tab == null || tab.model.running || tab.kind == Tab.Kind.Console) return false
        enterUsed = true
        // Held since before the tab ended, it was meant for the program.
        if (repeated) return true
        // "[Process completed - press Enter]" closes the tab. A lost one's program may still run, and closing would end it.
        if (tab.session?.canContinue == true) onReopen(tab.id) else tabs.close(tab.id)
        return true
    }

    /** The text selected when More… was chosen, until [clearStoredSelection]. */
    fun storedSelection(): String? = surface?.storedSelection

    fun clearStoredSelection() {
        surface?.clearStoredSelection()
    }

    /** See [TerminalSurface.clearSelection]. */
    fun clearSelection(): Boolean = surface?.clearSelection() == true

    private val client = Client()

    /** The view, for its parent to clip: the surface fills what it can reach with the colour its program set. */
    fun create(): View = Container().also { frame ->
        frame.clipChildren = false
        frame.keepScreenOn = keepScreenOn
        frame.descendantFocusability = focusability()
        container = frame
    }

    // Blocked at the frame, as the engines' views ask for the focus themselves at a touch.
    private fun focusability() = if (active) ViewGroup.FOCUS_BEFORE_DESCENDANTS else ViewGroup.FOCUS_BLOCK_DESCENDANTS

    // Not a listener on the window, which would keep every released controller for as long as the window lives.
    @SuppressLint("ViewConstructor")
    private inner class Container : FrameLayout(context) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            // A held volume key's key-up goes wherever focus went (a dialog, the lock screen).
            if (!hasWindowFocus) modifiers.releaseHeld()
            if (hasWindowFocus && keyboardAwaitsWindow) post { guard("the awaited keyboard") { showKeyboard() } }
        }

        // The view focus stays here until something else takes it.
        override fun dispatchKeyEvent(event: KeyEvent): Boolean = active && super.dispatchKeyEvent(event)
    }

    private fun makeSurface(engine: TerminalEngine): TerminalSurface? {
        val frame = container ?: return null
        return engine.surface(context, client).also { s ->
            s.setTextSize(textSize)
            typeface?.let(s::setTypeface)
            val v = s.view
            v.isFocusable = true
            v.isFocusableInTouchMode = true
            // It would grey the whole terminal while a hardware keyboard is used.
            v.defaultFocusHighlightEnabled = false
            v.setOnFocusChangeListener { _, focused -> if (!focused) modifiers.releaseHeld() }
            frame.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            surface = s
        }
    }

    /** Detaches the view, which [Tabs] outlives along with the activity it belongs to. */
    fun release() {
        surface?.let { guard("detaching the terminal") { tabs.surfaces.detach(it) } }
        view?.removeCallbacks(applyTextSize)
        if (textSizePending) saveTextSize()
        surface = null
        container = null
    }

    // A size change reflows the whole scrollback: apply a pinch's at most every [TEXT_SIZE_DELAY_MS].
    private var textSizePending = false
    private val applyTextSize = Runnable {
        guard("the text size") {
            saveTextSize()
            surface?.setTextSize(textSize)
        }
    }

    private fun saveTextSize() {
        textSizePending = false
        settings.textSize = textSize
        onTextSize(textSize)
    }

    /** Takes over the text size set in another view. */
    fun setTextSize(px: Int) {
        if (px == textSize && !textSizePending) return
        view?.removeCallbacks(applyTextSize)
        textSizePending = false
        textSize = px
        surface?.setTextSize(px)
    }

    /** Gives the shown tab the view focus, without which a hardware keyboard types into whichever button was last focused. */
    fun focus() {
        surface?.view?.requestFocus()
    }

    /** Shows [tab], which leaves any other controller's view. */
    fun show(tab: Tab) {
        val s = surface ?: makeSurface(tab.engine) ?: return
        tabs.surfaces.attach(s, tab.model)
        tabs.surfaces.redraw(tab.model)
        tabs.surfaces.setVisible(s, visible)
    }

    fun setTypeface(t: Typeface?) {
        val shown = t ?: Typeface.MONOSPACE
        typeface = shown
        surface?.setTypeface(shown)
    }

    fun redraw() {
        surface?.view?.invalidate()
    }

    /** Sends the key with [ExtraKeys]' name [key] as if typed. */
    fun press(key: String) {
        val s = surface ?: return
        // Ahead of a modifier too, which is for what comes after it.
        s.settle()
        when (val a = ExtraKeys.action(key)) {
            is KeyAction.Toggle -> {
                modifiers.tap(a.modifier)
                return
            }

            is KeyAction.Code -> s.typeKey(a.keyCode)

            is KeyAction.Text -> a.text.codePoints().forEach { s.typeCodePoint(if (modifiers.consume(Modifier.SHIFT)) Character.toUpperCase(it) else it) }
        }
    }

    /** Opens the phone keyboard on the current tab, or hides it when it's up. */
    fun toggleKeyboard() {
        if (!active) return
        val v = surface?.view ?: return
        val imm = context.getSystemService(InputMethodManager::class.java) ?: return
        if (v.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) {
            imm.hideSoftInputFromWindow(v.windowToken, 0)
        } else {
            showKeyboard()
        }
    }

    /** Opens the keyboard for the terminal, or what [takesKeyboard], once the window has the focus. */
    fun showKeyboard() {
        if (!active) return
        val v = surface?.view ?: return
        val taken = takesKeyboard()
        if (!taken) v.requestFocus()
        keyboardAwaitsWindow = !v.hasWindowFocus()
        if (!keyboardAwaitsWindow && !taken) context.getSystemService(InputMethodManager::class.java)?.showSoftInput(v, 0)
    }

    /** Returns once the window has the focus, which a menu has until it's gone from the screen, or after [limitMs]. */
    suspend fun awaitWindow(limitMs: Long = WINDOW_MS) {
        withTimeoutOrNull(limitMs) { while (surface?.view?.hasWindowFocus() == false) delay(WINDOW_POLL_MS) }
    }

    /**
     * Types [text] into the current tab as a paste (bracketed when the app
     * asked); [submit] presses Enter. False when no running session took it.
     */
    fun paste(text: String, submit: Boolean): Boolean {
        val s = surface ?: return false
        s.settle()
        return s.model?.paste(text, submit) == true
    }

    /** Whether the current tab's engine offers [jumpToPrompt]. */
    val jumpsToPrompts: Boolean get() = surface?.jumpsToPrompts == true

    /** See [TerminalSurface.jumpToPrompt]. */
    fun jumpToPrompt(delta: Int) {
        surface?.jumpToPrompt(delta)
    }

    private inner class Client : TerminalSurface.Client {
        override fun drawn() = onDrawn()

        override fun onScale(scale: Float): Float {
            if (scale < 0.9f || scale > 1.1f) {
                val px = (textSize * scale).toInt().coerceIn(MIN_TEXT_PX, MAX_TEXT_PX)
                if (px != textSize) {
                    textSize = px
                    val v = view
                    if (v != null && !textSizePending) {
                        textSizePending = true
                        v.postDelayed(applyTextSize, TEXT_SIZE_DELAY_MS)
                    }
                }
                return 1.0f
            }
            return scale
        }

        override fun onTap(x: Float, y: Float) = guard("terminal tap") {
            val s = surface ?: return@guard
            when (val action = tapAction(s.hyperlinkAt(x, y), s.model?.mouseTracking == true)) {
                is TapAction.Open -> onOpenLink(action.url)

                TapAction.Keyboard -> if (active) {
                    s.view.requestFocus()
                    context.getSystemService(InputMethodManager::class.java)?.showSoftInput(s.view, 0)
                }
            }
        }

        override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
            when (keyCode) {
                // Held volume keys are modifiers: down is Ctrl, up is Termux's fn.
                KeyEvent.KEYCODE_VOLUME_DOWN -> modifiers.hold(Modifier.CTRL, Modifiers.Holder.VOLUME_KEY)

                KeyEvent.KEYCODE_VOLUME_UP -> modifiers.hold(Modifier.FN, Modifiers.Holder.VOLUME_KEY)

                KeyEvent.KEYCODE_ENTER -> return enter(repeated = event.repeatCount > 0)

                else -> return false
            }
            return true
        }

        override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> modifiers.letGo(Modifier.CTRL, Modifiers.Holder.VOLUME_KEY)
                KeyEvent.KEYCODE_VOLUME_UP -> modifiers.letGo(Modifier.FN, Modifiers.Holder.VOLUME_KEY)
                else -> return false
            }
            return true
        }

        override fun onContextMenu(x: Float, y: Float) = this@TerminalController.onContextMenu(x, y)

        override fun copy(text: String) = context.copyToClipboard(text)

        override fun pasteRequested() {
            val s = surface ?: return
            s.settle()
            s.model?.let(tabs::pasteClipboard)
        }

        override fun readModifier(modifier: Modifier): Boolean = modifiers.consume(modifier)

        // Consumed in onCodePoint, where the fn combination is decided.
        override fun fnActive() = modifiers.active(Modifier.FN)

        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean): Boolean {
            if (!readModifier(Modifier.FN)) return false
            val action = FnKeys.action(codePoint) ?: return false
            val model = surface?.model ?: return true
            when (action) {
                is KeyAction.Code -> model.key(action.keyCode)
                is KeyAction.Text -> model.write(action.text)
                is KeyAction.Toggle -> {}
            }
            return true
        }
    }

    private companion object {
        const val DEFAULT_TEXT_DP = 12
        const val MIN_TEXT_PX = 12
        const val MAX_TEXT_PX = 96
        const val TEXT_SIZE_DELAY_MS = 150L
        const val WINDOW_MS = 500L
        const val WINDOW_POLL_MS = 16L
    }
}
