package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Requirement
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where a real [GuiSession] shows its windows with the shell on and off. */
class ShellWindowsTest : SessionRig() {
    private fun inApp() = session.windows.value.inApp.map { it.id }

    private fun ownTask() = session.windows.value.ownTask.map { it.id }

    @Test
    fun aNewWindowOpensATaskWithTheShellOff() {
        connect()
        settle { toplevel(FOOT, "foot") }
        assertEquals(listOf(FOOT), tasks.opened)
        assertEquals(listOf(FOOT), ownTask())
        assertEquals(emptyList<WindowTab>(), session.tabWindows.value)
    }

    @Test
    fun aTerminalsNewWindowIsPickedWithTheShellOff() {
        connect()
        settle { toplevel(FOOT, "foot", tab = "aaaa") }
        assertEquals(FOOT, next(picked))
        assertEquals(listOf(FOOT), inApp())
    }

    @Test
    fun aNewWindowInTheShellOpensNoTaskAndIsNotPicked() {
        session.shell = true
        connect()
        settle { toplevel(FOOT, "foot").toplevel(TERM, "term", tab = "aaaa") }
        assertEquals(emptyList<Int>(), tasks.opened)
        assertNull(picked.poll())
        assertEquals(listOf(FOOT, TERM), inApp())
        assertEquals(emptyMap<Int, Boolean>(), tasks.notified)
    }

