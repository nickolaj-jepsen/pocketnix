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
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.coreui.ExtraKeys
import dev.nickolaj.pocketnix.coreui.FnKeys
import dev.nickolaj.pocketnix.coreui.KeyAction
import dev.nickolaj.pocketnix.coreui.Modifier
import dev.nickolaj.pocketnix.coreui.Modifiers

/**
 * One view that shows a tab, in a [TerminalSurface] per engine: feeds it extra keys
 * and the state of [modifiers], which other controllers may share.
 */
internal class TerminalController(
    private val context: Context,
    private val tabs: Tabs,
    private val settings: TerminalSettings,
    val modifiers: Modifiers,
    /** Whether it starts out [active]. */
    active: Boolean = true,
    private val onModifiersChanged: () -> Unit
) {
    private var container: FrameLayout? = null
    private val surfaces = HashMap<TerminalEngine, TerminalSurface>()
    private var typeface: Typeface? = null

    /** The one showing. */
    private var surface: TerminalSurface? = null

    /** Whether the view is on screen, as [TerminalSurfaces.setVisible]. */
    var visible = true
        set(on) {
            field = on
            surface?.let { tabs.surfaces.setVisible(it, on) }
        }

    /** Whether the view is the one the person works in. Otherwise it takes neither the view focus nor keys, and leaves the keyboard alone. */
    var active = active
        set(on) {
            // Told again, it mustn't let go of a key held in another view, which shares [modifiers].
            if (field == on) return
            field = on
            container?.descendantFocusability = focusability()
            if (!on) {
                releaseHeld()
                keyboardAwaitsWindow = false
            }
        }

    // Android ignores a keyboard asked for while a menu still has the window focus.
    private var keyboardAwaitsWindow = false

    /** Whether the view keeps the screen on while it shows. */
    var keepScreenOn = settings.keepScreenOn
        set(on) {
            field = on
            container?.keepScreenOn = on
        }

    /** The view all the surfaces are in, while there is one. */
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

    /** See [TerminalSurface.Client.drawn]. */
    var onDrawn: () -> Unit = {}

    /** The text selected when More… was chosen, until [clearStoredSelection]. */
    fun storedSelection(): String? = surface?.storedSelection

    fun clearStoredSelection() {
        surface?.clearStoredSelection()
    }

    /** See [TerminalSurface.clearSelection]. */
    fun clearSelection(): Boolean = surface?.clearSelection() == true

    private val client = Client()

    fun create(): View = Container().also { frame ->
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
            if (!hasWindowFocus) releaseHeld()
            if (hasWindowFocus && keyboardAwaitsWindow) post { guard("the awaited keyboard") { showKeyboard() } }
        }

        // The view focus stays here until something else takes it.
        override fun dispatchKeyEvent(event: KeyEvent): Boolean = active && super.dispatchKeyEvent(event)
    }

    // A surface's view takes time and memory, so an engine no tab has shown has none.
    private fun surfaceFor(engine: TerminalEngine): TerminalSurface? {
        surfaces[engine]?.let { return it }
        val frame = container ?: return null
        return engine.surface(context, client).also { s ->
            s.setTextSize(textSize)
            typeface?.let(s::setTypeface)
            val v = s.view
            v.isFocusable = true
            v.isFocusableInTouchMode = true
            // It would grey the whole terminal while a hardware keyboard is used.
            v.defaultFocusHighlightEnabled = false
            v.setOnFocusChangeListener { _, focused -> if (!focused) releaseHeld() }
            v.visibility = View.GONE
            frame.addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            surfaces[engine] = s
        }
    }

    /** Detaches the view, which [Tabs] outlives along with the activity it belongs to. */
    fun release() {
        for (s in surfaces.values) guard("detaching the terminal") { tabs.surfaces.detach(s) }
        view?.removeCallbacks(applyTextSize)
        if (textSizePending) saveTextSize()
        surface = null
        surfaces.clear()
        container = null
    }

    private fun releaseHeld() {
        modifiers.releaseHeld()
        onModifiersChanged()
    }

    // A size change reflows the whole scrollback: apply a pinch's at most every [TEXT_SIZE_DELAY_MS].
    private var textSizePending = false
    private val applyTextSize = Runnable {
        guard("the text size") {
            saveTextSize()
            surfaces.values.forEach { it.setTextSize(textSize) }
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
        surfaces.values.forEach { it.setTextSize(px) }
    }

    /** Gives the shown tab the view focus. */
    fun focus() {
        surface?.view?.requestFocus()
    }

    /** Shows [tab], which leaves any other controller's view, and with [focus] gives it the keys. */
    fun show(tab: Tab, focus: Boolean = true) {
        val s = surfaceFor(tab.engine) ?: return
        if (surface !== s) {
            surface?.let {
                it.view.visibility = View.GONE
                tabs.surfaces.setVisible(it, false)
            }
            s.view.visibility = View.VISIBLE
            surface = s
        }
        tabs.surfaces.attach(s, tab.model)
        tabs.surfaces.redraw(tab.model)
        tabs.surfaces.setVisible(s, visible)
        // Otherwise a hardware keyboard types into whichever button was last focused.
        if (focus) focus()
    }

    fun setTypeface(t: Typeface?) {
        val shown = t ?: Typeface.MONOSPACE
        typeface = shown
        surfaces.values.forEach { it.setTypeface(shown) }
    }

    fun redraw() {
        surface?.view?.invalidate()
    }

    /** Sends one extra key (or its swipe-up popup) as if typed. */
    fun press(key: String) {
        val s = surface ?: return
        when (val a = ExtraKeys.action(key)) {
            is KeyAction.Toggle -> {
                modifiers.tap(a.modifier)
                onModifiersChanged()
                return
            }

            is KeyAction.Code -> s.typeKey(a.keyCode)

            is KeyAction.Text -> a.text.codePoints().forEach(s::typeCodePoint)
        }
        onModifiersChanged()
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

    /** Opens the keyboard for the terminal, once its window has the focus. */
    fun showKeyboard() {
        if (!active) return
        val v = surface?.view ?: return
        v.requestFocus()
        keyboardAwaitsWindow = !v.hasWindowFocus()
        if (!keyboardAwaitsWindow) context.getSystemService(InputMethodManager::class.java)?.showSoftInput(v, 0)
    }

    /**
     * Types [text] into the current tab as a paste (bracketed when the app
     * asked); [submit] presses Enter. False when no running session took it.
     */
    fun paste(text: String, submit: Boolean): Boolean = surface?.model?.paste(text, submit) == true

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
                KeyEvent.KEYCODE_VOLUME_DOWN -> modifiers.hold(Modifier.CTRL, true)

                KeyEvent.KEYCODE_VOLUME_UP -> modifiers.hold(Modifier.FN, true)

                KeyEvent.KEYCODE_ENTER -> {
                    // "[Process completed - press Enter]" closes the tab.
                    val model = surface?.model
                    val tab = tabs.all().firstOrNull { it.model === model }
                    if (tab != null && !tab.model.running && tab.kind != Tab.Kind.Console) {
                        tabs.close(tab.id)
                        return true
                    }
                    return false
                }

                else -> return false
            }
            return true
        }

        override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> modifiers.hold(Modifier.CTRL, false)
                KeyEvent.KEYCODE_VOLUME_UP -> modifiers.hold(Modifier.FN, false)
                else -> return false
            }
            return true
        }

        override fun onContextMenu(x: Float, y: Float) = this@TerminalController.onContextMenu(x, y)

        override fun copy(text: String) = context.copyToClipboard(text)

        override fun pasteRequested() {
            surface?.model?.let(tabs::pasteClipboard)
        }

        // The view uses up one-shot modifiers; the key bar must show that.
        override fun readModifier(modifier: Modifier): Boolean {
            val wasOn = modifiers.state(modifier) != Modifiers.State.OFF
            return modifiers.consume(modifier).also { if (wasOn) onModifiersChanged() }
        }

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
            onModifiersChanged()
            return true
        }
    }

    private companion object {
        const val DEFAULT_TEXT_DP = 12
        const val MIN_TEXT_PX = 12
        const val MAX_TEXT_PX = 96
        const val TEXT_SIZE_DELAY_MS = 150L
    }
}
