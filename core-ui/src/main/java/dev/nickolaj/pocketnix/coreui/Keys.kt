package dev.nickolaj.pocketnix.coreui

import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class Modifier { CTRL, ALT, SHIFT, FN }

/** What pressing a key does. */
sealed interface KeyAction {
    /** A key the terminal encodes itself (arrows, F-keys, …), sent as a key event. */
    data class Code(val keyCode: Int) : KeyAction

    /** Text typed as code points, with the active modifiers applied. */
    data class Text(val text: String) : KeyAction

    data class Toggle(val modifier: Modifier) : KeyAction
}

/** The module's extra-keys vocabulary: Termux's key names, [ARROWS], or a literal character. */
object ExtraKeys {
    /** Not a key: the bar draws it as a pad of the four arrow keys. */
    const val ARROWS = "ARROWS"

    private val codes = mapOf(
        "ESC" to KeyEvent.KEYCODE_ESCAPE,
        "TAB" to KeyEvent.KEYCODE_TAB,
        "HOME" to KeyEvent.KEYCODE_MOVE_HOME,
        "END" to KeyEvent.KEYCODE_MOVE_END,
        "PGUP" to KeyEvent.KEYCODE_PAGE_UP,
        "PGDN" to KeyEvent.KEYCODE_PAGE_DOWN,
        "INS" to KeyEvent.KEYCODE_INSERT,
        "DEL" to KeyEvent.KEYCODE_FORWARD_DEL,
        "BKSP" to KeyEvent.KEYCODE_DEL,
        "UP" to KeyEvent.KEYCODE_DPAD_UP,
        "DOWN" to KeyEvent.KEYCODE_DPAD_DOWN,
        "LEFT" to KeyEvent.KEYCODE_DPAD_LEFT,
        "RIGHT" to KeyEvent.KEYCODE_DPAD_RIGHT,
        "ENTER" to KeyEvent.KEYCODE_ENTER,
        "SPACE" to KeyEvent.KEYCODE_SPACE
    ) + (1..12).associate { "F$it" to KeyEvent.KEYCODE_F1 + it - 1 }

    private val aliases = mapOf(
        "ESCAPE" to "ESC",
        "CONTROL" to "CTRL",
        "SHFT" to "SHIFT",
        "FUNCTION" to "FN",
        "PAGEUP" to "PGUP",
        "PAGE_UP" to "PGUP",
        "PAGEDOWN" to "PGDN",
        "PAGE_DOWN" to "PGDN",
        "BACKSPACE" to "BKSP",
        "DELETE" to "DEL",
        "INSERT" to "INS",
        "RETURN" to "ENTER",
        "LT" to "LEFT",
        "RT" to "RIGHT",
        "DN" to "DOWN"
    )

    private val labels = mapOf(
        "UP" to "↑",
        "DOWN" to "↓",
        "LEFT" to "←",
        "RIGHT" to "→",
        "BKSP" to "⌫",
        "ENTER" to "⏎",
        "SPACE" to "␣"
    )

    /** [name] as this vocabulary spells it, for telling whether two are the same key. */
    internal fun canonical(name: String): String = name.uppercase().let { aliases[it] ?: it }

    /** The action for a key name; anything unknown is typed literally. */
    fun action(name: String): KeyAction {
        val n = canonical(name)
        codes[n]?.let { return KeyAction.Code(it) }
        Modifier.entries.firstOrNull { it.name == n }?.let { return KeyAction.Toggle(it) }
        return KeyAction.Text(name)
    }

    /** Whether [name] is the arrow pad rather than a key. */
    fun isArrows(name: String): Boolean = canonical(name) == ARROWS

    /** A named key's label is lowercase; a literal one is itself. */
    fun label(name: String): String {
        val n = canonical(name)
        return labels[n] ?: if (codes.containsKey(n) || Modifier.entries.any { it.name == n }) n.lowercase() else name
    }

    private val spokenNames = mapOf(
        "ESC" to "Escape",
        "CTRL" to "Control",
        "FN" to "Function",
        "PGUP" to "Page up",
        "PGDN" to "Page down",
        "INS" to "Insert",
        "DEL" to "Delete",
        "BKSP" to "Backspace"
    )

    /** What a screen reader says for a key: a named key in words, a literal one as itself. */
    fun spoken(name: String): String {
        val n = canonical(name)
        spokenNames[n]?.let { return it }
        return if (codes.containsKey(n) || Modifier.entries.any { it.name == n }) n.lowercase().replaceFirstChar(Char::uppercase) else name
    }
}