    @Test
    fun aNewShellWindowNotifiesWhilePocketnixIsHidden() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        tasks.visible = false
        settle { toplevel(TERM, "term") }
        assertEquals("only the new one, for the main screen", mapOf(TERM to true), tasks.notified)
        assertEquals("the compositor its tap names", mapOf(TERM to "i-1"), tasks.notifiers)
    }

    @Test
    fun bindingAWindowTakesBackItsNotification() {
        session.shell = true
        connect()
        tasks.visible = false
        settle { toplevel(FOOT, "foot") }
        assertTrue(session.bindTab(Host(FOOT), FOOT))
        assertEquals(emptyMap<Int, Boolean>(), tasks.notified)
    }

    @Test
    fun aPoppedOutWindowGetsATaskAndNoMoveReachesTheGuest() {
        session.shell = true
        connect { toplevel(FOOT, "foot", tab = "aaaa").toplevel(TERM, "term") }
        session.move(FOOT, "")
        idle()
        assertEquals(listOf(FOOT), tasks.opened)
        assertEquals(listOf(TERM), inApp())
        assertEquals(listOf(FOOT), ownTask())
        assertFalse("the strip can't bind it", session.bindTab(Host(FOOT), FOOT))
        assertTrue(session.bind(Host(FOOT), 7, "i-1", FOOT))
        session.requestClose(TERM)
        awaitTrue("the close, sent after") { heard.any { it.optString("type") == "close" } }
        assertFalse(heard.any { it.optString("type") == "move" })
    }

    @Test
    fun aWindowMovedBackIsPickedAndItsTaskEnds() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        session.popOut(FOOT)
        idle()
        val activity = Host(FOOT)
        assertTrue(session.bind(activity, 7, "i-1", FOOT))
        session.move(FOOT, "aaaa")
        assertEquals(FOOT, next(picked))
        assertTrue(activity.dismissed)
        assertEquals(listOf(FOOT), inApp())
        assertTrue(session.bindTab(Host(FOOT), FOOT))
    }

    @Test
    fun aPoppedOutWindowStaysOutOverAReconnect() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        session.popOut(FOOT)
        conn.output.close()
        awaitTrue("the drop") { !session.windows.value.complete }
        assertEquals("kept, though it can't be told", listOf(FOOT), ownTask())
        accept("i-1") { toplevel(FOOT, "foot") }
        assertEquals(listOf(FOOT), ownTask())
    }

    @Test
    fun aNewCompositorsWindowOfAPoppedOutIdIsInTheShell() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        session.popOut(FOOT)
        conn.output.close()
        awaitTrue("the drop") { !session.windows.value.complete }
        accept("i-2") { toplevel(FOOT, "other") }
        assertEquals(listOf("other" to "i-2"), session.windows.value.inApp.map { it.title to it.instance })
        assertEquals(emptyList<Int>(), ownTask())
    }

    @Test
    fun turningTheShellOnTakesInWhatHasNoTask() {
        connect { toplevel(FOOT, "foot").toplevel(TERM, "term", tab = "aaaa").toplevel(WAITING, "waiting") }
        assertTrue(session.bind(Host(FOOT), 7, "i-1", FOOT))
        session.shell = true
        assertEquals(listOf(TERM, WAITING), inApp())
        assertEquals(listOf(FOOT), ownTask())
    }

    @Test
    fun turningTheShellOffGivesEachWindowItsOldPlace() {
        session.shell = true
        connect { toplevel(FOOT, "foot").toplevel(TERM, "term", tab = "aaaa") }
        session.popOut(TERM)
        idle()
        val activity = Host(TERM)
        assertTrue(session.bind(activity, 7, "i-1", TERM))
        tasks.opened.clear()
        session.shell = false
        idle()
        assertEquals(listOf(FOOT), tasks.opened)
        assertTrue("its terminal's tab has it", activity.dismissed)
        assertEquals(listOf(TERM), session.tabWindows.value.map { it.id })
    }

    @Test
    fun aGuestsActivationIsNotTheUsersPick() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        guest { json(JSONObject().put("type", "activate").put("window", FOOT)) }
        assertEquals(FOOT, next(pickedByGuest))
        assertNull(picked.poll())
    }

    @Test
    fun aDockedWindowPopsOutOfTheShell() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        session.showOnMonitor(FOOT)
        idle()
        assertEquals(listOf(FOOT), tasks.opened)
        assertEquals(2, session.monitorOf(FOOT)?.displayId)
        session.popIn(FOOT)
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun aLateUnbindLeavesTheNewerHost() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        val old = Host(FOOT)
        val new = Host(FOOT)
        assertTrue(session.bindTab(old, FOOT))
        assertTrue(session.bindTab(new, FOOT))
        assertTrue(old.dismissed)
        session.unbind(old, userClosed = false)
        session.unbind(old, userClosed = false)
        session.windowState(new, WindowState(FOOT, 640, 480, 1f, focused = true, visible = true, maximized = true))
        awaitTrue("the newer host's state") { heard.any { it.optString("type") == "window" && it.optInt("width") == 640 } }
        assertFalse(new.dismissed)
    }

    @Test
    fun aPageOfAnEarlierCompositorsWindowBindsNoOther() {
        session.shell = true
        connect(instance = "i-2") { toplevel(FOOT, "foot") }
        assertFalse(session.bindTab(Host(FOOT), FOOT, "i-1"))
        assertTrue(session.bindTab(Host(FOOT), FOOT, "i-2"))
    }

    @Test
    fun whoHearsOfReadyHoldsUpNoOneElse() {
        val asked = CountDownLatch(1)
        val free = CompletableFuture<Boolean>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            scope.launch {
                session.ready.first { it }
                // Another thread asks the session something meanwhile, as input does.
                thread {
                    session.windowTitles()
                    asked.countDown()
                }
                free.complete(asked.await(TIMEOUT_S / 2, TimeUnit.SECONDS))
            }
            connect()
            assertTrue(free.get(TIMEOUT_S, TimeUnit.SECONDS))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aWindowSaysWhatOpenedItAndWhere() {
        connect { toplevel(FOOT, "foot", app = "foot.desktop") }
        settle { toplevel(TERM, "term", app = "term.desktop", launch = "l-1", tab = "aaaa") }
        val local = GuestRecord.LOCAL_ID
        assertEquals(
            listOf(WindowTab(TERM, "aaaa", "term", app = "term.desktop", launch = "l-1", host = local, instance = "i-1", restored = false)),
            session.windows.value.inApp
        )
        assertEquals(
            listOf(WindowTab(FOOT, "", "foot", app = "foot.desktop", launch = "", host = local, instance = "i-1", restored = true)),
            session.windows.value.ownTask
        )
    }

    @Test
    fun aWindowKeepsTheGuestItWasMadeIn() {
        connect { toplevel(FOOT, "foot") }
        guest = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "h", 1, "", "", null)
        settle { toplevel(FOOT, "renamed").toplevel(TERM, "term") }
        assertEquals(listOf("renamed" to GuestRecord.LOCAL_ID, "term" to GuestRecord.LOCAL_ID), session.windows.value.ownTask.map { it.title to it.host })
    }

    @Test
    fun aStillIsTheWindowsSizeAtItsScale() {
        connect { toplevel(FOOT, "foot", width = 8, height = 4) }
        assertNull("nothing drawn yet", session.stillOf(FOOT, 0.5f))
        settle { surface(SURFACE, FOOT).full(SURFACE, FOOT, 8, 4, ByteArray(8 * 4 * 4) { 9 }) }
        val still = checkNotNull(session.stillOf(FOOT, 0.5f))
        assertEquals(4 to 2, still.width to still.height)
        assertNull("no such window", session.stillOf(TERM, 0.5f))
    }

    @Test
    fun openingAnAppRaisesItsNewestWindow() {
        session.shell = true
        connect { toplevel(FOOT, "one", app = "foot").toplevel(TERM, "two", app = "foot").toplevel(WAITING, "other", app = "gtk") }
        assertEquals(AppOpening.Raised(TERM), session.openApp("foot"))
        assertEquals(TERM, next(picked))
    }

    @Test
    fun openingAnAppWithoutAWindowLaunchesIt() {
        connect()
        val opening = session.openApp("foot") as AppOpening.Launched
        assertEquals("foot", opening.launch.app)
        awaitTrue("the launch") { heard.any { it.optString("type") == "launch" && it.optString("id") == opening.launch.id } }
    }

    @Test
    fun anAppOpenedBeforeTheReplayGoesToItsWindow() {
        session.shell = true
        val launch = (session.openApp("foot") as AppOpening.Launched).launch
        connect { toplevel(FOOT, "one", app = "foot").toplevel(TERM, "two", app = "foot") }
        awaitTrue("the window") { launch.state.value == LaunchState.Activated(TERM) }
        assertFalse(heard.any { it.optString("type") == "launch" })
    }

    @Test
    fun aNewWindowOrAnActionLaunchesAnOpenApp() {
        connect { toplevel(FOOT, "one", app = "foot") }
        assertTrue(session.openApp("foot", newWindow = true) is AppOpening.Launched)
        assertEquals("private", (session.openApp("foot", action = "private") as AppOpening.Launched).launch.action)
    }

    @Test
    fun openingAnAppSaysWhatTheGuestStillNeeds() {
        missing = listOf(Requirement("avf.grant.manage", satisfied = false, fix = "grant it"))
        assertEquals(AppOpening.Missing(missing), session.openApp("foot"))
    }

    @Test
    fun aWindowTheUserWaitedForIsNotRestoredByAReconnect() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        val launch = session.launch("term", "")
        conn.output.close()
        awaitTrue("the drop") { !session.windows.value.complete }
        accept("i-1") { toplevel(FOOT, "foot").toplevel(TERM, "term", launch = launch.id).toplevel(WAITING, "other", launch = "elsewhere") }
        assertEquals(listOf(FOOT to true, TERM to false, WAITING to true), session.windows.value.inApp.map { it.id to it.restored })
    }

    @Test
    fun aReplaysWindowsComeAllAtOnce() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        conn.output.close()
        awaitTrue("the drop") { !session.windows.value.complete }
        begin("i-1") { toplevel(FOOT, "foot").toplevel(TERM, "term") }
        awaitTrue("the replay so far") { session.tabWindows.value.map { it.id } == listOf(FOOT, TERM) }
        assertEquals(listOf(FOOT), inApp())
        assertFalse(session.windows.value.complete)
        guest { ready() }
        awaitTrue("the replay's end") { session.windows.value.complete }
        assertEquals(listOf(FOOT, TERM), inApp())
    }

    @Test
    fun aStoppedLinksLateEndLeavesTheNextOnesWindows() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        session.disconnected(null)
        settle { toplevel(TERM, "term") }
        assertEquals(listOf(FOOT, TERM), inApp())
        assertTrue(session.windows.value.complete)
    }

    @Test
    fun anotherGuestsListIsNotCompleteByTheLastOnes() {
        connect { toplevel(FOOT, "foot") }
        guest = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "h", 1, "", "", null)
        session.guestChanged()
        assertEquals("desk" to false, session.windows.value.let { it.host to it.complete })
    }

    @Test
    fun aPageHearsWhetherItsWindowIsFullScreen() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        settle { json(JSONObject().put("type", "toplevel-request").put("id", FOOT).put("request", "fullscreen")) }
        val page = Host(FOOT)
        val whileMade = main.submit(Callable { session.bindTab(page, FOOT, "i-1") to page.fullscreen.toList() })
        assertEquals("bound, but not told yet", true to emptyList<Boolean>(), whileMade.get(TIMEOUT_S, TimeUnit.SECONDS))
        idle()
        assertEquals(listOf(true), page.fullscreen)
        session.setFullscreen(FOOT, false)
        assertEquals(listOf(true, false), page.fullscreen)
        assertFalse(session.fullscreen(FOOT))
    }

    @Test
    fun onlyWhatShowsAWindowGetsItsStill() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        var asked = 0
        session.still(Host(FOOT), 0.5f) {
            assertNull(it)
            asked++
        }
        assertEquals("answered at once", 1, asked)
    }

    @Test
    fun aWindowOfItsOwnMovesToTheShell() {
        session.shell = true
        connect { toplevel(FOOT, "foot", tab = "aaaa") }
        session.popOut(FOOT)
        idle()
        assertTrue(session.bind(Host(FOOT), 7, "i-1", FOOT))
        val move = moveIn(session, FOOT, targets = emptyList())
        assertEquals("Move to shell", move.label)
        assertTrue("with no terminal running", move.enabled)
        move.run()
        assertEquals(FOOT, next(picked))
        assertEquals(listOf(FOOT), inApp())
        assertNull(pickedByGuest.poll())
    }

    @Test
    fun aWindowOfItsOwnMovesToARunningTerminalWithTheShellOff() {
        connect { toplevel(FOOT, "foot") }
        val move = moveIn(session, FOOT, listOf(WindowTarget("aaaa", "zsh")))
        assertEquals("Move to a terminal tab", move.label)
        move.children.single { it.label == "zsh" }.run()
        awaitTrue("the move") { heard.any { it.optString("type") == "move" && it.optInt("id") == FOOT && it.optString("tab") == "aaaa" } }
        assertFalse("nowhere to go", moveIn(session, FOOT, targets = emptyList()).enabled)
    }

    @Test
    fun aWatchedSplashGoesToItsWindowInTheStrip() {
        session.shell = true
        connect()
        val id = (session.openApp("foot") as AppOpening.Launched).launch.id
        settle { toplevel(FOOT, "foot", app = "foot", launch = id) }
        assertNull("not before the splash says so", picked.poll())
        session.raiseLaunched(FOOT, opened = true, watching = true)
        assertEquals(FOOT, next(picked))
    }

    /** The windows in the strip once a splash may bring FOOT forward, with pocketnix in sight or not. */
    private fun raisable(scope: CoroutineScope, visible: StateFlow<Boolean>) = CompletableFuture<List<Int>>().also { done ->
        scope.launch {
            session.awaitRaisable(FOOT, visible)
            done.complete(inApp())
        }
    }

    @Test
    fun aSplashOutOfSightWaitsUntilPocketnixIsSeen() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        val visible = MutableStateFlow(false)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val done = raisable(scope, visible)
            assertFalse(done.isDone)
            visible.value = true
            assertEquals(listOf(FOOT), done.get(TIMEOUT_S, TimeUnit.SECONDS))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aSplashOutOfSightEndsWithItsWindow() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val done = raisable(scope, MutableStateFlow(false))
            assertFalse(done.isDone)
            settle { json(JSONObject().put("type", "toplevel-removed").put("id", FOOT)) }
            assertTrue(done.isDone)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aSplashWaitsForTheReplayThatBringsItsWindow() {
        session.shell = true
        session.start(agent.dialer, hashes = false)
        begin("i-1") { toplevel(FOOT, "foot") }
        awaitTrue("the window") { session.tabWindows.value.map { it.id } == listOf(FOOT) }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            val done = raisable(scope, MutableStateFlow(true))
            assertFalse(done.isDone)
            guest { ready() }
            assertEquals(listOf(FOOT), done.get(TIMEOUT_S, TimeUnit.SECONDS))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aSplashTheUserLeftTakesThemNowhere() {
        session.shell = true
        connect { toplevel(FOOT, "foot").toplevel(TERM, "term") }
        session.raiseLaunched(FOOT, opened = true, watching = false)
        session.raiseLaunched(TERM, opened = false, watching = false)
        assertEquals("an activation is the guest's", TERM, next(pickedByGuest))
        assertNull(picked.poll())
        assertNull(pickedByGuest.poll())
    }

    @Test
    fun aSplashRaisesAWindowElsewhereWithTheShellOff() {
        connect { toplevel(FOOT, "foot", tab = "aaaa") }
        session.raiseLaunched(FOOT, opened = false, watching = false)
        assertEquals(FOOT, next(picked))
    }

    @Test
    fun aLaunchIsToldOfButNotARaise() {
        session.shell = true
        connect { toplevel(FOOT, "one", app = "foot") }
        session.openApp("foot")
        assertEquals(emptyList<String>(), launched)
        val opening = session.openApp("foot", newWindow = true) as AppOpening.Launched
        assertEquals(listOf(opening.launch.id), launched)
    }

    @Test
    fun aStillIsDrawnWhileCommitsGoOnAndShowsNoneOfThem() {
        session.shell = true
        connect { toplevel(FOOT, "foot", width = 2, height = 1) }
        settle { surface(SURFACE, FOOT).full(SURFACE, FOOT, 2, 1, ByteArray(8) { 9 }) }
        val page = Host(FOOT)
        assertTrue(session.bindTab(page, FOOT))
        val drawing = CompletableFuture<ByteArray>()
        val committed = CountDownLatch(1)
        val drawn = CompletableFuture<List<Byte>>()
        stills.drawing = {
            drawing.complete(it.pixels)
            committed.await(TIMEOUT_S, TimeUnit.SECONDS)
            drawn.complete(it.pixels.toList())
        }
        session.still(page, 1f) {}
        drawing.get(TIMEOUT_S, TimeUnit.SECONDS)
        settle { commit(SURFACE, FOOT, 2, 1, listOf(intArrayOf(1, 0, 1, 1)), ByteArray(4) { 5 }, seq = 2) }
        committed.countDown()
        assertEquals(List(8) { 9.toByte() }, drawn.get(TIMEOUT_S, TimeUnit.SECONDS))
        assertEquals("one copy of the one surface", listOf(8), stills.copies)
    }
}
