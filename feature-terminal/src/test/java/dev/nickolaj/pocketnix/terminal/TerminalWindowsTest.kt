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
import dev.nickolaj.pocketnix.coreui.Modifiers
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost
import dev.nickolaj.pocketnix.coreui.ShellPage
import dev.nickolaj.pocketnix.engine.ConsoleLog
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
        guestId = { active?.first ?: "A" },
        idleAnswerMs = FeatureHarness.TIMEOUT_MS
    )
    private val tabs = feature.tabs
    private val settings = TerminalSettings(
        FeatureHarness.DefaultKnobs,
        Knob("textSize", KnobType.INT, 20, Visibility.Always, KnobScope.LIVE, perGuest = false),
        Knob("keepScreenOn", KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = false)
    )

    @Volatile private var undoMs = 60_000L

    /** How often the person's wish for a terminal had its machine connected. */
    private val connects = AtomicInteger()

    /** How often the person was told what a terminal waits for, which names its host. */
    private val waits = AtomicInteger()
    private val actions = TerminalActions(ContextWrapper(null), harness.scope, harness.control, NoLinks) { "the host".also { waits.incrementAndGet() } }
    private val ui = harness.onHost { TerminalUi(feature, harness.control, harness.scope, settings, actions, capabilities, { connects.incrementAndGet() > 0 }, { 1f }, { undoMs }) }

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
        start(AgentDialer { active!!.second.dialer.dial() }, listOf(feature), capabilities.value)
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
    fun aTerminalThatStartsAgainByItselfAsksForTheFocusOfTheLauncherAlone() {
        val guest = guest(listOf("s-1", "s-2"))
        start(guest)
        await("the first terminal") { l -> l.entries.any { it.saved == "s-1" } }
        val tab = harness.onHost { tabs.all().first { it.agentId == "s-1" } }
        harness.onHost { tab.model.disconnect() }
        harness.awaitTrue("the lost stream") {
            tab.drainOutput()
            tab.ended
        }
        assertNull(ui.focusRequests.value)
        guest.dropControl()
        val again = await("the new session") { l -> l.entries.any { it.saved == "s-2" } }.entries.single()
        assertEquals(again.key, ui.focusRequests.value?.key)
        assertTrue(ui.focusRequests.value!!.fromLauncher)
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
        assertEquals("Console", w.title)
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
            assertEquals(listOf("New terminal", "Paste", "Open link…", "More", "Close"), one.labels())
            page.flags(PageFlags(focused = true, visible = true))
            assertEquals(listOf("New terminal", "Paste", "Open link…", "Commands", "Compose", "More", "Close"), one.labels())
            assertEquals(listOf("New terminal", "Paste", "Open link…", "More", "Close"), two.labels())
            page.release()
            assertEquals(listOf("New terminal", "Paste", "Open link…", "More", "Close"), one.labels())
        }
    }

    @Test
    fun theConsolesMenuSharesItsText() {
        harness.onHost { tabs.select(tabs.console.id) }
        val console = await("the console") { it.entries.isNotEmpty() }.entries.single()
        assertEquals(listOf("Share transcript", "Close"), harness.onHost { console.labels() })
    }

    @Test
    fun aTerminalWhoseProgramEndedStartsAgainAndALostOneIsTriedAgain() {
        twoShells()
        val (ends, lost) = harness.onHost { listOf("s-1", "s-2").map { id -> tabs.all().first { it.agentId == id } } }
        harness.onHost {
            ends.model.write(FakeGuest.EXIT)
            lost.model.disconnect()
        }
        harness.awaitTrue("the ends") { listOf(ends, lost).onEach { it.drainOutput() }.all { it.ended } }
        val first = list().entries.associate { it.key.id to harness.onHost { it.labels().first() } }
        assertEquals(mapOf("${ends.id}" to "Start again", "${lost.id}" to "Try again"), first)
    }

    @Test
    fun aLostTerminalIsNotTriedAgainWithoutALink() {
        lost()
        assertEquals("New terminal", await("its page") { it.entries.isNotEmpty() }.entries.single().let { harness.onHost { it.labels().first() } })
    }

    @Test
    fun aNewTerminalFromOneOfAnotherProfileNamesThatProfile() {
        twoShells()
        val other = harness.onHost { feature.openTab("claude") }!!
        val entry = await("its page") { it.entries.size == 3 }.entries.single { it.key.id == "${other.id}" }
        harness.awaitTrue("the module's default") { harness.control.config.value != null }
        assertTrue(harness.onHost { "New terminal (claude)" in entry.labels() })
    }

    @Test
    fun theComposerIsClosedWhileItIsOnScreenAndElseBroughtBack() {
        harness.onHost { tabs.open(Tab.Kind.Pty("shell"), QuietBackend()) }
        val w = await("the tab") { it.entries.isNotEmpty() }.entries.single()
        fun composer() = w.menu().single { it.id == MENU_COMPOSER }
        harness.onHost {
            val page = (w.page as ShellPage).open(ContextWrapper(null), NoHost) as TerminalPage
            page.flags(PageFlags(focused = true, visible = true))
            composer().run()
            assertTrue(ui.composerOpen.value)
            assertEquals("gone with the keyboard", "Compose", composer().label)
            composer().run()
            assertTrue(ui.composerOpen.value)
            page.draft.place.show = {}
            assertEquals("Close composer", composer().label)
            composer().run()
            assertFalse(ui.composerOpen.value)
        }
    }

    @Test
    fun aTerminalThatTakesNoTextHasNothingToComposeFor() {
        val backend = QuietBackend()
        val tab = harness.onHost { tabs.open(Tab.Kind.Pty("shell"), backend) }
        val w = await("the tab") { it.entries.isNotEmpty() }.entries.single()
        fun composer() = w.menu().single { it.id == MENU_COMPOSER }
        harness.onHost {
            val page = (w.page as ShellPage).open(ContextWrapper(null), NoHost) as TerminalPage
            page.flags(PageFlags(focused = true, visible = true))
            assertTrue(composer().enabled)
            backend.sink.onExit(null, "lost")
            tab.drainOutput()
            assertFalse(composer().enabled)
            page.draft.place.show = {}
            assertTrue("one that is open can be closed", composer().enabled)
        }
    }

    @Test
    fun theAppsMenuHasNeitherThePaletteNorTheComposer() {
        harness.awaitTrue("the app's menu") { ui.menuEntries.value.isNotEmpty() }
        assertEquals(setOf(MENU_REOPEN_ENDED), harness.onHost { ui.menuEntries.value.map { it.id }.toSet() })
    }

    @Test
    fun closingARunningTerminalAsksAndAnEndedOneGoes() {
        val backend = QuietBackend()
        val tab = harness.onHost { tabs.open(Tab.Kind.Pty("shell"), backend) }
        val w = await("the tab") { it.entries.isNotEmpty() }.entries.single()
        harness.onHost { w.close!!() }
        harness.awaitTrue("the question") { ui.dialogs.value.size == 1 }
        assertEquals(1, list().entries.size)
        harness.onHost {
            backend.sink.onExit(0, null)
            tab.drainOutput()
            w.close!!()
        }
        await("the close") { it.entries.isEmpty() }
        assertNull(harness.failures.poll())
    }

    /** Two terminals, whose agent says that their shells wait at the prompt, but not those of [busy]. */
    private fun twoShells(busy: Set<String> = emptySet()): FakeGuest {
        val guest = guest().apply {
            live = listOf("s-1", "s-2")
            idle = setOf("s-1", "s-2") - busy
        }
        start(guest)
        await("the restore") { it.complete && it.entries.size == 2 }
        return guest
    }

    private fun WindowList.saved() = entries.map { it.saved }

    private fun entry(saved: String) = list().entries.single { it.saved == saved }

    private fun close(saved: String) = entry(saved).let { harness.onHost { it.close!!() } }

    private fun undo() = harness.onHost { ui.undo.value!!.undo() }

    @Test
    fun anIdleShellClosesWithoutAskingAndItsPlaceIsKept() {
        val guest = twoShells()
        close("s-1")
        val now = await("the close") { it.entries.size == 1 }
        assertEquals(listOf("s-2"), now.saved())
        assertEquals(setOf("s-1"), now.away)
        assertEquals(0, harness.onHost { ui.dialogs.value.size })
        harness.awaitTrue("the offer") { ui.undo.value?.text == "Closed shell" }
        assertTrue("its session runs on", guest.closes.isEmpty())
    }

    @Test
    fun anUndoneCloseBringsTheTerminalBack() {
        val guest = twoShells()
        val before = entry("s-1")
        close("s-1")
        harness.awaitTrue("the offer") { ui.undo.value != null }
        undo()
        await("its return") { it.entries.size == 2 }
        val after = entry("s-1")
        assertEquals(before.key, after.key)
        assertSame(before.page, after.page)
        assertEquals(emptySet<String>(), list().away)
        harness.awaitTrue("the offer's end") { ui.undo.value == null }
        assertTrue(guest.closes.isEmpty())
        assertNull("nobody was at it", ui.focusRequests.value)
    }

    @Test
    fun aTerminalThatWasInFrontIsInFrontAgainAfterAnUndo() {
        twoShells()
        val entry = entry("s-1")
        harness.onHost { (entry.page as ShellPage).open(ContextWrapper(null), NoHost).flags(PageFlags(focused = true, visible = true)) }
        close("s-1")
        harness.awaitTrue("the offer") { ui.undo.value != null }
        undo()
        await("its return") { it.entries.size == 2 }
        assertEquals(entry.key, ui.focusRequests.value?.key)
    }

    @Test
    fun aCloseNobodyUndoesEndsTheSession() {
        undoMs = 1
        val guest = twoShells()
        close("s-1")
        assertEquals("s-1", guest.closes.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        await("its place's end") { it.away.isEmpty() && it.entries.size == 1 }
        harness.awaitTrue("the offer's end") { ui.undo.value == null }
    }

    @Test
    fun theNextCloseEndsTheOneBefore() {
        val guest = twoShells()
        close("s-1")
        harness.awaitTrue("the offer") { ui.undo.value != null }
        val first = ui.undo.value!!
        close("s-2")
        assertEquals("s-1", guest.closes.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertEquals(setOf("s-2"), await("the second close") { it.entries.isEmpty() }.away)
        harness.onHost { first.undo() }
        assertEquals("an old offer brings nothing back", emptyList<String>(), list().saved())
    }

    @Test
    fun aBusyShellAsks() {
        twoShells(busy = setOf("s-1"))
        close("s-1")
        harness.awaitTrue("the question") { ui.dialogs.value.size == 1 }
        assertEquals(listOf("s-1", "s-2"), list().saved())
        assertNull(ui.undo.value)
    }

    @Test
    fun anAgentThatCannotListItsSessionsLeavesTheQuestion() {
        val guest = twoShells()
        guest.listFails = true
        close("s-1")
        harness.awaitTrue("the question") { ui.dialogs.value.size == 1 }
        assertEquals(listOf("s-1", "s-2"), list().saved())
    }

    @Test
    fun aTerminalWhoseLinkDropsBeforeTheAgentAnswersAsks() {
        val guest = twoShells(busy = setOf("s-1"))
        val tab = harness.onHost { tabs.all().first { it.agentId == "s-1" } }
        val asked = guest.listed.get()
        guest.holdList = CountDownLatch(1)
        close("s-1")
        harness.awaitTrue("the agent is asked") { guest.listed.get() > asked }
        harness.onHost { tab.model.disconnect() }
        harness.awaitTrue("the lost stream") {
            tab.drainOutput()
            tab.ended
        }
        guest.holdList!!.countDown()
        harness.awaitTrue("the question") { ui.dialogs.value.size == 1 }
        assertTrue(harness.onHost { tab in tabs.all() })
    }

    @Test
    fun aSwitchOfGuestClosesWhatWaitedForAnUndo() {
        val guest = twoShells()
        close("s-1")
        harness.awaitTrue("the offer") { ui.undo.value != null }
        harness.onHost { tabs.releaseAll() }
        assertEquals("s-1", guest.closes.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    private fun lost(): Tab {
        val held = TabSession("A", "shell", null, "test", { null }, { _, _, _ -> }, existing = "s-1")
        val backend = QuietBackend()
        return harness.onHost {
            tabs.open(Tab.Kind.Pty("shell"), backend, held).also {
                backend.sink.onExit(null, "lost")
                it.drainOutput()
            }
        }
    }

    private fun close(tab: Tab) = await("its page") { l -> l.entries.any { it.key.id == "${tab.id}" } }.entries.single { it.key.id == "${tab.id}" }.let { harness.onHost { it.close!!() } }

    @Test
    fun closingALostTerminalWhoseProgramMayStillRunAsks() {
        val tab = lost()
        close(tab)
        assertEquals(1, harness.onHost { ui.dialogs.value.size })
        assertTrue(tab in tabs.all())
        assertTrue(tab.session!!.canContinue)
    }

    @Test
    fun theQuestionNamesTheHostOnlyOfALostTerminal() {
        assertTrue("workstation" in closeQuestion("vim", lostHost = "workstation"))
        assertFalse("null" in closeQuestion("vim", lostHost = null))
    }

    /** The only terminal of the phone's VM, which stopped under it. */
    private fun stoppedVms(): Tab {
        capabilities.value = EngineCapabilities.REMOTE.copy(localDisk = true)
        val tab = terminalOf(guest())
        harness.control.stop()
        harness.stopGuest()
        awaitLost(tab)
        return tab
    }

    /** The first terminal of [guest], once it runs. */
    private fun terminalOf(guest: FakeGuest): Tab {
        start(guest)
        await("the first terminal") { l -> l.entries.any { it.saved == "s-1" } }
        return harness.onHost { tabs.all().first { it.agentId == "s-1" } }
    }

    private fun awaitLost(tab: Tab) = harness.awaitTrue("the lost stream") {
        tab.drainOutput()
        tab.ended
    }

    @Test
    fun aTerminalOfAStoppedVmHasEndedAndClosesUnasked() {
        val tab = stoppedVms()
        assertEquals("shell (ended)", await("its end") { l -> l.entries.single().title != "shell" }.entries.single().title)
        assertEquals("the host stopped", tab.session!!.endedBy)
        close(tab)
        assertEquals(0, harness.onHost { ui.dialogs.value.size })
        assertFalse(tab in tabs.all())
    }

    /** The stop ended it, though the VM is up again and its agent hasn't said so. */
    @Test
    fun aTerminalOfAVmThatIsStartingAgainClosesUnaskedToo() {
        val tab = stoppedVms()
        harness.running.value = true
        close(tab)
        assertEquals(0, harness.onHost { ui.dialogs.value.size })
        assertFalse(tab in tabs.all())
    }

    /** A stop only disconnects the app from it. */
    @Test
    fun aTerminalOfADisconnectedMachineIsLostAndClosesAfterAQuestion() {
        val tab = terminalOf(guest())
        harness.stopGuest()
        awaitLost(tab)
        assertEquals("shell (link lost)", await("its end") { l -> l.entries.single().title != "shell" }.entries.single().title)
        close(tab)
        assertEquals(1, harness.onHost { ui.dialogs.value.size })
    }

    @Test
    fun onlyATerminalThatCantComeBackIsTitledAsEnded() {
        val tab = lost()
        assertEquals("shell (link lost)", await("the lost link") { l -> l.entries.any { it.title != "shell" } }.entries.single().title)
        harness.onHost { tabs.resume(tab.id, tab.session!!.gone()) }
        assertEquals("shell (ended)", await("its end") { l -> l.entries.single().title != "shell (link lost)" }.entries.single().title)
    }

    @Test
    fun closingATerminalWhoseSessionIsGoneDoesNotAsk() {
        val tab = lost()
        harness.onHost { tabs.resume(tab.id, tab.session!!.gone()) }
        close(tab)
        assertEquals(0, harness.onHost { ui.dialogs.value.size })
        assertFalse(tab in tabs.all())
    }

    /** Presses Enter in [tab], whose last line says that this tries again, with its host off. */
    private fun assertEnterTriesAgain(tab: Tab) = harness.onHost {
        active = null
        val text = tab.model.transcript(TerminalModel.Screen.ACTIVE)
        assertTrue(text, text.endsWith("Press Enter to try again]"))
        val controller = TerminalController(ContextWrapper(null), tabs, settings, Modifiers(), 1f).apply {
            create()
            onReopen = ui::reopen
        }
        controller.show(tab)
        assertTrue(controller.enter(repeated = false))
        assertEquals(1, connects.get())
        assertTrue(tab in tabs.all())
        assertEquals(text, tab.model.transcript(TerminalModel.Screen.ACTIVE))
    }

    @Test
    fun enterInATerminalOfAStoppedVmStartsItAndKeepsTheText() = assertEnterTriesAgain(stoppedVms())

    /** By touch too, where there is no Enter while the keyboard is away. */
    @Test
    fun startAgainInATerminalOfAStoppedVmStartsIt() {
        val tab = stoppedVms()
        harness.onHost {
            active = null
            ui.windows.value.entries.single().menu().single { it.label == "Start again" }.run()
        }
        assertEquals(1, connects.get())
        assertTrue(tab in tabs.all())
    }

    /** Its text says how it ended, and a second tap would be one too many. */
    @Test
    fun startAgainInAnExitedTerminalOfAMachineThatIsOffStartsItOnceTheMachineIsConnected() {
        val tab = terminalOf(guest())
        harness.onHost { tab.model.write(FakeGuest.EXIT) }
        awaitLost(tab)
        harness.control.stop()
        harness.stopGuest()
        harness.onHost {
            active = null
            ui.windows.value.entries.single().menu().single { it.label == "Start again" }.run()
        }
        assertEquals(1, connects.get())
        val again = guest(listOf("s-2"))
        active = "A" to again
        harness.running.value = true
        harness.control.start(again.dialer)
        harness.awaitTrue("the new session") { tab.agentId == "s-2" }
        assertEquals(listOf(tab), harness.onHost { tabs.all().filter { it.kind is Tab.Kind.Pty } })
    }

    /** As from a menu that was open when it came back. */
    @Test
    fun startAgainInATerminalThatRunsAgainHasNothingToWaitFor() {
        twoShells()
        val tab = harness.onHost { tabs.all().first { it.agentId == "s-1" } }
        harness.onHost { tab.model.write(FakeGuest.EXIT) }
        awaitLost(tab)
        harness.onHost {
            val again = ui.windows.value.entries.first { it.key.id == "${tab.id}" }.menu().first { it.label == "Start again" }
            again.run()
            assertFalse(tab.ended)
            again.run()
        }
        assertEquals(0, waits.get())
    }

    /** The usual order: the agent goes before the VM is off. */
    @Test
    fun enterInATerminalThatLostItsLinkBeforeTheVmStoppedDoesSoToo() {
        capabilities.value = EngineCapabilities.REMOTE.copy(localDisk = true)
        val tab = terminalOf(guest())
        harness.control.stop()
        harness.onHost { tab.model.disconnect() }
        awaitLost(tab)
        harness.stopGuest()
        harness.awaitTrue("the stop") { tab.over }
        assertEnterTriesAgain(tab)
    }

    @Test
    fun reopeningALostTerminalOfAMachineThatIsOffConnectsIt() {
        val tab = lost()
        harness.onHost { ui.reopen(tab.id) }
        assertEquals(1, connects.get())
        assertTrue(tab in tabs.all())
        assertTrue(tab.session!!.canContinue)
    }

    /** It is dialled again by itself. */
    @Test
    fun reopeningALostTerminalOfAMachineOutOfReachKeepsIt() {
        val tab = terminalOf(guest())
        harness.control.stop()
        harness.onHost { tab.model.disconnect() }
        awaitLost(tab)
        harness.onHost { ui.reopen(tab.id) }
        assertEquals(0, connects.get())
        assertEquals(1, waits.get())
        assertTrue(tab in tabs.all())
        assertTrue(tab.session!!.canContinue)
    }
}