/**
 * Volume up held as Termux's "fn": with a letter it sends the key Termux
 * users know (W/A/S/D arrows, 1–0 F1–F10, …). Volume down is Ctrl.
 */
object FnKeys {
    private val codes = mapOf(
        'w' to KeyEvent.KEYCODE_DPAD_UP,
        'a' to KeyEvent.KEYCODE_DPAD_LEFT,
        's' to KeyEvent.KEYCODE_DPAD_DOWN,
        'd' to KeyEvent.KEYCODE_DPAD_RIGHT,
        'p' to KeyEvent.KEYCODE_PAGE_UP,
        'n' to KeyEvent.KEYCODE_PAGE_DOWN,
        't' to KeyEvent.KEYCODE_TAB,
        'i' to KeyEvent.KEYCODE_INSERT,
        'e' to KeyEvent.KEYCODE_ESCAPE,
        '0' to KeyEvent.KEYCODE_F10
    ) + ('1'..'9').associateWith { KeyEvent.KEYCODE_F1 + (it - '1') }

    private val text = mapOf(
        'h' to "~",
        'u' to "_",
        'l' to "|",
        // Ctrl+\ (SIGQUIT).
        '.' to "\u001c",
        // Alt+B/F/X: readline word motion and M-x.
        'b' to "\u001bb",
        'f' to "\u001bf",
        'x' to "\u001bx"
    )

    /** The action for [codePoint] typed with fn held, or null to type it unchanged. */
    fun action(codePoint: Int): KeyAction? {
        if (codePoint > 0xffff) return null
        val c = codePoint.toChar().lowercaseChar()
        codes[c]?.let { return KeyAction.Code(it) }
        text[c]?.let { return KeyAction.Text(it) }
        return null
    }
}

/**
 * The modifier keys. A tap arms a modifier for the next key, a second tap locks it, a third releases it. Holding one, on
 * the screen or as a volume key, holds its modifier for as long as it's down.
 */
class Modifiers {
    /** [HELD] for as long as something holds it down, unless it's [LOCKED] too. */
    enum class State { OFF, ONCE, LOCKED, HELD }

    /** What holds a modifier down, [PRESS] for a single key that goes with it. Each lets go of its own. */
    enum class Holder { VOLUME_KEY, TOUCH, PRESS }

    private val taps = Modifier.entries.associateWith { State.OFF }.toMutableMap()

    /** Whether a key was typed with it, for each that holds one down. */
    private val holds = HashMap<Pair<Modifier, Holder>, Boolean>()

    private val _states = MutableStateFlow(states())

    /** Every modifier's, for the keys to draw. */
    val states: StateFlow<Map<Modifier, State>> = _states.asStateFlow()

    private fun states(): Map<Modifier, State> = taps.mapValues { (m, tapped) -> if (tapped != State.LOCKED && isHeld(m)) State.HELD else tapped }

    private fun isHeld(m: Modifier) = holds.keys.any { it.first == m }

    private fun changed() {
        _states.value = states()
    }

    @Synchronized
    fun tap(m: Modifier) {
        taps[m] = when (taps.getValue(m)) {
            State.OFF -> State.ONCE
            State.ONCE -> State.LOCKED
            else -> State.OFF
        }
        changed()
    }

    @Synchronized
    fun hold(m: Modifier, by: Holder) {
        holds[m to by] = false
        changed()
    }

    /** Ends [by]'s [hold]; true when it still held [m] and no key was typed with it meanwhile, as in a tap. */
    @Synchronized
    fun letGo(m: Modifier, by: Holder): Boolean = (holds.remove(m to by) == false).also { changed() }

    /** Whether a key was typed while [by] held [m]. */
    @Synchronized
    fun chorded(m: Modifier, by: Holder): Boolean = holds[m to by] == true

    /** Lets go of held keys whose key-up will go elsewhere (a dialog, the lock screen took focus). */
    @Synchronized
    fun releaseHeld() {
        holds.clear()
        changed()
    }

    /** Whether [m] would apply to the next key, without using up a one-shot modifier. */
    @Synchronized
    fun active(m: Modifier): Boolean = isHeld(m) || taps.getValue(m) != State.OFF

    /** Whether [m] applies to the key being typed; a one-shot modifier is used up. */
    @Synchronized
    fun consume(m: Modifier): Boolean {
        val on = active(m)
        if (!on) return false
        for (h in holds.keys) if (h.first == m) holds[h] = true
        if (taps[m] == State.ONCE) taps[m] = State.OFF
        changed()
        return true
    }
}
