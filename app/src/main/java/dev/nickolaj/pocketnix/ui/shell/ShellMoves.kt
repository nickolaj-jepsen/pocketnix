package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind

/** What the shell does for a [ShellAction]. */
internal sealed interface ShellMove {
    data class Go(val to: Target) : ShellMove

    data class Overview(val open: Boolean) : ShellMove

    data object NewTerminal : ShellMove

    /** Asks window [key] to close. */
    data class Close(val key: WindowKey) : ShellMove

    data class Fullscreen(val key: WindowKey, val on: Boolean) : ShellMove
}

/** Null when there's nothing for [action] to act on now. */
internal fun shellMove(action: ShellAction, strip: Strip, overview: Boolean): ShellMove? = when (action) {
    ShellAction.PREVIOUS -> ShellMove.Go(Target.Step(-1))

    ShellAction.NEXT -> ShellMove.Go(Target.Step(1))

    ShellAction.OVERVIEW -> ShellMove.Overview(true)

    ShellAction.DOWN -> if (overview) ShellMove.Overview(false) else ShellMove.Go(Target.LastUsed)

    ShellAction.FIRST -> strip.target(strip.stops.first())?.let(ShellMove::Go)

    ShellAction.LAUNCHER -> ShellMove.Go(Target.Launcher)

    ShellAction.NEW_TERMINAL -> ShellMove.NewTerminal

    ShellAction.CLOSE -> strip.focusedKey?.let(ShellMove::Close)

    // Only a guest's window has a use for the whole screen, and a way back from it in its menu.
    ShellAction.FULLSCREEN -> strip.focusedKey?.takeIf { !overview && it.kind in GUEST_WINDOWS }?.let { ShellMove.Fullscreen(it, it !in strip.fullscreen) }
}

/** How to go to [at]; null when its column is gone, or all its windows are away. */
internal fun Strip.target(at: Focus): Target? = when (at) {
    Focus.Launcher -> Target.Launcher
    is Focus.On -> keyAt(at)?.let(Target::Window)
}

/** The window on page [at]; null for the launcher, and as [target]. */
internal fun Strip.keyAt(at: Focus): WindowKey? = (at as? Focus.On)?.let { f -> columns.firstOrNull { it.id == f.column }?.current?.key }

private val GUEST_WINDOWS = setOf(WindowKind.WINDOW, WindowKind.DESKTOP)
