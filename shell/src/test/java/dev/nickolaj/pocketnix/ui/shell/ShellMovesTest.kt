package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** On a strip of terminal 1, one that's away, and window i-1/4, which has the focus. */
class ShellMovesTest {
    private val terminal = WindowKey("local", WindowKind.TERMINAL, "1")
    private val window = WindowKey("local", WindowKind.WINDOW, "i-1/4")
    private val strip = Strip(
        "local",
        listOf(
            Column(ColumnId(1), listOf(Place(WindowKind.TERMINAL, "a", terminal))),
            Column(ColumnId(2), listOf(Place(WindowKind.TERMINAL, "b", null))),
            Column(ColumnId(3), listOf(Place(WindowKind.WINDOW, "i-1/4", window)))
        ),
        Focus.On(ColumnId(3))
    )
    private val onTerminal = strip.copy(focus = Focus.On(ColumnId(1)))
    private val onLauncher = strip.copy(focus = Focus.Launcher)

    private val entries = mapOf(
        window to entry()
    )

    private fun entry(onMonitor: Boolean = false, fullscreen: Boolean? = null, setOnMonitor: ((Boolean) -> Unit)? = {}) = WindowEntry(window, "i-1/4", "", "w", Origin.User, page = object : FeatureContent {}, setFullscreen = {}, onMonitor = onMonitor, setOnMonitor = setOnMonitor, fullscreen = fullscreen)

    private fun move(action: ShellAction, on: Strip = strip, overview: Boolean = false, of: Map<WindowKey, WindowEntry> = entries, typing: WindowKey? = null) = shellMove(action, on, overview, of, typing)

    @Test
    fun theArrowsMoveOnePage() {
        assertEquals(ShellMove.Go(Target.Step(-1)), move(ShellAction.PREVIOUS))
        assertEquals(ShellMove.Go(Target.Step(1)), move(ShellAction.NEXT))
    }

    @Test
    fun downClosesTheOverviewOrGoesBackToTheLastWindow() {
        assertEquals(ShellMove.Overview(true), move(ShellAction.OVERVIEW))
        assertEquals(ShellMove.Overview(false), move(ShellAction.DOWN, overview = true))
        assertEquals(ShellMove.Go(Target.LastUsed), move(ShellAction.DOWN))
    }

    @Test
    fun theEndsAreTheFirstWindowAndTheLauncher() {
        assertEquals(ShellMove.Go(Target.Window(terminal)), move(ShellAction.FIRST))
        assertEquals("an empty strip's first page", ShellMove.Go(Target.Launcher), move(ShellAction.FIRST, Strip("local")))
        assertEquals(ShellMove.Go(Target.Launcher), move(ShellAction.LAUNCHER))
    }

    @Test
    fun aNewTerminalOpensFromAnywhere() {
        assertEquals(ShellMove.NewTerminal, move(ShellAction.NEW_TERMINAL, onLauncher))
    }

    @Test
    fun closeIsForTheFocusedWindow() {
        assertEquals(ShellMove.Close(window), move(ShellAction.CLOSE))
        assertNull(move(ShellAction.CLOSE, onLauncher))
    }

    @Test
    fun fullScreenIsForAGuestWindowInFrontAndGoesOnAndOff() {
        assertEquals(ShellMove.Fullscreen(window, true), move(ShellAction.FULLSCREEN))
        assertEquals(ShellMove.Fullscreen(window, false), move(ShellAction.FULLSCREEN, strip.copy(fullscreen = setOf(window))))
        assertNull(move(ShellAction.FULLSCREEN, onTerminal))
        assertNull(move(ShellAction.FULLSCREEN, onLauncher))
        assertNull(move(ShellAction.FULLSCREEN, overview = true))
    }

    @Test
    fun theWindowInFrontGoesToTheMonitorAndBack() {
        assertEquals(ShellMove.Monitor(window, true), move(ShellAction.MONITOR))
        assertEquals(ShellMove.Monitor(window, false), move(ShellAction.MONITOR, of = mapOf(window to entry(onMonitor = true))))
        assertNull("no monitor", move(ShellAction.MONITOR, of = mapOf(window to entry(setOnMonitor = null))))
        assertNull(move(ShellAction.MONITOR, onTerminal))
        assertNull(move(ShellAction.MONITOR, onLauncher))
        assertNull(move(ShellAction.MONITOR, overview = true))
    }

    @Test
    fun aWindowOnTheMonitorIsFullScreenWithoutTheStripKnowing() {
        assertEquals(ShellMove.Fullscreen(window, false), move(ShellAction.FULLSCREEN, of = mapOf(window to entry(onMonitor = true, fullscreen = true))))
        assertEquals(ShellMove.Fullscreen(window, true), move(ShellAction.FULLSCREEN, of = mapOf(window to entry(onMonitor = true, fullscreen = false))))
    }

    @Test
    fun keysToAWindowElsewhereActOnThatOne() {
        val docked = mapOf(window to entry(onMonitor = true))
        for (front in listOf(onTerminal, onLauncher)) {
            assertEquals(ShellMove.Monitor(window, false), move(ShellAction.MONITOR, front, of = docked, typing = window))
            assertEquals(ShellMove.Close(window), move(ShellAction.CLOSE, front, of = docked, typing = window))
            assertEquals(ShellMove.Fullscreen(window, true), move(ShellAction.FULLSCREEN, front, of = docked, typing = window))
        }
        assertEquals("the overview is the strip's", ShellMove.Monitor(window, false), move(ShellAction.MONITOR, overview = true, of = docked, typing = window))
        assertEquals("the strip moves as ever", ShellMove.Go(Target.Step(1)), move(ShellAction.NEXT, onTerminal, of = docked, typing = window))
    }

    @Test
    fun aPageThatIsGoneIsNoTarget() {
        assertEquals(Target.Window(window), strip.target(Focus.On(ColumnId(3))))
        assertEquals(Target.Launcher, strip.target(Focus.Launcher))
        assertNull("away", strip.target(Focus.On(ColumnId(2))))
        assertNull(strip.target(Focus.On(ColumnId(9))))
    }
}
