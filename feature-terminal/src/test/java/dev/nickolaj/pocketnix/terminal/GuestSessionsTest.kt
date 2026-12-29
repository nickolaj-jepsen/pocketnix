package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** What [GuestSessions] promises the tabs, over an agent's streams. */
class GuestSessionsTest {
    private val harness = FeatureHarness()
    private val guests = mutableListOf<FakeGuest>()

    @Volatile private var tabEngine: TerminalEngine = TermuxEngine
    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test", tabEngine = { tabEngine })

    @Volatile private var guestId = "A"

    @Volatile private var dialer: AgentDialer? = null

    @Volatile private var firstTab = true
    private val sessions = GuestSessions(tabs, harness.control, { dialer }, "test", { guestId }) { firstTab }

    @After
    fun tearDown() {
        harness.close()
        guests.forEach { it.close() }
    }

    private fun guest(
        output: String = "",
        features: Map<String, Int>? = Protocol.FEATURES,
        tabIds: List<String> = listOf("s-1"),
        refuse: (JSONObject) -> Refusal? = { null }
    ) = FakeGuest(output = output, features = features, tabIds = tabIds, refuse = refuse).also { guests += it }

    /** Makes [guest] the active one, as guest [id], with its link up. */
    private fun connect(guest: FakeGuest, id: String = "A") {
        guestId = id
        dialer = guest.dialer
        harness.control.start(guest.dialer)
        harness.awaitUp()
    }

    private fun linkUp() = harness.onHost { sessions.linkUp(harness.scope) }

    private fun ptyTabs() = tabs.all().filter { it.kind is Tab.Kind.Pty }

    private fun awaitIds(vararg ids: String) = harness.awaitTrue("the tabs ${ids.toList()}, not ${ptyTabs().map { it.agentId }}") { ptyTabs().map { it.agentId } == ids.toList() }

    /** Opens a tab on [guest] and waits for the agent's id for it. */
    private fun opened(guest: FakeGuest): Tab {
        val tab = harness.onHost { sessions.open() }!!
        guest.nextPty()
        harness.awaitTrue("the session's id") { tab.agentId.isNotEmpty() }
        return tab
    }

    private fun awaitEnd(tab: Tab) = harness.awaitTrue("the tab's end") {
        tab.drainOutput()
        tab.ended
    }

    /** Ends [tab]'s stream as a lost link. */
    private fun lose(tab: Tab) {
        harness.onHost { tab.model.disconnect() }
        awaitEnd(tab)
    }

    private fun transcript(tab: Tab) = harness.onHost { tab.model.transcript(TerminalModel.Screen.ACTIVE) }

