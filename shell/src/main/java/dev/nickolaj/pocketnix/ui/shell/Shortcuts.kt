package dev.nickolaj.pocketnix.ui.shell

import android.view.KeyEvent
import dev.nickolaj.pocketnix.core.KeyTaker
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey

/**
 * What [KeyTaker] asks of the shell: finds its shortcuts among the keys and calls [move] for each, with the modifiers let go of
 * first. [refocus] comes before a key that the page in front is to get.
 */
internal class Shortcuts(
    private val strip: () -> Strip,
    private val overview: () -> Boolean,
    private val entries: () -> Map<WindowKey, WindowEntry>,
    private val refocus: () -> Unit,
    private val move: (ShellMove) -> Unit
) {
    private val keys = ShellKeys(SHELL_MODIFIERS)
    private val held = HeldKeys()

    /** [KeyTaker.key], with the event as its parts. */
    fun key(action: Int, code: Int, scanCode: Int, repeat: Boolean, metaState: Int, window: WindowKey?, release: (KeyUp) -> Unit): Boolean {
        val down = action == KeyEvent.ACTION_DOWN
        if (!down && action != KeyEvent.ACTION_UP) return false
        return when (val r = keys.key(code, down, repeat, modifiersOf(metaState))) {
            KeyResult.Pass -> {
                held.passed(code, scanCode, down)
                if (window == null) refocus()
                false
            }

            KeyResult.Swallow -> true

            is KeyResult.Act -> {
                held.release(r.release, metaState).forEach(release)
                shellMove(r.action, strip(), overview(), entries(), window)?.let(move)
                true
            }
        }
    }
}
