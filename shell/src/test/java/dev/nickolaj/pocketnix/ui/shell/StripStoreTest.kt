package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.FeatureContent
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowFocusRequests
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowKind.CONSOLE
import dev.nickolaj.pocketnix.core.WindowKind.DESKTOP
import dev.nickolaj.pocketnix.core.WindowKind.TERMINAL
import dev.nickolaj.pocketnix.core.WindowKind.WINDOW
import dev.nickolaj.pocketnix.core.WindowList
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

/** The store over window lists and focus requests two features would publish, where terminal `n` has the saved id `s-n`. */
class StripStoreTest {
    private val root = Files.createTempDirectory("strip-store").toFile()
    private val thread = Executors.newSingleThreadExecutor()
    private val main = thread.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)

    private val phone = GuestRecord.Local("phone", "avf")
    private val desk = GuestRecord.Remote("desk", "desk", GuestRecord.Transport.TCP, "127.0.0.1", 1, "", "", null)

    private val guest = MutableStateFlow<GuestRecord>(phone)
    private val folders = ConcurrentHashMap(mapOf("local" to File(root, "local"), "desk" to File(root, "desk")))
    private val terminals = MutableStateFlow(WindowList())
    private val windows = MutableStateFlow(WindowList())
    private val terminalRequests = WindowFocusRequests()
    private val guiRequests = WindowFocusRequests()
    private val focusedLog = ArrayList<WindowKey?>()
    private var nextId = 1

    @After
    fun tearDown() {
        scope.cancel()
        thread.shutdownNow()
        root.deleteRecursively()
    }

    private object Blank : FeatureContent

    private data class FakeTab(val id: Int, val origin: Origin)

    /**
     * A store that has started, which it does a few turns of [main] later. [first] comes ahead of that. A save waits for
     * [StripStore.flush] unless [saveDelayMs] is short.
     */
    private fun store(saveDelayMs: Long = 600_000, folder: (String) -> File? = { folders[it] }, first: (StripStore) -> Unit = {}): StripStore {
        val store = onMain {
            StripStore(
                scope,
                main,
                listOf(terminals, windows),
                listOf(terminalRequests.flow, guiRequests.flow),
                guest,
                folder,
                onFocused = { focusedLog += it },
                saveDelayMs = saveDelayMs
            ).also(first)
        }
        await("the start") { store.strip.value.host == guest.value.id }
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

    private fun open(origin: Origin = Origin.User): FakeTab = FakeTab(nextId++, origin)

    private fun key(tab: FakeTab, host: String = "local") = WindowKey(host, TERMINAL, "${tab.id}")

    private fun windowKey(id: Int, host: String = "local") = WindowKey(host, WINDOW, "abc/$id")

    /** The terminals' list, with [of] in it. */
    private fun listed(vararg of: FakeTab, host: String = "local", complete: Boolean = true) {
        terminals.value = WindowList(host, setOf(TERMINAL, CONSOLE), of.map { entry(key(it, host), "s-${it.id}", it.origin) }, complete = complete)
    }

    /** The windows' list, with [of] in it. */
    private fun shown(vararg of: Int, host: String = "local", complete: Boolean = true) {
        windows.value = WindowList(host, setOf(WINDOW, DESKTOP), of.map { entry(windowKey(it, host), "abc/$it", Origin.Guest("", "")) }, complete = complete)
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
        onMain { shown(7) }
        await("the window") { store.row == listOf("${tab.id}", "abc/7") }
        assertEquals(setOf(key(tab), windowKey(7)), store.entries.value.keys)
        assertEquals("abc/7", store.entries.value.getValue(windowKey(7)).title)

        onMain { shown() }
        await("the window's end") { store.row == listOf("${tab.id}") }
        assertEquals(setOf(key(tab)), store.entries.value.keys)
    }

    @Test
    fun aListOfAnotherGuestIsLeftOut() {
        val store = store()
        val tab = onMain { open() }
        onMain { shown(7, host = "desk") }
        onMain { listed(tab) }
        await("the terminal") { store.row.isNotEmpty() }
        assertEquals(listOf("${tab.id}"), store.row)
        assertEquals(setOf(key(tab)), store.entries.value.keys)
    }

    // --- Focus requests and reporting ---

    @Test
    fun aPickedTabIsThePersonsMove() {
        val store = store()
        val one = onMain { open(Origin.Restored).also { listed(it, open(Origin.Restored)) } }
        await("the terminals") { store.row.size == 2 }
        val beforeSeq = store.userFocusSeq.value
        onMain { store.send(StripEvent.Held) }
        onMain { terminalRequests.request(key(one)) }
        await("the pick") { store.front == "${one.id}" }
        assertFalse("the person's move ends a hold", store.strip.value.held)
        assertEquals(1, store.strip.value.moves)
        assertEquals(beforeSeq + 1, store.userFocusSeq.value)
        assertEquals(key(one), focusedLog.last())
    }

    @Test
    fun aPickIsFollowedAtOnceWhereTheScreenCannotWait() {
        val store = store()
        val one = onMain { open(Origin.Restored).also { listed(it, open(Origin.Restored)) } }
        await("the terminals") { store.row.size == 2 }
        val front = onMain {
            store.send(StripEvent.Go(Target.Launcher, By.USER))
            terminalRequests.request(key(one))
            store.catchUp()
            store.front
        }
        assertEquals("${one.id}", front)
    }

    @Test
    fun aGuestsPickWaitsForTheFingerAndIsNoMoveOfThePersons() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        onMain { shown(7) }
        await("both windows") { store.row.size == 2 && store.front == "${tab.id}" }
        val moves = store.strip.value.moves
        val userSeq = store.userFocusSeq.value
        onMain { store.send(StripEvent.Held) }
        onMain { guiRequests.request(windowKey(7), byGuest = true) }
        await("the guest's wish") { store.strip.value.wish != null }
        assertTrue(store.strip.value.held)
        assertEquals("${tab.id}", store.front)
        assertEquals(userSeq, store.userFocusSeq.value)
        onMain { store.send(StripEvent.Settled(store.strip.value.focus)) }
        await("the guest's window") { store.front == "abc/7" }
        assertEquals(moves, store.strip.value.moves)
    }

    @Test
    fun aGuestsPickLeavesTheTrackpadInFront() {
        val store = store()
        onMain {
            val pad = WindowEntry(windowKey(7), "abc/7", "", "7", Origin.Restored, page = Blank, onMonitor = true)
            windows.value = WindowList("local", setOf(WINDOW, DESKTOP), listOf(pad, entry(windowKey(8), "abc/8", Origin.Restored)), complete = true)
        }
        await("both windows") { store.row.size == 2 }
        onMain { guiRequests.request(windowKey(7)) }
        await("the trackpad") { store.front == "abc/7" }
        onMain { guiRequests.request(windowKey(8), byGuest = true) }
        await("the mark") { store.strip.value.unseen == setOf(windowKey(8)) }
        assertEquals("abc/7", store.front)
        onMain { guiRequests.request(windowKey(8)) }
        await("the person's own pick") { store.front == "abc/8" }
    }

    @Test
    fun focusChangesAreReportedWithoutIssuingRequests() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        onMain { shown(7) }
        await("both windows") { store.row.size == 2 && store.front == "${tab.id}" }
        val req = terminalRequests.flow.value
        onMain { store.send(StripEvent.Go(Target.Step(1), By.USER)) }
        assertEquals(windowKey(7), focusedLog.last())
        onMain { store.send(StripEvent.Go(Target.Launcher, By.USER)) }
        assertNull(focusedLog.last())
        onMain { store.send(StripEvent.Go(Target.Step(-2), By.USER)) }
        assertEquals(key(tab), focusedLog.last())
        assertEquals(req, terminalRequests.flow.value)
    }

    @Test
    fun theDesktopIsPickedAndReportedAsAWindow() {
        val store = store()
        val desktopKey = WindowKey("local", DESKTOP, "desktop")
        onMain {
            windows.value = WindowList("local", setOf(WINDOW, DESKTOP), listOf(entry(desktopKey, "desktop", Origin.Restored)), complete = true)
        }
        await("the desktop") { store.row == listOf("desktop") }
        onMain { guiRequests.request(desktopKey) }
        await("its focus") { store.front == "desktop" }
        assertEquals(desktopKey, focusedLog.last())
    }

    @Test
    fun aPickedConsoleGetsTheFocusOnceItsWindowIsThere() {
        val store = store()
        val consoleKey = WindowKey("local", CONSOLE, "console")
        onMain { terminalRequests.request(consoleKey) }
        await("the pick") { store.strip.value.moves == 1L }
        onMain { terminals.value = WindowList("local", setOf(TERMINAL, CONSOLE), listOf(entry(consoleKey, "", Origin.User)), complete = true) }
        await("the console") { store.front == "console" }
        assertEquals(consoleKey, focusedLog.last())
    }

    @Test
    fun aPickedWindowIsAwaitedThoughAnotherTookTheStripsWish() {
        val store = store()
        onMain { guiRequests.request(windowKey(7)) }
        await("the pick") { store.strip.value.moves == 1L }
        onMain { store.send(StripEvent.Held) }
        onMain { guiRequests.request(windowKey(8), byGuest = true) }
        await("the guest's wish") { store.strip.value.wish?.key?.id == "abc/8" }
        onMain { shown(7, 8) }
        await("the windows") { store.row.size == 2 }
        onMain { store.send(StripEvent.Settled(Focus.Launcher)) }
        assertEquals("abc/7", store.front)
    }

    @Test
    fun aTerminalThatStartedAgainByItselfTakesTheFocusOnlyFromTheLauncher() {
        val store = store()
        val tab = onMain { open(Origin.Restored).also { listed(it) } }
        onMain { shown(7) }
        await("both windows") { store.row.size == 2 }
        onMain { store.send(StripEvent.Go(Target.Window(windowKey(7)), By.USER)) }
        onMain { terminalRequests.request(key(tab), byGuest = true, fromLauncher = true) }
        onMain { store.catchUp() }
        assertEquals("abc/7", store.front)

        onMain { store.send(StripEvent.Go(Target.Launcher, By.USER)) }
        onMain { store.catchUp() }
        assertNull("a request that came too early", store.front)
        onMain { terminalRequests.request(key(tab), byGuest = true, fromLauncher = true) }
        await("the terminal") { store.front == "${tab.id}" }
    }

    private fun StripStore.lands() = onMain { landed(strip.value.focus) }

    @Test
    fun aTerminalOpenedToTypeInGetsTheKeyboardAsTheStripLandsOnIt() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        onMain { terminalRequests.request(key(tab), types = true) }
        await("the pick") { store.strip.value.moves == 1L }
        assertTrue(store.lands())
        assertFalse("once", store.lands())
    }

    @Test
    fun aLandingAheadOfTheRequestStillBringsTheKeyboard() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        await("the terminal") { store.front == "${tab.id}" }
        assertTrue(
            onMain {
                terminalRequests.request(key(tab), types = true)
                store.landed(store.strip.value.focus)
            }
        )
    }

    @Test
    fun aLandingOnTheWayLeavesTheKeyboardToTheTerminalAwaited() {
        val store = store()
        val old = onMain { open(Origin.Restored).also { listed(it) } }
        await("the old terminal") { store.row.size == 1 }
        val new = onMain { open().also { terminalRequests.request(key(it), types = true) } }
        await("the pick") { store.strip.value.moves == 1L }
        assertFalse(store.lands())
        onMain { listed(old, new) }
        await("the new terminal") { store.front == "${new.id}" }
        assertTrue(store.lands())
    }

    @Test
    fun whoMovesOnFromATerminalOnItsWayGetsNoKeyboardThere() {
        val store = store()
        val tab = onMain { open().also { listed(it) } }
        onMain { terminalRequests.request(key(tab), types = true) }
        await("the pick") { store.strip.value.moves == 1L }
        onMain { store.send(StripEvent.Go(Target.Launcher, By.USER)) }
        assertFalse(store.lands())
        onMain { store.send(StripEvent.Go(Target.Window(key(tab)), By.USER)) }
        assertFalse(store.lands())
    }

    // --- The start ---

    @Test
    fun whatWasSentBeforeTheStripWasLoadedIsNotLost() {
        val tab = onMain { open(Origin.Restored).also { listed(it) } }
        val store = store { it.send(StripEvent.Go(Target.Window(key(tab)), By.USER)) }
        await("the event") { store.strip.value.moves == 1L }
        assertEquals("${tab.id}", store.front)
    }

    /** An agent that answers at once can have its terminals listed by then. */
    @Test
    fun whatIsListedBeforeTheStartIsTakenAsItWouldBeLater() {
        val tab = onMain { open(Origin.First).also { listed(it) } }
        val store = store()
        await("the first terminal") { store.front == "${tab.id}" }
        assertEquals(0, store.strip.value.moves)
        assertEquals(key(tab), focusedLog.last())
    }

    @Test
    fun aPickBeforeTheStartIsFollowed() {
        val one = onMain { open(Origin.Restored).also { listed(it, open(Origin.Restored)) } }
        val store = store { terminalRequests.request(key(one)) }
        await("the pick") { store.front == "${one.id}" }
        assertEquals(1, store.strip.value.moves)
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
    fun aGuestLeftAtTheLauncherComesBackThere() {
        save("local", """{"version":1,"focused":null,"columns":[{"windows":[{"kind":"terminal","id":"s-1"}]}]}""")
        val store = store()
        onMain { open(Origin.Restored).also { listed(it) } }
        await("the terminal") { store.row == listOf("1") }
        assertEquals(Focus.Launcher, store.strip.value.focus)
        assertTrue(focusedLog.isEmpty())
    }

    @Test
    fun theRememberedTerminalHasTheFocusOnceItIsBack() {
        save("local", """{"version":1,"focused":0,"columns":[{"windows":[{"kind":"terminal","id":"s-2"}]}]}""")
        val store = store()
        val one = onMain { open(Origin.Restored).also { listed(it, complete = false) } }
        await("the other terminal") { store.row == listOf("${one.id}") }
        assertEquals(Focus.Launcher, store.strip.value.focus)
        val two = onMain { open(Origin.Restored).also { listed(one, it) } }
        await("the remembered terminal") { store.front == "${two.id}" }
    }

    @Test
    fun aRememberedWindowDoesNotTakeTheFocusFromAPick() {
        save("local", """{"version":1,"focused":0,"columns":[{"windows":[{"kind":"terminal","id":"s-2"}]}]}""")
        val store = store()
        val one = onMain { open(Origin.Restored).also { listed(it, complete = false) } }
        onMain { terminalRequests.request(key(one)) }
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
        onMain { shown(7) }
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