    private fun FakeGuest.nextClose(): String? = closes.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)

    private val unreachable = Refusal("unreachable", Wire.CODE_DISABLED)

    @Test
    fun anOwedCloseIsDeliveredBeforeTheSessionsAreListedSoTheTabStaysClosed() {
        var down = true
        val guest = guest(tabIds = listOf("s-1", "s-2")) { h -> unreachable.takeIf { down && h.has("tab") } }
        connect(guest)
        val tab = opened(guest)
        guest.live = listOf("s-1")
        lose(tab)
        val before = guest.agent.connections.get()
        harness.onHost { tabs.close(tab.id) }
        harness.awaitTrue("the refused close") { guest.agent.connections.get() > before }
        assertEquals(listOf("s-1"), sessions.owedCloses("A"))

        down = false
        linkUp()
        awaitIds("s-2")
        assertTrue("s-1" in guest.closes)
        assertEquals(emptyList<String>(), sessions.owedCloses("A"))
    }

    @Test
    fun aTabClosedWhileTheSessionsAreListedStaysClosed() {
        val guest = guest(tabIds = listOf("s-1", "s-2"))
        connect(guest)
        val tab = opened(guest)
        opened(guest)
        guest.live = listOf("s-1", "s-2")
        guest.holdList = CountDownLatch(1)
        linkUp()
        harness.awaitTrue("the request") { guest.listed.get() > 0 }
        harness.onHost { tabs.close(tab.id) }
        guest.holdList!!.countDown()
        harness.awaitTrue("the restore") { sessions.restored.value }
        assertEquals(listOf("s-2"), ptyTabs().map { it.agentId })
    }

    @Test
    fun droppedTabsContinueInPlaceAndOnlyUnshownSessionsGetNewTabs() {
        val guest = guest()
        connect(guest)
        val tab = opened(guest)
        lose(tab)
        guest.live = listOf("other", "s-1")
        linkUp()
        awaitIds("s-1", "other")
        assertSame(tab, harness.onHost { ptyTabs().first() })
        assertTrue(tab.model.running)
    }

    @Test
    fun aSessionThatGoesOnSaysSoBeforeItsOutput() {
        val guest = guest(output = "out")
        connect(guest)
        val tab = opened(guest)
        awaitShown(tab, "out")
        lose(tab)
        guest.live = listOf("s-1", "other")
        linkUp()
        awaitIds("s-1", "other")
        harness.awaitTrue("the output of both") {
            tab.drainOutput()
            tab.model.transcript(TerminalModel.Screen.ACTIVE).lines().count { it == "out" } == 2
        }
        assertEquals(listOf("out", "[Connection to the host lost", "Press Enter to try again]", "[Connected again]", "out"), transcript(tab).lines())
        val other = harness.onHost { ptyTabs().last() }
        awaitShown(other, "out")
        assertEquals("nothing was lost here", listOf("out"), transcript(other).lines())
    }

    /** The program draws it anew, and what it holds of its lines would be off by ours. */
    @Test
    fun aFullScreenProgramGoesOnWithoutALineOfOurs() {
        val guest = guest(output = "\u001b[?1049hthe editor")
        connect(guest)
        val tab = opened(guest)
        awaitShown(tab, "the editor")
        lose(tab)
        assertSame(tab, harness.onHost { sessions.reopen(tab.id) })
        guest.nextPty()
        harness.awaitTrue("the output of both") {
            tab.drainOutput()
            tab.model.transcript(TerminalModel.Screen.ACTIVE).split("the editor").size == 3
        }
        assertFalse(transcript(tab), "Connected again" in transcript(tab))
    }

    /** As when the phone changes networks: the old stream can take long to find out. */
    @Test
    fun aStreamThatEndsOnlyOnceTheNextLinkIsUpIsContinuedThenButNotAgainAndAgain() {
        val guest = guest()
        connect(guest)
        val tab = opened(guest)
        guest.live = listOf("s-1")
        linkUp()
        harness.awaitTrue("the restore") { sessions.restored.value }
        assertTrue(tab.model.running)

        harness.onHost { tab.model.disconnect() }
        harness.awaitTrue("the next stream") {
            tab.drainOutput()
            guest.ptys.isNotEmpty()
        }
        assertEquals("s-1", guest.nextPty().getString("tab"))
        assertTrue(tab.model.running)
        lose(tab)
        assertNull("this one was the new link's own", guest.ptys.poll())
    }

    @Test
    fun aCancelledRestoreKeepsTheOwedCloseAndOpensNoTab() {
        val held = CountDownLatch(1)
        val asked = CountDownLatch(1)
        var hold = false
        val guest = guest { h ->
            if (h.has("tab") && hold) {
                asked.countDown()
                held.await()
            }
            unreachable.takeIf { h.has("tab") }
        }
        connect(guest)
        val tab = opened(guest)
        lose(tab)
        val before = guest.agent.connections.get()
        harness.onHost { tabs.close(tab.id) }
        harness.awaitTrue("the refused close") { guest.agent.connections.get() > before }

        hold = true
        val job = Job()
        harness.onHost { sessions.linkUp(CoroutineScope(harness.scope.coroutineContext + job)) }
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        job.cancel()
        held.countDown()
        runBlocking { withTimeout(FeatureHarness.TIMEOUT_MS) { job.join() } }
        assertEquals(listOf("s-1"), sessions.owedCloses("A"))
        assertEquals(emptyList<Tab>(), harness.onHost { ptyTabs() })
        assertFalse(sessions.restored.value)
    }

    @Test
    fun aReattachThatCouldNotBeMadeAsksForTheSameOffsetAgain() {
        var busy = true
        val guest = guest(output = "hello") { h -> Refusal("busy", Wire.CODE_BUSY).takeIf { h.has("tab") && busy } }
        connect(guest)
        val tab = opened(guest)
        harness.awaitTrue("the output") {
            tab.drainOutput()
            "hello" in tab.model.transcript(TerminalModel.Screen.ACTIVE)
        }
        lose(tab)
        assertSame(tab, harness.onHost { sessions.reopen(tab.id) })
        awaitEnd(tab)

        busy = false
        assertSame(tab, harness.onHost { sessions.reopen(tab.id) })
        val hello = guest.nextPty()
        assertEquals("s-1", hello.getString("tab"))
        assertEquals("hello".length.toLong(), hello.getLong("offset"))
    }

    @Test
    fun aTabClosedWhileItsReattachDialsEndsTheKeptSession() {
        val guest = guest()
        connect(guest)
        val tab = opened(guest)
        lose(tab)
        val dialing = CountDownLatch(1)
        val release = CountDownLatch(1)
        var first = true
        dialer = AgentDialer {
            if (first) {
                first = false
                dialing.countDown()
                release.await()
                throw IOException("unreachable")
            }
            guest.dialer.dial()
        }
        harness.onHost { sessions.reopen(tab.id) }
        assertTrue(dialing.await(5, TimeUnit.SECONDS))
        harness.onHost { tabs.close(tab.id) }
        release.countDown()
        assertEquals("s-1", guest.nextClose())
        harness.awaitTrue("nothing owed") { sessions.owedCloses("A").isEmpty() }
    }

    @Test
    fun anAgentAnsweringWithAnotherSessionHasThatOneEndedAndTheTabSaysItsSessionIsGone() {
        val guest = guest()
        connect(guest)
        val tab = opened(guest)
        lose(tab)
        guest.answerWith = "another"
        harness.onHost { sessions.reopen(tab.id) }
        awaitEnd(tab)
        assertEquals("another", guest.nextClose())
        assertTrue(transcript(tab), PtyEnd.Gone.text(TabSession.SOME_HOST) in transcript(tab))

        guest.answerWith = null
        guest.ptys.clear()
        harness.onHost { sessions.reopen(tab.id) }
        assertFalse(guest.nextPty().has("tab"))
    }

    @Test
    fun aDroppedTabWhoseSessionTheAgentDoesNotListEndsAsGoneAndReopensAnew() {
        val guest = guest(tabIds = listOf("s-1", "s-2"))
        connect(guest)
        val tab = opened(guest)
        lose(tab)
        firstTab = false
        linkUp()
        harness.awaitTrue("the end with the reason") {
            tab.drainOutput()
            tab.ended && PtyEnd.Gone.text(TabSession.SOME_HOST) in tab.model.transcript(TerminalModel.Screen.ACTIVE)
        }
        assertEquals("", tab.agentId)
        harness.onHost { sessions.reopen(tab.id) }
        assertFalse(guest.nextPty().has("tab"))
    }

    @Test
    fun anEndedTabStartsAgainBelowItsOldText() {
        val guest = guest(output = "a line of text", tabIds = listOf("s-1", "s-2"))
        connect(guest)
        val tab = opened(guest)
        awaitShown(tab, "a line of text")
        harness.onHost { tab.model.write(FakeGuest.EXIT) }
        awaitEnd(tab)
        assertSame(tab, harness.onHost { sessions.reopen(tab.id) })
        assertFalse(guest.nextPty().has("tab"))
        harness.awaitTrue("the new session's id") { tab.agentId == "s-2" }
        harness.awaitTrue("the output of both") {
            tab.drainOutput()
            tab.model.transcript(TerminalModel.Screen.ACTIVE).split("a line of text").size == 3
        }
    }

    /** Its text would go with its screen, or stand in the way of the shell's. */
    @Test
    fun aTabLeftOnAFullScreenProgramStartsAgainWithoutItsText() {
        val guest = guest(output = "\u001b[?1049hthe editor", tabIds = listOf("s-1", "s-2"), features = Protocol.FEATURES + (Wire.FEATURE_TERMINAL to Wire.TERMINAL_REATTACH_VERSION - 1))
        connect(guest)
        val tab = opened(guest)
        awaitShown(tab, "the editor")
        lose(tab)
        val again = harness.onHost { sessions.reopen(tab.id) }!!
        assertNotSame(tab, again)
        assertEquals(tab.id, again.id)
    }

    @Test
    fun aSwitchClosesNothingAndAnOwedCloseWaitsForItsOwnGuest() {
        var down = true
        val a = guest(tabIds = listOf("a-1", "a-2")) { h -> unreachable.takeIf { down && h.has("tab") } }
        val b = guest(tabIds = listOf("b-1"))
        connect(a)
        val closed = opened(a)
        opened(a)
        a.live = listOf("a-1", "a-2")
        lose(closed)
        harness.onHost { tabs.close(closed.id) }
        assertEquals(listOf("a-1"), sessions.owedCloses("A"))

        harness.onHost { tabs.releaseAll() }
        connect(b, "B")
        linkUp()
        awaitIds("b-1")
        assertEquals(listOf("a-1"), sessions.owedCloses("A"))
        assertNull(b.closes.poll())

        down = false
        harness.onHost { tabs.releaseAll() }
        connect(a, "A")
        linkUp()
        awaitIds("a-2")
        assertEquals(setOf("a-1"), a.closes.toSet())
        assertNull(b.closes.poll())
    }

    @Test
    fun aForgottenGuestIsOwedNothing() {
        val guest = guest { h -> unreachable.takeIf { h.has("tab") } }
        connect(guest)
        val tab = opened(guest)
        lose(tab)
        harness.onHost { tabs.close(tab.id) }
        assertEquals(listOf("s-1"), sessions.owedCloses("A"))
        harness.onHost { sessions.forget("A") }
        assertEquals(emptyList<String>(), sessions.owedCloses("A"))
    }

    @Test
    fun anAgentThatCannotKeepSessionsGetsNewOnesAndIsNotAskedForAList() {
        val guest = guest(features = Protocol.FEATURES + (Wire.FEATURE_TERMINAL to Wire.TERMINAL_REATTACH_VERSION - 1))
        guest.live = listOf("s-9")
        connect(guest)
        val tab = opened(guest)
        lose(tab)
        harness.onHost { sessions.reopen(tab.id) }
        assertFalse(guest.nextPty().has("tab"))

        lose(tab)
        linkUp()
        assertFalse("a new session, not the listed one", guest.nextPty().has("tab"))
        assertEquals(0, guest.listed.get())
    }

    private fun listed(tab: String, profile: String = "shell", command: String = "") = JSONObject().put("tab", tab).put("profile", profile).put("command", command)

    private fun restored(listing: JSONArray): List<String> {
        val guest = guest().apply { this.listing = listing }
        connect(guest)
        linkUp()
        harness.awaitTrue("the restore") { ptyTabs().isNotEmpty() }
        return harness.onHost { ptyTabs().map { it.agentId } }
    }

    @Test
    fun eachWellFormedSessionListedGetsOneTab() {
        val listing = JSONArray()
            .put(listed("twice"))
            .put(listed("twice"))
            .put(listed(""))
            .put("not a session")
            .put(listed("long-profile", profile = "p".repeat(GuestSessions.MAX_PROFILE_CHARS + 1)))
            .put(listed("long-command", command = "c".repeat(GuestSessions.MAX_COMMAND_CHARS + 1)))
            .put(listed("t".repeat(GuestSessions.MAX_TAB_ID_CHARS + 1)))
            .put(listed("kept"))
        assertEquals(listOf("twice", "kept"), restored(listing))
    }

    @Test
    fun aRestoreOpensNoMoreTabsThanAnAgentMayHaveSessions() {
        val ids = (0..Wire.MAX_SESSIONS).map { "s$it" }
        assertEquals(ids.dropLast(1), restored(JSONArray(ids.map { listed(it) })))
    }

    /** Waits for the restore of a [linkUp] whose list is empty, which otherwise leaves no trace. */
    private fun awaitRestored(guest: FakeGuest) = harness.awaitTrue("the sessions asked for") { guest.listed.get() > 0 }.also {
        // Answered after the list, so the restore has it by then.
        assertTrue(harness.onHost { harness.control.request(Wire.TYPE_PING) })
    }

    @Test
    fun noFirstTabWhileHeldBack() {
        firstTab = false
        val guest = guest()
        connect(guest)
        linkUp()
        awaitRestored(guest)
        assertEquals(emptyList<Tab>(), harness.onHost { ptyTabs() })

        guest.live = listOf("s-9")
        linkUp()
        awaitIds("s-9")
    }

    @Test
    fun noFirstTabWhileHeldBackOnAnAgentWithoutSessions() {
        firstTab = false
        val guest = guest(features = Protocol.FEATURES + (Wire.FEATURE_TERMINAL to Wire.TERMINAL_REATTACH_VERSION - 1))
        connect(guest)
        linkUp()
        assertEquals(emptyList<Tab>(), harness.onHost { ptyTabs() })
        firstTab = true
        harness.onHost { sessions.ensureTab() }
        guest.nextPty()
    }

    @Test
    fun ensureTabOpensOneOnce() {
        firstTab = false
        val guest = guest()
        dialer = guest.dialer
        firstTab = true
        harness.onHost { sessions.ensureTab() }
        assertEquals("the link's coming opens it", emptyList<Tab>(), harness.onHost { ptyTabs() })

        firstTab = false
        connect(guest)
        linkUp()
        awaitRestored(guest)
        firstTab = true
        harness.onHost {
            sessions.ensureTab()
            sessions.ensureTab()
        }
        guest.nextPty()
        harness.onHost { sessions.ensureTab() }
        assertEquals(1, harness.onHost { ptyTabs() }.size)
    }

    /** The restore gives that session its tab, beside which a new one would be one too many. */
    @Test
    fun ensureTabWaitsForTheRestore() {
        firstTab = false
        val guest = guest()
        guest.live = listOf("s-9")
        connect(guest)
        harness.onHost {
            sessions.linkUp(harness.scope)
            firstTab = true
            sessions.ensureTab()
        }
        awaitIds("s-9")
    }

    private fun awaitTabs() = harness.awaitTrue("a tab") { ptyTabs().isNotEmpty() }

    @Test
    fun theSessionsAreRestoredOnceTheListedOnesHaveTabs() {
        val guest = guest()
        guest.live = listOf("s-9")
        connect(guest)
        assertFalse(sessions.restored.value)
        linkUp()
        harness.awaitTrue("the restore") { sessions.restored.value }
        assertEquals(listOf("s-9"), harness.onHost { ptyTabs().map { it.agentId } })
    }

    @Test
    fun aFailedListLeavesTheSessionsUnrestored() {
        val guest = guest()
        guest.listFails = true
        connect(guest)
        linkUp()
        awaitTabs()
        assertFalse(harness.onHost { sessions.restored.value })
    }

    @Test
    fun anAgentThatCannotKeepSessionsHasNoneToRestore() {
        connect(guest(features = Protocol.FEATURES + (Wire.FEATURE_TERMINAL to Wire.TERMINAL_REATTACH_VERSION - 1)))
        linkUp()
        assertTrue(harness.onHost { sessions.restored.value })
    }

    @Test
    fun onlyALinkedAgentThatReattachesIsKnownToKeepSessions() {
        assertFalse("no link", sessions.kept)
        connect(guest())
        assertTrue(sessions.kept)
    }

    @Test
    fun anAgentBelowReattachIsNotSaidToKeepSessions() {
        connect(guest(features = Protocol.FEATURES + (Wire.FEATURE_TERMINAL to Wire.TERMINAL_REATTACH_VERSION - 1)))
        assertFalse(sessions.kept)
    }

    @Test
    fun aLinkGoneBeforeTheRestoreLeavesTheSessionsUnrestored() {
        dialer = guest().dialer
        linkUp()
        assertFalse(harness.onHost { sessions.restored.value })
    }

    @Test
    fun aNewLinksListHasToArriveAgain() {
        val guest = guest()
        connect(guest)
        linkUp()
        harness.awaitTrue("the restore") { sessions.restored.value }
        guest.listFails = true
        val before = guest.listed.get()
        linkUp()
        assertFalse(harness.onHost { sessions.restored.value })
        harness.awaitTrue("the second list asked for") { guest.listed.get() > before }
        assertTrue(harness.onHost { harness.control.request(Wire.TYPE_PING) })
        assertFalse(harness.onHost { sessions.restored.value })
    }

    @Test
    fun aNewSessionsIdBumpsTheTabsRevision() {
        val guest = guest()
        connect(guest)
        val before = harness.onHost { tabs.revision.value }
        val tab = opened(guest)
        harness.awaitTrue("the bump") { tabs.revision.value == before + 1 }
        assertEquals("s-1", tab.agentId)
    }

    @Test
    fun aTabSaysHowItCameToBe() {
        val guest = guest(tabIds = listOf("s-1", "s-2"))
        connect(guest)
        linkUp()
        awaitIds("s-1")
        opened(guest)
        guest.live = listOf("s-1", "s-2", "s-9")
        linkUp()
        awaitIds("s-1", "s-2", "s-9")
        assertEquals(listOf(Origin.First, Origin.User, Origin.Restored), harness.onHost { ptyTabs().map { it.origin } })
    }

    @Test
    fun closingADroppedTabEndsTheSessionTheAgentKept() {
        val guest = guest()
        connect(guest)
        val tab = opened(guest)
        lose(tab)
        harness.onHost { tabs.close(tab.id) }
        assertEquals("s-1", guest.nextClose())
    }

    @Test
    fun aLostTabsSessionIsGoneOnceTheAgentThereKeepsNone() {
        val before = guest()
        connect(before)
        val tab = opened(before)
        lose(tab)
        assertTrue(tab.session!!.canContinue)
        harness.control.stop()
        connect(guest(features = Protocol.FEATURES - Wire.FEATURE_TERMINAL))
        linkUp()
        assertFalse(tab.session!!.canContinue)
        assertTrue(tab in tabs.all())
    }

    /** Connects to an agent that came back without the sessions of the one before, and waits for the new shell. */
    private fun comeBack(again: FakeGuest) {
        harness.control.stop()
        connect(again)
        linkUp()
        assertFalse(again.nextPty().has("tab"))
    }

    private fun awaitShown(tab: Tab, text: String) = harness.awaitTrue("$text in ${tab.id}") {
        tab.drainOutput()
        text in tab.model.transcript(TerminalModel.Screen.ACTIVE)
    }

    @Test
    fun theFirstShellTakesThePlaceOfAPageWhoseSessionIsGoneBelowItsText() {
        val before = guest(output = "old text")
        connect(before)
        val tab = opened(before)
        awaitShown(tab, "old text")
        lose(tab)
        comeBack(guest(output = "new prompt", tabIds = listOf("s-2")))
        awaitShown(tab, "new prompt")
        assertEquals(listOf(tab), harness.onHost { ptyTabs() })
        assertTrue(transcript(tab), transcript(tab).indexOf("old text") in 0 until transcript(tab).indexOf("new prompt"))
        harness.awaitTrue("the new session's id") { tab.agentId == "s-2" }
    }

    @Test
    fun onlyTheOneUsedLastStartsAgainByItself() {
        val before = guest(tabIds = listOf("s-1", "s-2", "s-3"))
        connect(before)
        val left = List(3) { opened(before) }
        harness.onHost { listOf(left[2], left[0], left[1]).forEach { tabs.focusChanged(it.id) } }
        left.forEach(::lose)
        val again = guest(tabIds = listOf("s-4"))
        comeBack(again)
        assertEquals(left, harness.onHost { ptyTabs() })
        assertEquals(listOf(left[1]), harness.onHost { ptyTabs().filter { it.model.running } })
        assertNull("a second shell", again.ptys.poll())
    }

    @Test
    fun aGuestWhoseAgentStoppedKeepingSessionsGetsItsShellInPlaceToo() {
        val before = guest()
        connect(before)
        val tab = opened(before)
        lose(tab)
        comeBack(guest(features = Protocol.FEATURES + (Wire.FEATURE_TERMINAL to Wire.TERMINAL_REATTACH_VERSION - 1), tabIds = listOf("s-2")))
        assertEquals(listOf(tab), harness.onHost { ptyTabs() })
    }

    /** How the tabs came to be once the guest has a shell again, after [leave], which leaves an ended tab. */
    private fun afterLeaving(leave: (FakeGuest) -> Tab): List<Origin> {
        val before = guest()
        connect(before)
        val tab = leave(before)
        comeBack(guest(tabIds = listOf("s-2")))
        assertFalse(tab.model.running)
        return harness.onHost { ptyTabs().map { it.origin } }
    }

    @Test
    fun aPageWhoseProgramEndedKeepsItsPlace() {
        val left = afterLeaving { guest ->
            opened(guest).also {
                harness.onHost { it.model.write(FakeGuest.EXIT) }
                awaitEnd(it)
            }
        }
        assertEquals(listOf(Origin.User, Origin.First), left)
    }

    /** Two terminals whose programs ended, with the link gone since. */
    private fun twoExited(): List<Tab> {
        val before = guest(tabIds = listOf("s-1", "s-2"))
        connect(before)
        val left = List(2) { opened(before) }
        for (tab in left) {
            harness.onHost { tab.model.write(FakeGuest.EXIT) }
            awaitEnd(tab)
        }
        harness.control.stop()
        return left
    }

    @Test
    fun theTerminalAskedForWithoutALinkStartsAgainWithTheNextAndNoOther() {
        val left = twoExited()
        val focused = mutableListOf<Int>()
        harness.onHost {
            tabs.onStartedAgain = { focused += it.id }
            sessions.reopenLater(left[0].id)
        }
        val again = guest(tabIds = listOf("s-3"))
        comeBack(again)
        assertEquals(left, harness.onHost { ptyTabs() })
        assertEquals(listOf(left[0]), harness.onHost { ptyTabs().filter { it.model.running } })
        assertEquals(listOf(left[0].id), harness.onHost { focused.toList() })
        assertNull("a second shell", again.ptys.poll())
    }

    @Test
    fun aTerminalAskedForStartsAgainOnAnAgentWithoutSessionsToo() {
        val left = twoExited()
        harness.onHost { sessions.reopenLater(left[1].id) }
        comeBack(guest(features = Protocol.FEATURES + (Wire.FEATURE_TERMINAL to Wire.TERMINAL_REATTACH_VERSION - 1), tabIds = listOf("s-3")))
        assertEquals(listOf(left[1]), harness.onHost { ptyTabs().filter { it.model.running } })
    }

    @Test
    fun aTerminalAskedForIsStartedOnceAndNotIfItWasClosed() {
        val left = twoExited()
        harness.onHost {
            left.forEach { sessions.reopenLater(it.id) }
            tabs.close(left[0].id)
        }
        comeBack(guest(tabIds = listOf("s-3")))
        harness.onHost { left[1].model.write(FakeGuest.EXIT) }
        awaitEnd(left[1])
        harness.control.stop()
        comeBack(guest(tabIds = listOf("s-4")))
        assertFalse(left[1].model.running)
        assertEquals(listOf(Origin.User, Origin.First), harness.onHost { ptyTabs().map { it.origin } })
    }

    /** As over an open menu, while the agent is still asked for its sessions. */
    @Test
    fun aTerminalAskedForThatWasStartedMeanwhileIsNotStartedAgainOnceItExited() {
        val left = twoExited()
        harness.onHost { sessions.reopenLater(left[0].id) }
        connect(guest(tabIds = listOf("s-3")))
        assertSame(left[0], harness.onHost { sessions.reopen(left[0].id) })
        harness.onHost { left[0].model.write(FakeGuest.EXIT) }
        awaitEnd(left[0])
        comeBack(guest(tabIds = listOf("s-4")))
        assertFalse(left[0].model.running)
    }

    @Test
    fun aLinkThatDropsBeforeItsSessionsAreListedLeavesTheTerminalsAskedForToTheNext() {
        val left = twoExited()
        harness.onHost { left.forEach { sessions.reopenLater(it.id) } }
        val short = guest().apply { holdList = CountDownLatch(1) }
        connect(short)
        val restore = Job()
        harness.onHost { sessions.linkUp(CoroutineScope(harness.scope.coroutineContext + restore)) }
        harness.awaitTrue("the request") { short.listed.get() > 0 }
        dialer = AgentDialer { throw IOException("unreachable") }
        harness.control.stop()
        runBlocking { withTimeout(FeatureHarness.TIMEOUT_MS) { restore.children.forEach { it.join() } } }
        short.holdList!!.countDown()

        connect(guest(tabIds = listOf("s-3", "s-4")))
        linkUp()
        harness.awaitTrue("both of them") {
            left.forEach { it.drainOutput() }
            left.map { it.agentId }.toSet() == setOf("s-3", "s-4")
        }
        assertEquals("and no other", left, harness.onHost { ptyTabs() })
    }

    /** The link can be gone by the time it's told of. */
    @Test
    fun aTerminalAskedForIsTheOneThatALinkGoneAtOnceLeavesToTheNext() {
        val left = twoExited()
        harness.onHost { sessions.reopenLater(left[0].id) }
        val again = guest(tabIds = listOf("s-3", "s-4"))
        dialer = again.dialer
        linkUp()
        connect(again)
        linkUp()
        harness.awaitTrue("the one asked for") { left[0].model.running }
        assertEquals("and no first one beside it", left, harness.onHost { ptyTabs() })
    }

    /** Nobody looks at a guest that a job booted, and a terminal there would keep it on after the job. */
    @Test
    fun aTerminalAskedForIsHeldBackAsAFirstOneIs() {
        val left = twoExited()
        harness.onHost { sessions.reopenLater(left[0].id) }
        firstTab = false
        val guest = guest(tabIds = listOf("s-3"))
        connect(guest)
        linkUp()
        awaitRestored(guest)
        assertFalse(left[0].model.running)

        firstTab = true
        harness.onHost { sessions.ensureTab() }
        assertTrue(left[0].model.running)
        assertEquals("and no first one beside it", left, harness.onHost { ptyTabs() })
    }

    /** It could be anything: nobody asked for it to run again. */
    @Test
    fun aPageOfAnotherCommandIsNotStartedAgain() {
        val left = afterLeaving { guest ->
            harness.onHost { sessions.open(command = "/bin/deploy") }!!.also {
                guest.nextPty()
                harness.awaitTrue("the session's id") { it.agentId.isNotEmpty() }
                lose(it)
            }
        }
        assertEquals(listOf(Origin.User, Origin.First), left)
    }

    /** The model can't change its engine, and "Engine for new terminals" is what the person went for. */
    @Test
    fun aPageOfAnotherEngineThanNewTerminalsGetIsNotStartedAgain() {
        val left = afterLeaving { guest ->
            opened(guest).also {
                lose(it)
                tabEngine = FakeEngine("another")
            }
        }
        assertEquals(listOf(Origin.User, Origin.First), left)
    }

    @Test
    fun aFullScreenProgramsLastScreenIsLeftAsItIs() {
        val before = guest(output = "\u001b[?1049hthe editor")
        connect(before)
        val tab = opened(before)
        awaitShown(tab, "the editor")
        lose(tab)
        comeBack(guest(tabIds = listOf("s-2")))
        assertEquals(listOf(Origin.User, Origin.First), harness.onHost { ptyTabs().map { it.origin } })
        assertTrue(transcript(tab), "the editor" in transcript(tab))
    }

    /** What follows the tabs takes a running one for someone's use of the guest, as the app's jobs do. */
    @Test
    fun aGoneTabNeverCountsAsRunning() {
        val before = guest()
        connect(before)
        val tab = opened(before)
        lose(tab)
        harness.control.stop()
        connect(guest(features = Protocol.FEATURES - Wire.FEATURE_TERMINAL))
        val seen = mutableListOf<Boolean>()
        harness.onHost {
            val following = CoroutineScope(Dispatchers.Unconfined).launch { tabs.revision.collect { seen += tab.model.running } }
            sessions.linkUp(harness.scope)
            following.cancel()
        }
        assertTrue("the end is told", seen.size > 1)
        assertFalse(true in seen)
        assertTrue(transcript(tab), PtyEnd.Gone.text(TabSession.SOME_HOST) in transcript(tab))
    }
}
