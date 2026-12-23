package dev.nickolaj.pocketnix.ui.shell

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowKind.CONSOLE
import dev.nickolaj.pocketnix.core.WindowKind.DESKTOP
import dev.nickolaj.pocketnix.core.WindowKind.TERMINAL
import dev.nickolaj.pocketnix.core.WindowKind.WINDOW
import dev.nickolaj.pocketnix.core.WindowList
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.gui.WindowTab
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import dev.nickolaj.pocketnix.terminal.backend
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The store over real [Tabs] and the lists two features would publish, where terminal tab `n` has the saved id `s-n`. */
class StripStoreTest {
    private val root = Files.createTempDirectory("strip-store").toFile()
    private val thread = Executors.newSingleThreadExecutor()
    private val main = thread.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)

    private val phone = GuestRecord.Local("phone", "avf")
    private val desk = GuestRecord.Remote("desk", "desk", GuestRecord.Transport.TCP, "127.0.0.1", 1, "", "", null)

    private val on = MutableStateFlow(true)
    private val guest = MutableStateFlow<GuestRecord>(phone)
    private val folders = ConcurrentHashMap(mapOf("local" to File(root, "local"), "desk" to File(root, "desk")))
    private val terminals = MutableStateFlow(WindowList())
    private val windows = MutableStateFlow(WindowList())

    @Volatile private var guiWindows = emptyList<WindowTab>()
    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test")

    @After
    fun tearDown() {
        scope.cancel()
        thread.shutdownNow()
        root.deleteRecursively()
    }

    private object Blank : FeatureContent

    private object Quiet : TerminalBackend {
        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) = Unit
        override fun write(data: ByteArray, offset: Int, count: Int) = Unit
        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
        override fun close() = Unit
    }

    /**
     * A store that has started, if it's [on]: it does that a few turns of [main] later, and what's listed by then was there
     * before it. [first] comes ahead of the start. A save waits for [StripStore.flush] unless [saveDelayMs] is short.
     */
    private fun store(saveDelayMs: Long = 600_000, folder: (String) -> File? = { folders[it] }, first: (StripStore) -> Unit = {}): StripStore {
        val store = onMain { StripStore(scope, main, on, listOf(terminals, windows), guest, folder, tabs, { guiWindows }, saveDelayMs).also(first) }
        if (on.value) await("the start") { tabs.led }
        return store
    }

    private fun <T> onMain(block: () -> T): T = runBlocking { withContext(main) { block() } }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!onMain(condition)) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    private fun entry(key: WindowKey, saved: String, origin: Origin) = WindowEntry(key, saved, "", key.id, origin, page = Blank)

    private fun open(origin: Origin = Origin.User): Tab = tabs.open(Tab.Kind.Pty("shell"), Quiet, origin = origin)

    private fun key(tab: Tab, host: String = "local") = WindowKey(host, TERMINAL, "${tab.id}")

    /** The terminals' list, with [tabs] in it. */
    private fun listed(vararg of: Tab, host: String = "local", complete: Boolean = true) {
        terminals.value = WindowList(host, setOf(TERMINAL, CONSOLE), of.map { entry(key(it, host), "s-${it.id}", it.origin) }, complete = complete)
    }

    private fun window(id: Int, tab: String = "", host: String = "local") = WindowTab(id, tab, "w$id", host = host, instance = "abc")

    /** The windows' list, with [of] in it, which the main screen has too. */
    private fun shown(vararg of: WindowTab, host: String = "local", complete: Boolean = true) {
        guiWindows = of.toList()
        windows.value = WindowList(host, setOf(WINDOW, DESKTOP), of.map { entry(WindowKey(host, WINDOW, "abc/${it.id}"), "abc/${it.id}", Origin.Guest(it.tab, "")) }, complete = complete)
    }

    /** The live windows' ids, left to right. */
    private val StripStore.row get() = strip.value.shown.map { c -> c.windows.mapNotNull { it.key?.id }.joinToString("+") }

    private val StripStore.front get() = strip.value.focusedKey?.id

    private fun save(host: String, text: String) = File(folders.getValue(host).apply { mkdirs() }, "shell.json").writeText(text)

    private fun saved(host: String) = File(root, "$host/shell.json").takeIf { it.exists() }?.readText()?.let(StripFile::parse)

    private fun column(kind: WindowKind, id: String) = SavedColumn(listOf(SavedWindow(kind, id)))

    private val deskOrder = """{"version":1,"focused":0,"columns":[{"windows":[{"kind":"terminal","id":"d2"}]},{"windows":[{"kind":"terminal","id":"d1"}]}]}"""

    // --- What the strip has ---

    @Test
    fun everyWindowInTheStripHasItsEntry() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        await("the terminal") { store.row == listOf("${tab.id}") }
        onMain { shown(window(7)) }
        await("the window") { store.row == listOf("${tab.id}", "abc/7") }
        assertEquals(setOf(key(tab), WindowKey("local", WINDOW, "abc/7")), store.entries.value.keys)
        assertEquals("abc/7", store.entries.value.getValue(WindowKey("local", WINDOW, "abc/7")).title)

        onMain { shown() }
        await("the window's end") { store.row == listOf("${tab.id}") }
        assertEquals(setOf(key(tab)), store.entries.value.keys)
    }

    @Test
    fun aListOfAnotherGuestIsLeftOut() {
        val store = store()
        val tab = onMain { open() }
        onMain { shown(window(7, host = "desk"), host = "desk") }
        onMain { listed(tab) }
        await("the terminal") { store.row.isNotEmpty() }
        assertEquals(listOf("${tab.id}"), store.row)
        assertEquals(setOf(key(tab)), store.entries.value.keys)
    }

    // --- Picks and the tabs' selection ---

    @Test
    fun aPickedTabIsThePersonsMove() {
        val store = store()
        val one = onMain { open(Origin.Restored).also { listed(it, open(Origin.Restored)) } }
        await("the terminals") { store.row.size == 2 }
        onMain { store.send(StripEvent.Held) }
        onMain { tabs.select(one.id) }
        await("the pick") { store.front == "${one.id}" }
        assertFalse("the person's move ends a hold", store.strip.value.held)
        assertEquals(1, store.strip.value.moves)
        assertEquals(one.id, tabs.selected.value)
    }

    @Test
    fun aPickIsFollowedAtOnceWhereTheScreenCannotWait() {
        val store = store()
        val one = onMain { open(Origin.Restored).also { listed(it, open(Origin.Restored)) } }
        await("the terminals") { store.row.size == 2 }
        val front = onMain {
            store.send(StripEvent.Go(Target.Launcher, By.USER))
            tabs.select(one.id)
            store.catchUp()
            store.front
        }
        assertEquals("${one.id}", front)
    }

    @Test
    fun aGuestsPickWaitsForTheFingerAndIsNoMoveOfThePersons() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        onMain { shown(window(7)) }
        await("both windows") { store.row.size == 2 && store.front == "${tab.id}" }
        val moves = store.strip.value.moves
        onMain { store.send(StripEvent.Held) }
        onMain { tabs.selectWindow(7, byGuest = true) }
        await("the guest's wish") { store.strip.value.wish != null }
        assertTrue(store.strip.value.held)
        assertEquals("${tab.id}", store.front)
        onMain { store.send(StripEvent.Settled(store.strip.value.focus)) }
        await("the guest's window") { store.front == "abc/7" }
        assertEquals(moves, store.strip.value.moves)
    }

    @Test
    fun theTabsFollowTheFocusWithoutAPick() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        onMain { shown(window(7)) }
        await("both windows") { store.row.size == 2 && store.front == "${tab.id}" }
        val pick = tabs.picks.value
        onMain { store.send(StripEvent.Go(Target.Step(1), By.USER)) }
        assertEquals(7, tabs.selectedWindow.value)
        assertEquals(Tabs.NO_TAB, tabs.selected.value)
        onMain { store.send(StripEvent.Go(Target.Launcher, By.USER)) }
        assertEquals(0, tabs.selectedWindow.value)
        onMain { store.send(StripEvent.Go(Target.Step(-2), By.USER)) }
        assertEquals(tab.id, tabs.selected.value)
        assertEquals(pick, tabs.picks.value)
    }

    @Test
    fun aSelectionThatMovedByItselfIsPutBack() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        await("the terminal") { store.front == "${tab.id}" }
        // A restored tab selects itself as it opens.
        val other = onMain { open(Origin.Restored) }
        onMain { listed(tab, other) }
        await("the other terminal") { store.row.size == 2 }
        await("the selection") { tabs.selected.value == tab.id }
        assertEquals("${tab.id}", store.front)
    }

    @Test
    fun theDesktopIsPickedAndFollowedAsAWindow() {
        val store = store()
        onMain {
            guiWindows = listOf(WindowTab(1, "desktop", "Desktop", host = "local", kind = DESKTOP))
            windows.value = WindowList("local", setOf(WINDOW, DESKTOP), listOf(entry(WindowKey("local", DESKTOP, "desktop"), "desktop", Origin.Restored)), complete = true)
        }
        await("the desktop") { store.row == listOf("desktop") }
        onMain { tabs.selectWindow(1) }
        await("its focus") { store.front == "desktop" }
        assertEquals(1, tabs.selectedWindow.value)
    }

    @Test
    fun aPickedConsoleGetsTheFocusOnceItsWindowIsThere() {
        val store = store()
        await("the start") { store.strip.value.host == "local" }
        onMain { tabs.select(tabs.console.id) }
        await("the pick") { store.strip.value.moves == 1L }
        onMain { terminals.value = WindowList("local", setOf(TERMINAL, CONSOLE), listOf(entry(WindowKey("local", CONSOLE, "console"), "", Origin.User)), complete = true) }
        await("the console") { store.front == "console" }
        assertEquals(tabs.console.id, tabs.selected.value)
    }

    @Test
    fun aPickedWindowIsAwaitedThoughAnotherTookTheStripsWish() {
        val store = store()
        await("the start") { store.strip.value.host == "local" }
        guiWindows = listOf(window(7), window(8))
        onMain { tabs.selectWindow(7) }
        await("the pick") { store.strip.value.moves == 1L }
        onMain { store.send(StripEvent.Held) }
        onMain { tabs.selectWindow(8, byGuest = true) }
        await("the guest's wish") { store.strip.value.wish?.key?.id == "abc/8" }
        onMain { shown(window(7), window(8)) }
        await("the windows") { store.row.size == 2 }
        onMain { store.send(StripEvent.Settled(Focus.Launcher)) }
        assertEquals("abc/7", store.front)
    }

    // --- Turning it on and off ---

    @Test
    fun turnedOnWithoutASavedOrderItGoesToTheSelectedTabAndNotToAnOldPick() {
        on.value = false
        val store = store()
        val (one, two) = onMain { listOf(open(), open()).also { listed(*it.toTypedArray()) } }
        onMain { tabs.select(two.id) }
        // The tabs' own choice after the pick.
        onMain { tabs.follow(one.id, 0) }
        onMain { on.value = true }
        await("the strip") { store.row.size == 2 }
        assertEquals("${one.id}", store.front)
        assertEquals(0, store.strip.value.moves)
        assertEquals(one.id, tabs.selected.value)
    }

    @Test
    fun turnedOnWithASavedOrderItGoesWhereItWasThoughNewerTabsAreThere() {
        on.value = false
        val (one, two) = onMain { listOf(open(), open()).also { listed(*it.toTypedArray()) } }
        save("local", """{"version":1,"focused":1,"columns":[{"windows":[{"kind":"terminal","id":"s-${two.id}"}]},{"windows":[{"kind":"terminal","id":"s-${one.id}"}]}]}""")
        val store = store()
        onMain { on.value = true }
        await("the strip") { store.row.size == 2 }
        assertEquals(listOf("${two.id}", "${one.id}"), store.row)
        assertEquals("${one.id}", store.front)
    }

    @Test
    fun turnedOnItStaysAtTheRememberedTerminalThoughThatOpenedWindowsMeanwhile() {
        on.value = false
        val tab = onMain { open().also { listed(it) } }
        onMain { shown(window(7, tab = "s-${tab.id}"), window(8)) }
        save("local", """{"version":1,"focused":0,"columns":[{"windows":[{"kind":"terminal","id":"s-${tab.id}"}]}]}""")
        val store = store()
        onMain { on.value = true }
        await("the strip") { store.row.size == 3 }
        assertEquals(listOf("${tab.id}", "abc/7", "abc/8"), store.row)
        assertEquals("${tab.id}", store.front)
        assertEquals("windows that aren't new", emptySet<WindowKey>(), store.strip.value.unseen)
    }

    @Test
    fun turnedOnWithTheRememberedTerminalGoneItGoesToTheSelectedTab() {
        on.value = false
        val (one, two) = onMain { listOf(open(), open()).also { listed(*it.toTypedArray()) } }
        onMain { tabs.follow(one.id, 0) }
        save("local", """{"version":1,"focused":0,"columns":[{"windows":[{"kind":"terminal","id":"gone"}]},{"windows":[{"kind":"terminal","id":"s-${two.id}"}]}]}""")
        val store = store()
        onMain { on.value = true }
        await("the strip") { store.row.size == 2 }
        assertEquals("${one.id}", store.front)
        assertEquals(one.id, tabs.selected.value)
        assertEquals(0, store.strip.value.moves)
    }

    @Test
    fun turnedOnWhereItWasLeftAtTheLauncherItStaysThereWhileAnyOfItsWindowsIs() {
        on.value = false
        val tab = onMain { open().also { listed(it) } }
        val order = { id: String -> """{"version":1,"focused":null,"columns":[{"windows":[{"kind":"terminal","id":"$id"}]}]}""" }
        save("local", order("s-${tab.id}"))
        val store = store()
        onMain { on.value = true }
        await("the strip") { store.row.size == 1 }
        assertEquals(Focus.Launcher, store.strip.value.focus)

        onMain { on.value = false }
        await("the end") { !tabs.led }
        save("local", order("gone"))
        onMain { on.value = true }
        await("the strip again") { store.row.size == 1 }
        assertEquals("${tab.id}", store.front)
    }

    @Test
    fun turnedOnBeforeTheRememberedTerminalIsBackItGoesThereOnceItIs() {
        on.value = false
        val one = onMain { open().also { listed(it, complete = false) } }
        save("local", """{"version":1,"focused":0,"columns":[{"windows":[{"kind":"terminal","id":"s-${one.id + 1}"}]}]}""")
        val store = store()
        onMain { on.value = true }
        await("the selected terminal") { store.front == "${one.id}" }
        val two = onMain { open(Origin.Restored).also { listed(one, it) } }
        await("the remembered terminal") { store.front == "${two.id}" }
    }

    @Test
    fun whatWasSentBeforeTheStripWasLoadedIsNotLost() {
        val tab = onMain { open(Origin.Restored).also { listed(it) } }
        val store = store { it.send(StripEvent.Go(Target.Window(key(tab)), By.USER)) }
        await("the event") { store.strip.value.moves == 1L }
        assertEquals("${tab.id}", store.front)
    }

    @Test
    fun whileOffItIsEmptyAndLeavesTheTabsAlone() {
        on.value = false
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        onMain { store.send(StripEvent.Go(Target.Launcher, By.USER)) }
        onMain { store.flush() }
        assertEquals(Strip(""), store.strip.value)
        assertEquals(emptyMap<WindowKey, WindowEntry>(), store.entries.value)
        assertEquals(tab.id, tabs.selected.value)
        assertNull(saved("local"))
    }

    @Test
    fun turnedOffItSelectsATabAgainAndKeepsTheOrder() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        await("the terminal") { store.front == "${tab.id}" }
        onMain { store.send(StripEvent.Go(Target.Launcher, By.USER)) }
        assertEquals(Tabs.NO_TAB, tabs.selected.value)
        val picks = tabs.picks.value
        onMain {
            on.value = false
            // Leaving the shell may take windows out of the lists before the store hears of it.
            listed()
        }
        await("the selection") { tabs.selected.value == tab.id }
        assertEquals(picks, tabs.picks.value)
        assertEquals(emptyList<Column>(), store.strip.value.columns)
        assertEquals(listOf(column(TERMINAL, "s-${tab.id}")), saved("local")?.columns)
    }

    @Test
    fun turnedOffOnAWindowItLeavesThatSelectedOverATab() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        onMain { shown(window(7)) }
        await("the windows") { store.row.size == 2 }
        onMain { tabs.selectWindow(7) }
        await("the window") { store.front == "abc/7" }
        onMain { on.value = false }
        await("the selection") { tabs.selected.value == tab.id }
        assertEquals(7, tabs.selectedWindow.value)
    }

    // --- The file ---

    @Test
    fun aRestartBringsBackTheOrderAndTheFocus() {
        save("local", """{"version":1,"focused":0,"columns":[{"windows":[{"kind":"terminal","id":"s-2"}]},{"windows":[{"kind":"terminal","id":"s-1"}]}]}""")
        val store = store()
        onMain { listOf(open(Origin.Restored), open(Origin.Restored)).also { listed(*it.toTypedArray()) } }
        await("the terminals") { store.row.size == 2 }
        assertEquals(listOf("2", "1"), store.row)
        assertEquals("2", store.front)
    }

    @Test
    fun aRememberedWindowDoesNotTakeTheFocusFromAPick() {
        save("local", """{"version":1,"focused":0,"columns":[{"windows":[{"kind":"terminal","id":"s-2"}]}]}""")
        val store = store()
        val one = onMain { open(Origin.Restored).also { listed(it, complete = false) } }
        onMain { tabs.select(one.id) }
        await("the pick") { store.front == "${one.id}" }
        onMain { listed(one, open(Origin.Restored)) }
        await("the remembered terminal") { store.row.size == 2 }
        assertEquals("${one.id}", store.front)
    }

    @Test
    fun aRebootedGuestStartsClean() {
        save("local", """{"version":1,"focused":0,"columns":[{"windows":[{"kind":"terminal","id":"gone"}]}]}""")
        val store = store()
        val tab = onMain { open(Origin.First).also { listed(it) } }
        await("the first terminal") { store.front == "${tab.id}" }
        onMain { store.flush() }
        assertEquals(listOf(column(TERMINAL, "s-${tab.id}")), saved("local")?.columns)
    }

    @Test
    fun aFileItCannotReadIsNone() {
        save("local", "{\"version\":1,\"colu")
        val store = store()
        val tab = onMain { open(Origin.First).also { listed(it) } }
        await("the first terminal") { store.front == "${tab.id}" }
    }

    @Test
    fun aChangeIsSavedAfterAWhile() {
        store(saveDelayMs = 20)
        val tab = onMain { open().also { listed(it) } }
        await("the file") { saved("local")?.columns == listOf(column(TERMINAL, "s-${tab.id}")) }
        onMain { shown(window(7)) }
        await("the later change") { saved("local")?.columns == listOf(column(TERMINAL, "s-${tab.id}"), column(WINDOW, "abc/7")) }
    }

    @Test
    fun aFlushSavesAtOnce() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        await("the terminal") { store.row.size == 1 }
        assertNull(saved("local"))
        onMain { store.flush() }
        assertEquals(SavedStrip(listOf(column(TERMINAL, "s-${tab.id}")), focused = 0), saved("local"))
    }

    @Test
    fun aFileItCannotWriteIsTriedAgainAtTheNextFlush() {
        // A file where the directory should be.
        folders.getValue("local").writeText("")
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        await("the terminal") { store.row.size == 1 }
        onMain { store.flush() }
        assertTrue(folders.getValue("local").isFile)
        folders.getValue("local").delete()
        onMain { store.flush() }
        assertEquals(listOf(column(TERMINAL, "s-${tab.id}")), saved("local")?.columns)
    }

    // --- Another guest ---

    @Test
    fun aSwitchSavesTheOldOrderAndLoadsTheNew() {
        save("desk", deskOrder)
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        await("the terminal") { store.row.size == 1 }
        onMain {
            guest.value = desk
            tabs.releaseAll()
            terminals.value = WindowList("desk", setOf(TERMINAL, CONSOLE))
        }
        await("the switch") { store.strip.value.host == "desk" }
        assertEquals(listOf(column(TERMINAL, "s-${tab.id}")), saved("local")?.columns)
        assertEquals(emptyList<String>(), store.row)
        assertEquals(emptyMap<WindowKey, WindowEntry>(), store.entries.value)
        assertEquals(listOf("d2", "d1"), store.strip.value.columns.map { it.windows.single().saved })

        val back = onMain { open(Origin.Restored) }
        onMain { terminals.value = WindowList("desk", setOf(TERMINAL, CONSOLE), listOf(entry(key(back, "desk"), "d2", Origin.Restored))) }
        await("the remote's terminal") { store.front == "${back.id}" }
        onMain { store.flush() }
        assertEquals("a window that isn't back yet keeps its place", listOf(column(TERMINAL, "d2"), column(TERMINAL, "d1")), saved("desk")?.columns)
        assertEquals("the other guest's file is its own", listOf(column(TERMINAL, "s-${tab.id}")), saved("local")?.columns)
    }

    @Test
    fun aRemovedGuestsOrderIsNotWritten() {
        guest.value = desk
        val store = store()
        onMain { open().also { listed(it, host = "desk") } }
        await("the terminal") { store.row.size == 1 }
        onMain {
            guest.value = phone
            folders.remove("desk")
        }
        await("the switch") { store.strip.value.host == "local" }
        onMain { store.flush() }
        assertFalse(File(root, "desk").exists())
    }

    @Test
    fun aGuestRemovedDuringASaveKeepsNoFile() {
        guest.value = desk
        val wrote = AtomicBoolean()
        val mainThread = onMain { Thread.currentThread() }
        // Off the main thread it's a save that asks, and the guest goes right after the answer.
        val folder = { host: String -> folders[host].also { if (Thread.currentThread() !== mainThread) wrote.set(folders.remove("desk") != null) } }
        val store = store(saveDelayMs = 20, folder)
        onMain { open().also { listed(it, host = "desk") } }
        await("the save") { wrote.get() && !File(root, "desk").exists() }
        assertEquals(1, store.row.size)
    }

    /** What shows the strip lets go of it once it's shown one that nobody holds. */
    @Test
    fun aHoldComesBeforeTheListsItFindsWaiting() {
        val one = onMain { open() }
        listed(one)
        val store = store()
        await("the terminal") { store.row == listOf("${one.id}") }
        val held = ArrayList<Boolean>()
        onMain {
            CoroutineScope(scope.coroutineContext + Dispatchers.Unconfined).launch { store.entries.drop(1).collect { held += store.strip.value.held } }
            listed(one)
            store.send(StripEvent.Held)
        }
        assertEquals(setOf(true), onMain { held.toSet() })
        assertTrue(store.strip.value.held)
    }
}
