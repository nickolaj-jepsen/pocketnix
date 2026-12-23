package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.ui.shell.Column
import dev.nickolaj.pocketnix.ui.shell.ColumnId
import dev.nickolaj.pocketnix.ui.shell.Focus
import dev.nickolaj.pocketnix.ui.shell.Place
import dev.nickolaj.pocketnix.ui.shell.Strip
import dev.nickolaj.pocketnix.ui.shell.Target
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What scripted control says of the shell's strip, and where it can send it. */
class ShellControlTest {
    private val fish = WindowKey("local", WindowKind.TERMINAL, "3")
    private val cube = WindowKey("local", WindowKind.WINDOW, "i-1/4")
    private val entries = listOf(fish to "fish", cube to "Cu\u001bbe").associate { (key, title) ->
        key to WindowEntry(key, "", "", title, Origin.User, page = object : FeatureContent {})
    }
    private val strip = Strip(
        "local",
        listOf(
            Column(ColumnId(1), listOf(Place(WindowKind.TERMINAL, "a1b2", fish))),
            Column(ColumnId(2), listOf(Place(WindowKind.WINDOW, "i-0/9", null))),
            Column(ColumnId(3), listOf(Place(WindowKind.WINDOW, "i-1/4", cube)))
        ),
        Focus.On(ColumnId(1)),
        held = true,
        unseen = setOf(cube),
        fullscreen = setOf(cube)
    )

    private fun assertJson(expected: String, actual: String) = assertEquals(JSONObject(expected).toString(), JSONObject(actual).toString())

    @Test
    fun theListingHasEveryWindowInOrderAndWhereTheFocusIs() = assertJson(
        """
        {"on":true,"host":"local","launcher":false,"held":true,"columns":[
          {"windows":[{"kind":"terminal","saved":"a1b2","live":true,"id":"3","title":"fish","focused":true,"unseen":false,"fullscreen":false}]},
          {"windows":[{"kind":"window","saved":"i-0/9","live":false}]},
          {"windows":[{"kind":"window","saved":"i-1/4","live":true,"id":"i-1/4","title":"Cube","focused":false,"unseen":true,"fullscreen":true}]}]}
        """,
        stripJson(strip, entries)
    )

    @Test
    fun aShellThatIsOffHasNoFocusAndNoWindows() {
        assertJson("""{"on":false,"host":"","launcher":false,"held":false,"columns":[]}""", stripJson(Strip(""), emptyMap()))
        assertEquals("shell on=false", stripLine(Strip("")))
    }

    @Test
    fun theDumpsLineNamesTheFocusAsTheCliTakesIt() {
        assertEquals("shell on=true host=local held=true columns=2 unseen=1 focus=3", stripLine(strip))
        assertTrue(stripLine(strip.copy(focus = Focus.Launcher)).endsWith(" focus=launcher"))
    }

    @Test
    fun aTargetIsALiveWindowsIdOrAPlaceToStepTo() {
        assertEquals(Target.Window(fish), stripTarget(strip, "3"))
        assertEquals(Target.Window(cube), stripTarget(strip, "i-1/4"))
        assertEquals(Target.Launcher, stripTarget(strip, "launcher"))
        assertEquals(Target.Step(1), stripTarget(strip, "next"))
        assertEquals(Target.Step(-1), stripTarget(strip, "previous"))
    }

    /** A guest's compositor chooses the first part of its windows' ids. */
    @Test
    fun aWindowIsReachedByItsIdAsPrinted() {
        val odd = WindowKey("local", WindowKind.WINDOW, "i\u001b-2/1")
        val strip = Strip("local", listOf(Column(ColumnId(1), listOf(Place(WindowKind.WINDOW, "i\u001b-2/1", odd)))), Focus.On(ColumnId(1)))
        assertTrue(stripLine(strip).endsWith(" focus=i-2/1"))
        assertEquals(Target.Window(odd), stripTarget(strip, "i-2/1"))
    }

    @Test
    fun aWindowThatIsAwayOrAStripThatIsOffIsNoTarget() {
        assertThrows(IllegalStateException::class.java) { stripTarget(strip, "i-0/9") }
        assertThrows(IllegalStateException::class.java) { stripTarget(Strip(""), "launcher") }
    }
}
