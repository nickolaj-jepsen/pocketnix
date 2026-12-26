package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey

/** What the shell does for a [ShellAction]. */
internal sealed interface ShellMove {
    data class Go(val to: Target) : ShellMove

    data class Overview(val open: Boolean) : ShellMove

    data object NewTerminal : ShellMove

    /** Asks window [key] to close. */
    data class Close(val key: WindowKey) : ShellMove

    data class Fullscreen(val key: WindowKey, val on: Boolean) : ShellMove

    data class Monitor(val key: WindowKey, val on: Boolean) : ShellMove

    /** Moves [delta] steps in the vertical host workspace stack (-1 = previous, +1 = next). */
    data class WorkspaceStep(val delta: Int) : ShellMove

    /** Opens the host switcher (page list with host chips, or hosts sheet). */
    data object Hosts : ShellMove
}

/**
 * Null when there's nothing for [action] to act on now. One for a window acts on [typing], the window outside the strip that
 * the keys go to, and without one on the strip's page in front.
 */
internal fun shellMove(action: ShellAction, strip: Strip, overview: Boolean, entries: Map<WindowKey, WindowEntry> = emptyMap(), typing: WindowKey? = null): ShellMove? = when (action) {
    ShellAction.PREVIOUS -> ShellMove.Go(Target.Step(-1))

    ShellAction.NEXT -> ShellMove.Go(Target.Step(1))

    ShellAction.OVERVIEW -> ShellMove.Overview(true)

    ShellAction.DOWN -> if (overview) ShellMove.Overview(false) else ShellMove.Go(Target.LastUsed)

    ShellAction.FIRST -> strip.target(strip.stops.first())?.let(ShellMove::Go)

    ShellAction.LAUNCHER -> ShellMove.Go(Target.Launcher)

    ShellAction.NEW_TERMINAL -> ShellMove.NewTerminal

    ShellAction.CLOSE -> (typing ?: strip.focusedKey)?.let(ShellMove::Close)

    // Only windows that declare fullscreen support can toggle it.
    ShellAction.FULLSCREEN -> (typing ?: strip.inFront(overview))?.let(entries::get)?.takeIf { it.setFullscreen != null }?.let {
        ShellMove.Fullscreen(it.key, !(it.fullscreen ?: (it.key in strip.fullscreen)))
    }

    ShellAction.MONITOR -> (typing ?: strip.inFront(overview))?.let(entries::get)?.takeIf { it.setOnMonitor != null }?.let { ShellMove.Monitor(it.key, !it.onMonitor) }

    ShellAction.WORKSPACE_PREV -> ShellMove.WorkspaceStep(-1)

    ShellAction.WORKSPACE_NEXT -> ShellMove.WorkspaceStep(1)

    ShellAction.HOSTS -> ShellMove.Hosts
}

/** The overview shows many pages, and none of them is in front. */
internal fun Strip.inFront(overview: Boolean): WindowKey? = focusedKey.takeIf { !overview }

/** How to go to [at]; null when its column is gone, or all its windows are away. */
fun Strip.target(at: Focus): Target? = when (at) {
    Focus.Launcher -> Target.Launcher
    is Focus.On -> keyAt(at)?.let(Target::Window)
}

/** The window on page [at]; null for the launcher, and as [target]. */
internal fun Strip.keyAt(at: Focus): WindowKey? = (at as? Focus.On)?.let { f -> columns.firstOrNull { it.id == f.column }?.current?.key }
