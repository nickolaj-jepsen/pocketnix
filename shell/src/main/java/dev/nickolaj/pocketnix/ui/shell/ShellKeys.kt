package dev.nickolaj.pocketnix.ui.shell

enum class Modifier { CTRL, ALT, SHIFT, META }

enum class ShellAction {
    PREVIOUS,
    NEXT,
    OVERVIEW,

    /** Closes the overview; without one, goes to the last used window. */
    DOWN,
    FIRST,
    LAUNCHER,
    NEW_TERMINAL,
    CLOSE,
    FULLSCREEN,

    /** Moves the window to the monitor, or back. */
    MONITOR,

    /** Switches to the previous host workspace (up in the vertical stack). */
    WORKSPACE_PREV,

    /** Switches to the next host workspace (down in the vertical stack). */
    WORKSPACE_NEXT,

    /** Opens the host switcher / page list. */
    HOSTS
}

sealed interface KeyResult {
    /** The key is the focused page's. */
    data object Pass : KeyResult

    /** The key is the shell's, and asks for nothing. */
    data object Swallow : KeyResult

    /** The focused page is first told that [release] went up: it saw them go down, and the action may take the focus from it. */
    data class Act(val action: ShellAction, val release: Set<Modifier>) : KeyResult
}

/** Finds the shell's keys among a hardware keyboard's: those pressed with exactly [modifiers]. None are when it's empty. */
class ShellKeys(private val modifiers: Set<Modifier>) {
    private val taken = HashSet<Int>()

    /** A key with the [code] of an Android `KeyEvent`; [pressed] are the modifiers down with it. Whoever got its press gets its release. */
    fun key(code: Int, down: Boolean, repeat: Boolean, pressed: Set<Modifier>): KeyResult {
        if (!down) return if (taken.remove(code)) KeyResult.Swallow else KeyResult.Pass
        if (repeat) {
            return when {
                code !in taken -> KeyResult.Pass
                ACTIONS[code] in REPEATING && pressed == modifiers -> act(code)
                else -> KeyResult.Swallow
            }
        }
        if (modifiers.isEmpty() || pressed != modifiers || code !in ACTIONS) {
            taken -= code
            return KeyResult.Pass
        }
        taken += code
        return act(code)
    }

    private fun act(code: Int) = ACTIONS[code]?.let { KeyResult.Act(it, modifiers) } ?: KeyResult.Swallow

    private companion object {
        // `KeyEvent.KEYCODE_*`.
        val ACTIONS = mapOf(
            21 to ShellAction.PREVIOUS,
            22 to ShellAction.NEXT,
            19 to ShellAction.OVERVIEW,
            20 to ShellAction.DOWN,
            122 to ShellAction.FIRST,
            123 to ShellAction.LAUNCHER,
            66 to ShellAction.NEW_TERMINAL,
            160 to ShellAction.NEW_TERMINAL,
            51 to ShellAction.CLOSE,
            34 to ShellAction.FULLSCREEN,
            41 to ShellAction.MONITOR,
            92 to ShellAction.WORKSPACE_PREV,
            93 to ShellAction.WORKSPACE_NEXT,
            35 to ShellAction.HOSTS
        )
        val REPEATING = setOf(ShellAction.PREVIOUS, ShellAction.NEXT, ShellAction.WORKSPACE_PREV, ShellAction.WORKSPACE_NEXT)
    }
}
