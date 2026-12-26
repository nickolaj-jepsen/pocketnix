package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.gui.AppEntry
import dev.nickolaj.pocketnix.gui.AppOpening
import dev.nickolaj.pocketnix.gui.GuiMessage
import dev.nickolaj.pocketnix.gui.LaunchState
import dev.nickolaj.pocketnix.gui.Launches
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppOpenerTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())
    private val foot = AppEntry("foot", "Foot")
    private val strip = MutableStateFlow(Strip("phone"))
    private val guest = MutableStateFlow<GuestRecord>(GuestRecord.Local("Phone", "avf"))
    private var n = 0
    private val launches = Launches({}) { "l${++n}" }

    /** What [AppOpener] had opened, as "app action", with a + for a new window. */
    private val opened = ArrayList<String>()
    private var missing = emptyList<Requirement>()
    private var raises = false
    private val desktop = CompletableDeferred<() -> Unit>()

    private val opener = AppOpener(scope, strip, ::send, guest, { missing }, ::openApp, launches, { id -> key("$id").takeIf { strip.value.columnOf(it) != null } }) { desktop.await() }

    @After fun end() = scope.cancel()

    private fun send(e: StripEvent) {
        strip.value = strip.value.reduce(e)
    }

    private fun openApp(app: String, action: String, newWindow: Boolean): AppOpening {
        opened += "$app $action".trim() + if (newWindow) "+" else ""
        return when {
            missing.isNotEmpty() -> AppOpening.Missing(missing)
            raises -> AppOpening.Raised(1)
            else -> AppOpening.Launched(launches.start(app, action))
        }
    }

    private fun key(id: String) = WindowKey("phone", WindowKind.WINDOW, id)

    /** The guest has windows [ids], of which [new] is the one that launch [launch] opened. */
    private fun windows(vararg ids: String, new: String = "", launch: String = "") = send(
        StripEvent.Windows("phone", setOf(WindowKind.WINDOW), ids.map { Seen(key(it), it, "", if (it == new) Origin.Guest("", launch) else Origin.Restored) }, emptySet(), complete = true)
    )

    private fun go(to: Target) = send(StripEvent.Go(to, By.USER))

    private fun ids() = opener.openings.value.map { it.id }

    private fun activated(launch: String, window: Int) = launches.activate(GuiMessage.Activate(window, launch))

    @Test
    fun theLaunchedWindowTakesTheFocus() {
        windows("1")
        go(Target.Launcher)
        opener.open(foot)
        windows("1", "2", new = "2", launch = "l1")
        assertEquals(key("2"), strip.value.focusedKey)
    }

    @Test
    fun theWindowDoesNotTakeTheFocusFromAPersonWhoLeft() {
        windows("1")
        go(Target.Launcher)
        opener.open(foot)
        go(Target.Window(key("1")))
        windows("1", "2", new = "2", launch = "l1")
        assertEquals(key("1"), strip.value.focusedKey)
    }

    @Test
    fun theOverviewLeadsToTheLauncherFirst() {
        windows("1")
        go(Target.Window(key("1")))
        opener.open(foot, toLauncher = true)
        assertEquals(Focus.Launcher, strip.value.focus)
        windows("1", "2", new = "2", launch = "l1")
        assertEquals(key("2"), strip.value.focusedKey)
    }

    private fun row() = strip.value.shown.map { it.current?.saved }

    @Test
    fun theOverviewOpensItBesideThePageInTheMiddle() {
        windows("1", "2")
        go(Target.Window(key("1")))
        opener.open(foot, toLauncher = true)
        windows("1", "2", "3", new = "3", launch = "l1")
        assertEquals(listOf("1", "3", "2"), row())
        assertEquals(key("3"), strip.value.focusedKey)
    }

    @Test
    fun aSecondTryGoesBesideThatPageToo() {
        windows("1", "2")
        go(Target.Window(key("1")))
        opener.open(foot, toLauncher = true)
        launches.failed(GuiMessage.LaunchFailed("l1", LaunchState.EXEC, "no such file"))
        opener.retry("l1")
        windows("1", "2", "3", new = "3", launch = "l2")
        assertEquals(listOf("1", "3", "2"), row())
    }

    @Test
    fun theLauncherOpensItAtTheEnd() {
        windows("1", "2")
        go(Target.Launcher)
        opener.open(foot)
        windows("1", "2", "3", new = "3", launch = "l1")
        assertEquals(listOf("1", "2", "3"), row())
    }

    @Test
    fun anActivatedWindowIsGoneToAsThePersonsPick() {
        windows("1", "2")
        go(Target.Launcher)
        val before = strip.value.moves
        opener.open(foot)
        activated("l1", 1)
        assertEquals(key("1"), strip.value.focusedKey)
        assertEquals(before + 1, strip.value.moves)
        assertEquals(emptyList<String>(), ids())
    }

    @Test
    fun anActivatedWindowLeavesAPersonWhoMovedAlone() {
        windows("1", "2")
        go(Target.Launcher)
        opener.open(foot)
        go(Target.Window(key("2")))
        activated("l1", 1)
        assertEquals(key("2"), strip.value.focusedKey)
        assertEquals(emptyList<String>(), ids())
    }

    @Test
    fun anActivatedWindowWaitsForTheFingerOnTheStrip() {
        windows("1", "2")
        go(Target.Launcher)
        opener.open(foot)
        send(StripEvent.Held)
        activated("l1", 1)
        assertEquals(true, strip.value.held)
        assertEquals(Focus.Launcher, strip.value.focus)
        send(StripEvent.Settled(Focus.Launcher))
        assertEquals(key("1"), strip.value.focusedKey)
    }

    @Test
    fun aRaisedWindowLeavesNothingToWaitFor() {
        raises = true
        opener.open(foot)
        assertEquals(listOf("foot"), opened)
        assertEquals(emptyList<String>(), ids())
        assertEquals(0, opener.told.value)
    }

    @Test
    fun whatIsMissingIsToldOfInTheLauncher() {
        windows("1")
        go(Target.Window(key("1")))
        missing = listOf(Requirement("disk", satisfied = false, fix = "Push a disk image"))
        opener.open(foot, toLauncher = true)
        assertEquals(Focus.Launcher, strip.value.focus)
        assertEquals(1, opener.told.value)
        assertEquals(emptyList<String>(), ids())
    }

    @Test
    fun aSecondTapWaitsForTheSameLaunch() {
        windows("1")
        go(Target.Launcher)
        opener.open(foot)
        go(Target.Window(key("1")))
        go(Target.Launcher)
        opener.open(foot)
        assertEquals(listOf("foot"), opened)
        windows("1", "2", new = "2", launch = "l1")
        assertEquals("the person waits again", key("2"), strip.value.focusedKey)
    }

    @Test
    fun aNewWindowAndAnActionAreLaunchesOfTheirOwn() {
        opener.open(foot)
        opener.open(foot, newWindow = true)
        opener.open(foot, "server")
        assertEquals(listOf("foot", "foot+", "foot server"), opened)
        assertEquals(listOf("l1", "l2", "l3"), ids())
    }

    @Test
    fun aFailedLaunchStaysUntilItIsTriedAgain() {
        opener.open(foot, "server")
        launches.failed(GuiMessage.LaunchFailed("l1", LaunchState.EXEC, "no such file"))
        assertEquals(LaunchState.Failed("exec", "no such file"), opener.openings.value.single().state)
        opener.retry("l1")
        assertEquals(listOf("foot server", "foot server"), opened)
        assertEquals(listOf("l2"), ids())
        assertNull(launches["l1"])
    }

    @Test
    fun aClosedLaunchIsCancelled() {
        opener.open(foot)
        val launch = launches["l1"]!!
        opener.close("l1")
        assertEquals(LaunchState.Cancelled, launch.state.value)
        assertEquals(emptyList<String>(), ids())
        assertNull(launches["l1"])
    }

    @Test
    fun anotherGuestEndsEveryLaunch() {
        opener.open(foot)
        opener.open(foot, "server")
        launches.guestChanged()
        assertEquals(emptyList<String>(), ids())
    }

    @Test
    fun aFailedLaunchIsNotShownOnTheNextGuest() {
        opener.open(foot)
        launches.failed(GuiMessage.LaunchFailed("l1", LaunchState.EXEC, "no such file"))
        guest.value = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "10.0.0.2", 22, "me", "", null)
        assertEquals(emptyList<String>(), ids())
        assertNull(launches["l1"])
    }

    @Test
    fun aFailedLaunchStaysWhenItsGuestIsRenamed() {
        opener.open(foot)
        launches.failed(GuiMessage.LaunchFailed("l1", LaunchState.EXEC, "no such file"))
        guest.value = GuestRecord.Local("My phone", "avf")
        assertEquals(listOf("l1"), ids())
    }

    @Test
    fun aGuestWhoseAppsAreInItsDesktopOpensThatInstead() {
        var desktops = 0
        opener.open(foot)
        desktop.complete { desktops++ }
        assertEquals(1, desktops)
        assertEquals(emptyList<String>(), ids())
        assertNull(launches["l1"])
    }
}
