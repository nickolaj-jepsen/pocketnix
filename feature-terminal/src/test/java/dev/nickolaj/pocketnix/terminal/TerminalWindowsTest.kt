package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowList
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost
import dev.nickolaj.pocketnix.coreui.ShellPage
import dev.nickolaj.pocketnix.engine.ConsoleLog
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** What [TerminalUi.windows] tells the shell's strip of the tabs, over an agent's streams. */
class TerminalWindowsTest {
    private val harness = FeatureHarness()
    private val cache = Files.createTempDirectory("terminal-windows").toFile()
    private val guests = mutableListOf<FakeGuest>()
    private val capabilities = MutableStateFlow(EngineCapabilities.REMOTE.copy(console = true))

    @Volatile private var active: Pair<String, FakeGuest>? = null
    private val feature = TerminalFeature(
        Tabs(ContextWrapper(null), ConsoleLog().backend(), "test", tabEngine = { FakeEngine("fake") }),
        FontCache(cache, "test"),
        harness.control,
        { active?.second?.dialer },
        "test",
        { null },
        {},
        guestId = { active?.first ?: "A" }
    )
    private val tabs = feature.tabs
    private val settings = TerminalSettings(
        FeatureHarness.DefaultKnobs,
        Knob("textSize", KnobType.INT, 20, Visibility.Always, KnobScope.LIVE, perGuest = false),
        Knob("keepScreenOn", KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = false)
    )
    private val ui = harness.onHost { TerminalUi(feature, harness.control, harness.scope, settings, TerminalActions(ContextWrapper(null), harness.scope, harness.control, NoLinks), capabilities, { 1f }) }

    @After
    fun tearDown() {
        harness.close()
        guests.forEach { it.close() }
        cache.deleteRecursively()
    }

    private fun guest(tabIds: List<String> = listOf("s-1")) = FakeGuest(tabIds = tabIds).also { guests += it }

    /** Hosts the feature on [guest], the guest [id]. */
    private fun start(guest: FakeGuest, id: String = "A") = harness.run {
        active = id to guest
        start(AgentDialer { active!!.second.dialer.dial() }, listOf(feature))
    }

    private fun list(): WindowList = harness.onHost { ui.windows.value }

    private fun await(what: String, condition: (WindowList) -> Boolean): WindowList {
        harness.awaitTrue(what) { condition(ui.windows.value) }
        return list()
    }

    private fun WindowEntry.labels() = menu().map { it.label }

    @Test
    fun theFirstTerminalAfterABootSaysSoAndGetsItsSavedIdFromTheAgent() {
        start(guest())
        val w = await("the agent's id") { l -> l.entries.any { it.saved == "s-1" } }.entries.single()
        assertEquals(WindowKey("A", WindowKind.TERMINAL, "1"), w.key)
        assertEquals(Origin.First, w.origin)
        assertEquals("shell", w.title)
    }

    @Test
    fun theListIsCompleteOnceTheAgentsSessionsAreTabs() {
        val lists = ConcurrentLinkedQueue<WindowList>()
        harness.onHost { harness.scope.launch { ui.windows.collect { lists += it } } }
        assertFalse(list().complete)
        start(guest().apply { live = listOf("s-8", "s-9") })
        val now = await("the restore") { it.complete }
        assertEquals(listOf("s-8", "s-9"), now.entries.map { it.saved })
        assertEquals(listOf(Origin.Restored, Origin.Restored), now.entries.map { it.origin })
        assertEquals(emptyList<List<String>>(), lists.filter { it.complete }.map { l -> l.entries.map { it.saved } } - setOf(listOf("s-8", "s-9")))
    }

    @Test
    fun aListThatFailedIsNotComplete() {
        start(guest().apply { listFails = true })
        assertFalse(await("the first tab") { it.entries.isNotEmpty() }.complete)
    }

    @Test
    fun theConsoleIsAWindowFromWhenItIsSelectedUntilItIsClosed() {
        assertEquals(setOf(WindowKind.TERMINAL, WindowKind.CONSOLE), await("the list") { it.kinds.isNotEmpty() }.kinds)
        assertEquals(emptyList<WindowEntry>(), list().entries)
        harness.onHost { tabs.select(tabs.console.id) }
        val w = await("the console") { it.entries.isNotEmpty() }.entries.single()
        assertEquals(WindowKey("A", WindowKind.CONSOLE, "console"), w.key)
        assertEquals("", w.saved)
        harness.onHost { w.close!!() }
        await("the console's close") { it.entries.isEmpty() }
        assertTrue(harness.onHost { tabs.console in tabs.all() && tabs.console.model.running })
    }

    @Test
    fun aGuestWithoutAConsoleHasNoWindowOfIt() {
        capabilities.value = EngineCapabilities.REMOTE
        harness.onHost { tabs.select(tabs.console.id) }
        val tab = harness.onHost { tabs.open(Tab.Kind.Pty("shell"), QuietBackend()) }
        assertEquals(listOf(tab.id.toString()), await("the tab") { it.entries.isNotEmpty() }.entries.map { it.key.id })
    }

