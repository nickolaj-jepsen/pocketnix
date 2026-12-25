package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind.CONSOLE
import dev.nickolaj.pocketnix.core.WindowKind.DESKTOP
import dev.nickolaj.pocketnix.core.WindowKind.TERMINAL
import dev.nickolaj.pocketnix.core.WindowKind.WINDOW
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StripFileTest {
    private val dir = Files.createTempDirectory("strip-file").toFile()
    private val file = StripFile(dir)

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private val json = """{"version":1,"focused":1,"columns":[
        {"width":"full","mode":"stack","focused":0,"windows":[{"kind":"terminal","id":"a1b2"}]},
        {"width":"full","mode":"stack","focused":1,"windows":[{"kind":"window","id":"x/7"},{"kind":"desktop","id":"desktop"}]}]}"""
    private val strip = SavedStrip(
        listOf(
            SavedColumn(listOf(SavedWindow(TERMINAL, "a1b2"))),
            SavedColumn(listOf(SavedWindow(WINDOW, "x/7"), SavedWindow(DESKTOP, "desktop")), focused = 1)
        ),
        focused = 1
    )

    private fun terminals(vararg ids: String) = ids.map { SavedColumn(listOf(SavedWindow(TERMINAL, it))) }

    /** Comparable: a JSONObject is only equal to itself. */
    private fun plain(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().associateWith { plain(v.opt(it)) }
        is JSONArray -> List(v.length()) { plain(v.opt(it)) }
        else -> v
    }

    private fun column(windows: String) = StripFile.parse("""{"version":1,"columns":[{"windows":[$windows]}]}""")

    @Test
    fun aStripIsReadFromTheVersionOneFormat() {
        assertEquals(strip, StripFile.parse(json))
    }

    @Test
    fun aStripIsWrittenInTheVersionOneFormat() {
        assertEquals(plain(JSONObject(json)), plain(JSONObject(StripFile.format(strip))))
    }

    @Test
    fun theLauncherInFrontIsNoFocusedColumn() {
        val s = SavedStrip(terminals("a"))
        assertEquals(false, JSONObject(StripFile.format(s)).has("focused"))
        assertEquals(s, StripFile.parse(StripFile.format(s)))
    }

    @Test
    fun aWrittenStripIsReadBack() {
        file.write(strip)
        assertEquals(strip, file.read())
        file.write(SavedStrip())
        assertEquals(SavedStrip(), file.read())
        assertEquals(listOf("shell.json"), dir.list()?.toList())
    }

    @Test
    fun aGuestsDirectoryIsMadeWhenItIsMissing() {
        val nested = StripFile(File(dir, "guests/desk"))
        nested.write(strip)
        assertEquals(strip, nested.read())
    }

    @Test
    fun aStripThatCannotBeWrittenIsAnIOException() {
        val blocked = File(dir, "file").apply { writeText("") }
        assertThrows(IOException::class.java) { StripFile(blocked).write(strip) }
    }

    @Test
    fun aMissingFileIsNoStrip() {
        assertNull(file.read())
    }

    @Test
    fun aTruncatedFileIsNoStrip() {
        File(dir, "shell.json").writeText(json.dropLast(10))
        assertNull(file.read())
    }

    @Test
    fun anotherVersionIsNoStrip() {
        assertNull(StripFile.parse(json.replace("\"version\":1", "\"version\":2")))
        assertNull(StripFile.parse("""{"columns":[]}"""))
    }

    @Test
    fun anOversizedFileIsNoStrip() {
        File(dir, "shell.json").writeText(json + " ".repeat(256 * 1024))
        assertNull(file.read())
    }

    @Test
    fun anOverlongIdIsLeftOut() {
        val s = column("""{"kind":"terminal","id":"${"x".repeat(257)}"},{"kind":"terminal","id":"${"y".repeat(256)}"}""")
        assertEquals(listOf("y".repeat(256)), s?.columns?.single()?.windows?.map { it.id })
    }

    @Test
    fun windowsThisAppCannotUseAreLeftOut() {
        val s = column("""{"kind":"hologram","id":"a"},{"kind":"console","id":"console"},{"kind":"terminal"},{"kind":"terminal","id":5},{"kind":"terminal","id":""},7,{"kind":"window","id":"w"}""")
        assertEquals(listOf(SavedColumn(listOf(SavedWindow(WINDOW, "w")))), s?.columns)
    }

    @Test
    fun theFocusedColumnIsFoundPastOnesThatAreLeftOut() {
        val s = StripFile.parse("""{"version":1,"focused":2,"columns":[3,{"windows":[]},{"windows":[{"kind":"terminal","id":"a"}]}]}""")
        assertEquals(SavedStrip(terminals("a"), focused = 0), s)
    }

    @Test
    fun unknownWidthsAndModesAreFullAndStack() {
        val s = StripFile.parse("""{"version":1,"columns":[{"width":"half","mode":"tabbed","windows":[{"kind":"terminal","id":"a"}]}]}""")
        assertEquals(terminals("a"), s?.columns)
    }

    // --- What of a strip is saved ---

    private fun column(n: Long, vararg places: Place) = Column(ColumnId(n), places.toList(), places.size - 1)

    private fun live(id: String, saved: String) = Place(TERMINAL, saved, WindowKey("phone", TERMINAL, id))

    @Test
    fun theConsoleAndUnsavedWindowsAreSkipped() {
        val console = Place(CONSOLE, "console", WindowKey("phone", CONSOLE, "console"))
        val s = Strip("phone", listOf(column(1, live("t1", "")), column(2, live("t2", "a"), console), column(3, console), column(4, live("t3", "b"))), focus = Focus.On(ColumnId(4)))
        assertEquals(SavedStrip(terminals("a", "b"), focused = 1), s.saved())
    }

    @Test
    fun aHiddenWindowKeepsItsPlaceInTheFile() {
        val s = Strip("phone", listOf(column(1, Place(TERMINAL, "a", null)), column(2, live("t", "b"))))
        assertEquals(SavedStrip(terminals("a", "b")), s.saved())
    }

    @Test
    fun aRestartBeforeTheWindowsAreBackKeepsTheFocus() {
        val loaded = Strip("phone").reduce(StripEvent.Load("phone", strip))
        assertTrue(loaded.focus == Focus.Launcher)
        assertEquals(strip, loaded.saved())
    }
}