    @Test
    fun aSwitchOfGuestStartsAnIncompleteListOfTheNext() {
        val host = start(guest())
        await("the first guest's restore") { it.complete }
        harness.onHost { tabs.select(tabs.console.id) }
        val lists = ConcurrentLinkedQueue<WindowList>()
        harness.onHost { harness.scope.launch { ui.windows.collect { lists += it } } }
        val next = guest(listOf("b-1"))
        harness.onHost {
            host.switchGuest {
                active = "B" to next
                harness.control.start(next.dialer)
                GuestRecord.Remote("B", "B", GuestRecord.Transport.TCP, "h", 1, "", "", null)
            }
        }
        val now = await("the next guest's restore") { it.host == "B" && it.complete }
        assertEquals(listOf(WindowKey("B", WindowKind.TERMINAL, "2")), now.entries.map { it.key })
        assertTrue("a complete list without its windows", lists.none { it.complete && it.entries.isEmpty() })
    }

    @Test
    fun aReopenedTerminalKeepsItsKeyAndItsPage() {
        val backend = QuietBackend()
        val tab = harness.onHost { tabs.open(Tab.Kind.Pty("shell"), backend) }
        val before = await("the tab") { it.entries.isNotEmpty() }.entries.single()
        harness.onHost {
            backend.sink.onExit(0, null)
            tab.drainOutput()
        }
        assertEquals("shell (ended)", await("its end") { l -> l.entries.any { it.title != "shell" } }.entries.single().title)
        harness.onHost { tabs.reopen(tab.id, QuietBackend()) }
        val after = await("the reopen") { l -> l.entries.any { it.title == "shell" } }.entries.single()
        assertEquals(before.key, after.key)
        assertSame(before.page, after.page)
    }

    @Test
    fun aBellNobodySawAsksForAttention() {
        val backend = QuietBackend()
        val tab = harness.onHost { tabs.open(Tab.Kind.Pty("shell"), backend) }
        assertFalse(await("the tab") { it.entries.isNotEmpty() }.entries.single().attention)
        harness.onHost {
            backend.sink.onOutput(byteArrayOf(7), 0, 1)
            tab.drainOutput()
        }
        await("the bell") { it.entries.single().attention }
    }

    private object NoHost : PageHost {
        override fun drawn() = Unit
        override fun fullscreen(on: Boolean) = Unit
    }

    @Test
    fun theFocusedTerminalsMenuAloneHasThePaletteAndTheComposer() {
        harness.onHost { repeat(2) { tabs.open(Tab.Kind.Pty("shell"), QuietBackend()) } }
        val (one, two) = await("the tabs") { it.entries.size == 2 }.entries
        harness.onHost {
            val page = (one.page as ShellPage).open(ContextWrapper(null), NoHost)
            page.flags(PageFlags(visible = true))
            assertEquals(listOf("Rename…", "New tab", "Share transcript", "Close"), one.labels())
            page.flags(PageFlags(focused = true, visible = true))
            assertEquals(listOf("Rename…", "New tab", "Share transcript", "Commands", "Compose", "Close"), one.labels())
            assertEquals(listOf("Rename…", "New tab", "Share transcript", "Close"), two.labels())
            page.release()
            assertEquals(listOf("Rename…", "New tab", "Share transcript", "Close"), one.labels())
        }
    }

    @Test
    fun theAppsMenuHasNeitherThePaletteNorTheComposer() {
        harness.awaitTrue("the app's menu") { ui.menuEntries.value.isNotEmpty() }
        assertEquals(setOf(MENU_REOPEN_ENDED, MENU_KEEP_SCREEN_ON), harness.onHost { ui.menuEntries.value.map { it.id }.toSet() })
    }

    @Test
    fun closingARunningTerminalAsksAndAnEndedOneGoes() {
        val backend = QuietBackend()
        val tab = harness.onHost { tabs.open(Tab.Kind.Pty("shell"), backend) }
        val w = await("the tab") { it.entries.isNotEmpty() }.entries.single()
        harness.onHost { w.close!!() }
        assertEquals(1, harness.onHost { ui.dialogs.value.size })
        assertEquals(1, list().entries.size)
        harness.onHost {
            backend.sink.onExit(0, null)
            tab.drainOutput()
            w.close!!()
        }
        await("the close") { it.entries.isEmpty() }
        assertNull(harness.failures.poll())
    }

    private fun lost(): Tab {
        val held = TabSession("A", "shell", null, "test", { null }, { _, _, _ -> }, existing = "s-1")
        return harness.onHost { tabs.open(Tab.Kind.Pty("shell"), QuietBackend(), held) }
    }

    @Test
    fun reopeningALostTerminalOfAStoppedVmClosesIt() {
        val tab = lost()
        capabilities.value = EngineCapabilities.REMOTE.copy(localDisk = true)
        harness.onHost { ui.reopen(tab.id) }
        assertFalse(tab in tabs.all())
    }

    @Test
    fun reopeningALostTerminalOfAMachineOutOfReachKeepsIt() {
        val tab = lost()
        capabilities.value = EngineCapabilities.REMOTE
        harness.onHost { ui.reopen(tab.id) }
        assertTrue(tab in tabs.all())
        assertTrue(tab.session!!.canContinue)
    }
}
