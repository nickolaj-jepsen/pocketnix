package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowKind.TERMINAL
import dev.nickolaj.pocketnix.core.WindowKind.WINDOW
import dev.nickolaj.pocketnix.ui.shell.By.GUEST
import dev.nickolaj.pocketnix.ui.shell.By.USER
import dev.nickolaj.pocketnix.ui.shell.StripEvent.Fullscreen
import dev.nickolaj.pocketnix.ui.shell.StripEvent.Go
import dev.nickolaj.pocketnix.ui.shell.StripEvent.Held
import dev.nickolaj.pocketnix.ui.shell.StripEvent.Launch
import dev.nickolaj.pocketnix.ui.shell.StripEvent.Load
import dev.nickolaj.pocketnix.ui.shell.StripEvent.Settled
import dev.nickolaj.pocketnix.ui.shell.StripEvent.Windows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Terminals and windows are named by their live id: `t1` has the agent's id `s-t1`, `w1` the saved id `w1`. */
class StripReducerTest {
    private fun term(id: String, origin: Origin = Origin.User, saved: String = "s-$id") = Seen(WindowKey("phone", TERMINAL, id), saved, "", origin)

    private fun win(id: String, app: String = id, by: String = "", launch: String = "", origin: Origin = Origin.Guest(by, launch)) = Seen(WindowKey("phone", WINDOW, id), id, app, origin)

    private fun Strip.terminals(vararg seen: Seen, complete: Boolean = true, away: Set<String> = emptySet()) = reduce(Windows("phone", setOf(TERMINAL, WindowKind.CONSOLE), seen.toList(), away, complete))

    private fun Strip.guest(vararg seen: Seen, complete: Boolean = true, away: Set<String> = emptySet()) = reduce(Windows("phone", setOf(WINDOW), seen.toList(), away, complete))

    private fun Strip.go(id: String, by: By = USER) = reduce(Go(Target.Window(key(id)), by))

    private fun Strip.land() = reduce(StripEvent.Landed(focus))

    private fun Strip.browse() = reduce(StripEvent.Browse(true))

    private fun key(id: String) = WindowKey("phone", if (id.startsWith("t")) TERMINAL else WINDOW, id)

    /** The live windows left to right. */
    private val Strip.row get() = shown.map { c -> c.windows.mapNotNull { it.key?.id }.joinToString("+") }

    private val Strip.front get() = focusedKey?.id

    private fun Strip.at(id: String) = Focus.On(columnOf(key(id))!!.id)

    private val empty = Strip("phone")
    private val two = empty.terminals(term("t1"), term("t2")).go("t1")

    // --- Where a new window goes ---

    @Test
    fun aTerminalThePersonOpensGoesRightOfTheWindowTheyAreIn() {
        assertEquals(listOf("t1", "t3", "t2"), two.terminals(term("t1"), term("t2"), term("t3")).row)
        assertEquals(listOf("t1", "t2", "w1", "t3"), two.guest(win("w1", app = "mail")).go("w1").terminals(term("t1"), term("t2"), term("t3")).row)
    }

    @Test
    fun aTerminalOpenedFromTheLauncherGoesToTheEnd() {
        assertEquals(listOf("t1", "t2", "t3"), two.reduce(StripEvent.Go(Target.Launcher, By.USER)).terminals(term("t1"), term("t2"), term("t3")).row)
    }

    @Test
    fun aWindowGoesRightOfTheTerminalThatOpenedItAfterItsOthers() {
        val s = two.go("t2").guest(win("w1", by = "s-t1"), win("w2", by = "s-t1"))
        assertEquals(listOf("t1", "w1", "w2", "t2"), s.row)
    }

    @Test
    fun aHiddenColumnDoesNotSplitATerminalsWindows() {
        val s = two.guest(win("w1", by = "s-t1"), win("w2", by = "s-t1")).guest(win("w2", by = "s-t1"), away = setOf("w1"))
        assertEquals(listOf("t1", "w2", "w3", "t2"), s.guest(win("w2", by = "s-t1"), win("w3", by = "s-t1"), away = setOf("w1")).row)
    }

    @Test
    fun aWindowOfTheFocusedAppGoesRightOfIt() {
        val s = empty.guest(win("w1", app = "mail"), win("w2", app = "web")).go("w1")
        assertEquals(listOf("w1", "w3", "w4", "w2"), s.guest(win("w1", app = "mail"), win("w2", app = "web"), win("w3", app = "mail"), win("w4", app = "mail")).row)
    }

    @Test
    fun aWindowNobodyOpenedGoesToTheEnd() {
        assertEquals(listOf("t1", "t2", "w1"), two.guest(win("w1", by = "gone")).row)
    }

    @Test
    fun aRestoredWindowOfTheFocusedAppGoesToTheEnd() {
        val s = empty.guest(win("w1", app = "mail"), win("w2", app = "web")).go("w1")
        assertEquals(listOf("w1", "w2", "w3"), s.guest(win("w1", app = "mail"), win("w2", app = "web"), win("w3", app = "mail", origin = Origin.Restored)).row)
    }

    @Test
    fun aWindowWithoutAnAppIsNotOfTheFocusedApp() {
        val s = empty.guest(win("w1", app = ""), win("w2", app = "web")).go("w1").guest(win("w1", app = ""), win("w2", app = "web"), win("w3", app = ""))
        assertEquals(listOf("w1", "w2", "w3"), s.row)
        assertEquals("w1", s.front)
    }

    // --- Whether it takes the focus ---

    @Test
    fun whatThePersonOpensTakesTheFocusBeforeTheListIsComplete() {
        assertEquals("t3", two.terminals(term("t1"), term("t2"), term("t3"), complete = false).front)
    }

    @Test
    fun theFirstTerminalTakesTheFocusFromTheLauncherBeforeTheListIsComplete() {
        assertEquals("t1", empty.terminals(term("t1", Origin.First), complete = false).front)
    }

    @Test
    fun theFirstTerminalTakesTheFocusFromTheLauncherOnly() {
        val s = empty.guest(win("w1")).go("w1")
        assertEquals("w1", s.terminals(term("t1", Origin.First)).front)
    }

    @Test
    fun aRestoredWindowDoesNotTakeTheFocus() {
        val s = empty.terminals(term("t1", Origin.Restored))
        assertEquals(Focus.Launcher, s.focus)
        assertEquals(emptySet<WindowKey>(), s.unseen)
    }

    @Test
    fun aLaunchedWindowTakesTheFocus() {
        val s = empty.reduce(Launch("l1")).guest(win("w1", launch = "l1"))
        assertEquals("w1", s.front)
        assertEquals(emptySet<WindowKey>(), s.unseen)
    }

    @Test
    fun aLaunchedWindowIsOnlyMarkedOnceThePersonHasMoved() {
        val s = two.reduce(Launch("l1")).go("t2").guest(win("w1", launch = "l1"))
        assertEquals("t2", s.front)
        assertEquals(setOf(key("w1")), s.unseen)
    }

    @Test
    fun aWindowLaunchedBesideAPageGoesRightOfItWithTheFocus() {
        val s = two.reduce(Go(Target.Launcher, USER)).reduce(Launch("l1", beside = two.at("t1").column)).guest(win("w1", launch = "l1"))
        assertEquals(listOf("t1", "w1", "t2"), s.row)
        assertEquals("w1", s.front)
    }

    @Test
    fun aWindowLaunchedBesideAPageStandsThereThoughThePersonHasMoved() {
        val s = two.reduce(Go(Target.Launcher, USER)).reduce(Launch("l1", beside = two.at("t1").column)).go("t2").guest(win("w1", launch = "l1"))
        assertEquals(listOf("t1", "w1", "t2"), s.row)
        assertEquals("t2", s.front)
    }

    @Test
    fun aSecondLaunchLeavesTheFirstItsPlace() {
        val first = two.reduce(Go(Target.Launcher, USER)).reduce(Launch("l1", beside = two.at("t1").column))
        val s = first.go("t2").reduce(Go(Target.Launcher, USER)).reduce(Launch("l2")).guest(win("w1", launch = "l1"))
        assertEquals(listOf("t1", "w1", "t2"), s.row)
    }

    @Test
    fun aWindowLaunchedBesideAPageThatIsGoneGoesToTheEnd() {
        val s = two.reduce(Go(Target.Launcher, USER)).reduce(Launch("l1", beside = two.at("t1").column)).terminals(term("t2")).guest(win("w1", launch = "l1"))
        assertEquals(listOf("t2", "w1"), s.row)
    }

    @Test
    fun aWindowWithoutALaunchIsOfNoLaunch() {
        assertEquals("t1", two.reduce(Launch("")).guest(win("w1")).front)
    }

    @Test
    fun aWindowTakesTheFocusFromTheTerminalThatOpenedIt() {
        assertEquals("w1", two.guest(win("w1", by = "s-t1")).front)
    }

    @Test
    fun aWindowTakesTheFocusFromAnotherOfItsTerminal() {
        val s = two.guest(win("w1", by = "s-t1")).guest(win("w1", by = "s-t1"), win("w2", by = "s-t1"))
        assertEquals("w2", s.front)
    }

    @Test
    fun aWindowOfTheFocusedAppTakesTheFocus() {
        val s = empty.guest(win("w1", app = "mail")).go("w1")
        assertEquals("w2", s.guest(win("w1", app = "mail"), win("w2", app = "mail")).front)
    }

    @Test
    fun aBackgroundWindowIsOnlyMarked() {
        val s = two.guest(win("w1", by = "s-t2"))
        assertEquals("t1", s.front)
        assertEquals(setOf(key("w1")), s.unseen)
    }

    @Test
    fun aGuestsWindowDoesNotTakeTheFocusBeforeTheListIsComplete() {
        assertEquals("t1", two.guest(win("w1", by = "s-t1"), complete = false).front)
    }

    // --- While a finger holds the strip ---

    @Test
    fun aWindowThatOpensUnderAFingerWaitsForItToSettle() {
        val held = two.reduce(Held).guest(win("w1", by = "s-t1"))
        assertEquals("t1", held.front)
        assertEquals("w1", held.reduce(Settled(held.at("t1"))).front)
    }

    @Test
    fun aWindowThatOpenedUnderAFingerIsOnlyMarkedWhenThePersonMoves() {
        val s = two.reduce(Held).guest(win("w1", by = "s-t1"))
        val settled = s.reduce(Settled(s.at("t2")))
        assertEquals("t2", settled.front)
        assertEquals(setOf(key("w1")), settled.unseen)
        assertNull(settled.wish)
    }

    @Test
    fun ofTwoWindowsThatWaitTheLaterGetsTheFocusAndTheOtherIsMarked() {
        val s = two.reduce(Held).terminals(term("t1"), term("t2"), term("t3"), term("t4")).reduce(Settled(two.at("t1")))
        assertEquals("t4", s.front)
        assertEquals(setOf(key("t3")), s.unseen)
    }

    @Test
    fun aGuestCannotMoveAHeldStrip() {
        val held = two.reduce(Held).go("t2", GUEST)
        assertEquals("t1", held.front)
        assertEquals(Wish(key("t2"), two.moves), held.wish)
        assertEquals(two.moves, held.moves)
        assertEquals("t2", held.reduce(Settled(held.at("t1"))).front)
    }

    @Test
    fun thePersonsOwnMoveEndsAHold() {
        val s = two.reduce(Held).go("t2")
        assertFalse(s.held)
        assertEquals("t2", s.front)
        assertEquals(two.moves + 1, s.moves)
    }

    @Test
    fun aLateSettleDoesNotUndoAMove() {
        val s = two.reduce(Held).go("t2")
        assertEquals(s, s.reduce(Settled(s.at("t1"))))
    }

    @Test
    fun settlingOnAColumnThatWentKeepsTheFocus() {
        val held = two.reduce(Held)
        val s = held.terminals(term("t1")).reduce(Settled(held.at("t2")))
        assertEquals("t1", s.front)
        assertFalse(s.held)
        assertEquals(two.moves, s.moves)
    }

    // --- Going somewhere ---

    @Test
    fun aGuestsActivationMovesWithoutCountingAsThePersonsMove() {
        val s = two.go("t2", GUEST)
        assertEquals("t2", s.front)
        assertEquals(two.moves, s.moves)
    }

    @Test
    fun aWindowThatIsNotHereYetGetsTheFocusWhenItComes() {
        val s = two.go("w1")
        assertEquals("t1", s.front)
        assertEquals("w1", s.guest(win("w1"), complete = false).front)
    }

    @Test
    fun aWindowThatIsNotHereYetIsStillAwaitedAfterTheFirstTerminal() {
        val s = empty.go("w1").terminals(term("t1", Origin.First))
        assertEquals("t1", s.front)
        assertEquals("w1", s.guest(win("w1")).front)
    }

    @Test
    fun aWindowAwaitedBeforeThePersonMovedIsOnlyMarked() {
        val s = two.go("w1").go("t2").guest(win("w1", origin = Origin.Restored))
        assertEquals("t2", s.front)
        assertEquals(setOf(key("w1")), s.unseen)
    }

    @Test
    fun aStepStopsAtTheEnds() {
        fun step(s: Strip, by: Int) = s.reduce(Go(Target.Step(by), USER))
        assertEquals("t2", step(two, 1).front)
        assertEquals(Focus.Launcher, step(two, 2).focus)
        assertEquals(Focus.Launcher, step(two, Int.MAX_VALUE).focus)
        assertEquals("t1", step(two, Int.MIN_VALUE).front)
        assertEquals("t2", step(step(two, 2), -1).front)
    }

    @Test
    fun theLastUsedWindowIsTheOneBeforeEvenOverTheLauncher() {
        fun last(s: Strip) = s.reduce(Go(Target.LastUsed, USER)).front
        val s = two.land().go("t2").land()
        assertEquals("t1", last(s))
        val launcher = s.reduce(Go(Target.Launcher, USER)).land()
        assertEquals("t2", last(launcher))
        assertEquals("t1", last(launcher.go("t2").land()))
    }

    @Test
    fun aPageTheStripOnlyPassesIsNotUsed() {
        val s = empty.terminals(term("t1"), term("t2"), term("t3")).go("t1").land().go("t3").land()
        val back = s.reduce(Go(Target.Step(-1), USER)).reduce(Go(Target.Step(-1), USER)).land()
        assertEquals("t1", back.front)
        assertEquals(s.at("t3"), back.lastUsed)
    }

    @Test
    fun lastUsedGoesBackAndForthWithoutWaitingForTheStrip() {
        val s = two.land().go("t2").land()
        val there = s.reduce(Go(Target.LastUsed, USER))
        assertEquals("t1", there.front)
        assertEquals("t2", there.reduce(Go(Target.LastUsed, USER)).front)
    }

    @Test
    fun lookingAroundInTheOverviewLeavesTheLastUsedWindow() {
        val s = empty.terminals(term("t1"), term("t2"), term("t3")).go("t1").land().go("t2").land().browse()
        val looked = s.reduce(Held).reduce(Settled(s.at("t3"))).reduce(Held).reduce(Settled(s.at("t1")))
        assertEquals("t1", looked.front)
        assertEquals("from where the overview was opened", s.at("t1"), looked.lastUsed)
        assertEquals(s.at("t1"), looked.go("t2").reduce(StripEvent.Browse(false)).land().lastUsed)
    }

    @Test
    fun theOverviewTwiceGoesBackAndForthHoweverSoonItIsPressedAgain() {
        val s = empty.terminals(term("t1"), term("t2"), term("t3")).go("t1").land().go("t2").land()
        fun Strip.twice() = browse().reduce(Go(Target.LastUsed, USER)).reduce(StripEvent.Browse(false))
        assertEquals("t1", s.twice().front)
        assertEquals("t2", s.twice().land().twice().front)
        assertEquals("before the strip has landed", "t2", s.twice().twice().front)
    }

    @Test
    fun fromTheLauncherTheLastUsedWindowIsTheLatest() {
        val s = two.land().go("t2").land().reduce(Go(Target.Launcher, USER)).land().browse()
        assertEquals(s.at("t2"), s.lastUsed)
        assertEquals(s.at("t2"), s.go("t1").lastUsed)
    }

    private fun Strip.back() = reduce(Go(Target.Back, USER))

    private fun Strip.visit(vararg ids: String) = ids.fold(this) { s, id -> s.go(id).land() }

    private val four = empty.terminals(term("t1"), term("t2"), term("t3"), term("t4")).go("t1").land()

    @Test
    fun backGoesThroughThePagesVisitedEachOnce() {
        val s = four.visit("t4", "t2", "t4")
        val one = s.back()
        assertEquals("t2", one.front)
        val two = one.land().back()
        assertEquals("t1", two.front)
        assertNull(two.land().before)
        assertEquals("without waiting for the strip", "t1", s.back().back().front)
        assertNull(s.back().back().before)
    }

    @Test
    fun aPageGoneToAfterABackIsBeforeTheOneItLeftOut() {
        val s = four.visit("t2", "t3").back().land().visit("t4")
        assertEquals("t2", s.back().front)
        assertEquals("t1", s.back().land().back().front)
    }

    @Test
    fun backPassesOverTheLauncherAndWhatWasOnlySeen() {
        val launcher = four.visit("t3").reduce(Go(Target.Launcher, USER)).land()
        assertEquals("t3", launcher.back().front)
        assertEquals("a page the strip passes", "t1", four.go("t3").go("t2").land().back().front)
        val looked = four.visit("t2").browse().go("t4").go("t3")
        assertEquals("the pages seen in the overview", "t2", looked.reduce(StripEvent.Browse(false)).land().back().front)
    }

    @Test
    fun backGoesPastAClosedPage() {
        val s = four.visit("t2", "t3").terminals(term("t1"), term("t3"), term("t4"))
        assertEquals("t1", s.back().front)
    }

    @Test
    fun backPassesOverAPoppedOutWindowUntilItReturns() {
        val s = empty.terminals(term("t1")).guest(win("w1")).go("t1").land().visit("w1", "t1")
        val out = s.guest(away = setOf("w1"))
        assertNull(out.before)
        assertEquals("w1", out.guest(win("w1")).back().front)
    }

    @Test
    fun closingThePageInFrontGoesBackToWhereThePersonWas() {
        val s = four.visit("t4")
        assertEquals("t1", s.terminals(term("t1"), term("t2"), term("t3")).front)
        val open = s.browse()
        assertEquals("in the overview its neighbour", "t3", open.terminals(term("t1"), term("t2"), term("t3")).front)
    }

    @Test
    fun aNotificationLeavesNothingToGoBackTo() {
        val s = four.visit("t2")
        assertNull("for the page in front", s.reduce(StripEvent.Anew).before)
        assertNull("for another", s.go("t3").reduce(StripEvent.Anew).land().before)
        val waits = s.go("w1").reduce(StripEvent.Anew)
        assertNull("for a window that comes later", waits.guest(win("w1")).land().before)
        assertEquals("the page it opened is one to go back to", "t3", s.go("t3").reduce(StripEvent.Anew).visit("t1").back().front)
    }

    @Test
    fun aNotificationInTheOverviewStartsFromThePageItWasOpenedFrom() {
        val looked = four.visit("t2").browse().go("t4").reduce(StripEvent.Anew)
        assertNull("back at that page", looked.go("t2").reduce(StripEvent.Browse(false)).land().before)
        val launcher = four.reduce(Go(Target.Launcher, USER)).land().browse().go("t4").reduce(StripEvent.Anew)
        assertNull("the launcher is none", launcher.reduce(Go(Target.Launcher, USER)).land().before)
    }

    @Test
    fun aNotificationForAWindowThatNeverComesLeavesThePageInFrontToReturnTo() {
        val s = four.visit("t2").go("w1").reduce(StripEvent.Anew)
        assertEquals("t2", s.visit("t3").back().front)
        val moved = s.visit("t3")
        assertEquals("nor does it wait after a move", "t3", moved.reduce(StripEvent.Anew).visit("t4").back().front)
        assertEquals("nor once the window comes after all", "t3", moved.guest(win("w1", origin = Origin.User)).land().back().front)
    }

    @Test
    fun aPageThatStoodInForTheRememberedOneIsNotOneToGoBackTo() {
        val saved = SavedStrip(listOf(SavedColumn(listOf(SavedWindow(TERMINAL, "s-t1"))), SavedColumn(listOf(SavedWindow(WINDOW, "w1")))), 1)
        val first = empty.reduce(Load("phone", saved)).terminals(term("t1", Origin.First)).land()
        assertEquals("t1", first.front)
        val there = first.guest(win("w1", origin = Origin.Restored))
        assertEquals("w1", there.front)
        assertNull(there.land().before)
    }

    @Test
    fun aLandingElsewhereOrUnderAFingerIsNotOne() {
        val s = two.land().go("t2")
        assertEquals(s, s.reduce(StripEvent.Landed(s.at("t1"))))
        val held = s.reduce(Held)
        assertEquals(held, held.land())
        assertEquals(s.at("t1"), s.land().lastUsed)
    }

    @Test
    fun withoutALastUsedWindowTheFocusStays() {
        val one = empty.terminals(term("t1"))
        assertEquals("t1", one.reduce(Go(Target.LastUsed, USER)).front)
    }

    @Test
    fun goingToAMarkedWindowClearsItsMark() {
        val s = two.guest(win("w1"))
        assertEquals(setOf(key("w1")), s.unseen)
        assertEquals(emptySet<WindowKey>(), s.go("w1").unseen)
        val held = s.reduce(Held)
        assertEquals(emptySet<WindowKey>(), held.reduce(Settled(held.at("w1"))).unseen)
    }

    @Test
    fun aMarkMovesNothingAndIsNotForWhatIsInFront() {
        val s = two.go("t1").reduce(StripEvent.Mark(key("t2")))
        assertEquals("t1", s.front)
        assertEquals(setOf(key("t2")), s.unseen)
        assertEquals(s, s.reduce(StripEvent.Mark(key("t1"))))
        assertEquals("no such window", s, s.reduce(StripEvent.Mark(key("w9"))))
    }

    // --- Lists ---

    @Test
    fun theSameListTwiceChangesNothing() {
        val list = Windows("phone", setOf(WINDOW), listOf(win("w1", by = "s-t1"), win("w2", by = "s-t2"), win("w3")), setOf("w9"), true)
        val once = two.reduce(list)
        assertEquals(once, once.reduce(list))
    }

    @Test
    fun aListFromAnotherHostIsIgnored() {
        assertEquals(two, two.reduce(Windows("desk", setOf(TERMINAL), emptyList(), emptySet(), true)))
    }

    @Test
    fun aListLeavesOtherKindsAlone() {
        assertEquals(listOf("t1", "t2"), two.guest().row)
        assertEquals(two, two.reduce(Windows("phone", emptySet(), emptyList(), emptySet(), true)))
    }

    @Test
    fun anIncompleteListLosesNoPlace() {
        val away = two.terminals(complete = false)
        assertEquals(emptyList<String>(), away.row)
        assertEquals(listOf("t1", "t2"), away.terminals(term("t2", Origin.Restored), term("t1", Origin.Restored)).row)
    }

    @Test
    fun aCompleteListDropsWhatIsNotInIt() {
        val s = two.terminals(complete = false).terminals(term("t2", Origin.Restored))
        assertEquals(1, s.columns.size)
    }

    @Test
    fun aPoppedOutWindowKeepsItsPlace() {
        val s = two.guest(win("w1", by = "s-t1"))
        val out = s.guest(away = setOf("w1"))
        assertEquals(listOf("t1", "t2"), out.row)
        assertEquals(listOf("t1", "w1", "t2"), out.guest(win("w1", by = "s-t1")).row)
    }

    @Test
    fun aWindowThatComesBackNeitherTakesTheFocusNorIsMarked() {
        val s = two.guest(win("w1", by = "s-t1")).go("t1").guest(away = setOf("w1")).guest(win("w1", by = "s-t1"))
        assertEquals("t1", s.front)
        assertEquals(emptySet<WindowKey>(), s.unseen)
    }

    @Test
    fun aReplacementTakesThePlaceAndTheFocusOfItsSavedId() {
        val s = two.terminals(term("t3", Origin.Restored, saved = "s-t1"), term("t2"))
        assertEquals(listOf("t3", "t2"), s.row)
        assertEquals("t3", s.front)
    }

    @Test
    fun aLateSavedIdIsFilledIn() {
        val s = empty.terminals(term("t1", saved = "")).terminals(term("t1"))
        assertEquals("s-t1", s.columns.single().windows.single().saved)
        assertEquals("s-t1", s.terminals(term("t1", saved = "")).columns.single().windows.single().saved)
    }

    @Test
    fun aReopenedTerminalGetsItsNewSavedIdInTheSameColumn() {
        val s = two.terminals(term("t1", saved = "again"), term("t2"))
        assertEquals("again", s.columns.first().windows.single().saved)
        assertEquals(two.columns.map { it.id }, s.columns.map { it.id })
    }

    // --- When the focused window goes ---

    @Test
    fun theFocusOfAClosedWindowGoesLeftThenRightThenToTheLauncher() {
        val s = empty.terminals(term("t1"), term("t2"), term("t3")).go("t2")
        val left = s.terminals(term("t1"), term("t3"))
        assertEquals("t1", left.front)
        val right = left.terminals(term("t3"))
        assertEquals("t3", right.front)
        assertEquals(Focus.Launcher, right.terminals().focus)
    }

    @Test
    fun aWindowThatReplacesTheClosedOneOfItsAppTakesPlaceAndFocus() {
        val s = empty.guest(win("w1", app = "mail"), win("w2")).go("w1").guest(win("w2"), win("w3", app = "mail"))
        assertEquals(listOf("w3", "w2"), s.row)
        assertEquals("w3", s.front)
    }

    // --- The saved strip ---

    private val saved = SavedStrip(listOf(SavedColumn(listOf(SavedWindow(TERMINAL, "s-t1"))), SavedColumn(listOf(SavedWindow(WINDOW, "w1"))), SavedColumn(listOf(SavedWindow(TERMINAL, "s-t2")))), focused = 2)

    @Test
    fun aLoadedStripPutsWindowsBackInOrderAndTheFocusWhereItWas() {
        val s = empty.reduce(Load("phone", saved))
        assertEquals(emptyList<String>(), s.row)
        val some = s.terminals(term("t2", Origin.Restored), complete = false)
        assertEquals("t2", some.front)
        val all = some.terminals(term("t2", Origin.Restored), term("t1", Origin.Restored)).guest(win("w1", origin = Origin.Restored))
        assertEquals(listOf("t1", "w1", "t2"), all.row)
        assertEquals("t2", all.front)
    }

    @Test
    fun theRememberedWindowDoesNotTakeTheFocusOnceThePersonHasMoved() {
        val s = empty.reduce(Load("phone", saved)).reduce(Go(Target.Launcher, USER))
        assertEquals(Focus.Launcher, s.terminals(term("t2", Origin.Restored)).focus)
    }

    @Test
    fun aLoadForgetsTheOldStripButNotItsColumnIds() {
        val s = two.reduce(Fullscreen(key("t1"), true)).reduce(Held).reduce(Load("desk", null))
        assertEquals(Strip("desk", nextColumn = 3), s)
    }

    @Test
    fun aWindowSavedTwiceHasOnePlace() {
        val c = SavedColumn(listOf(SavedWindow(TERMINAL, "a")))
        assertEquals(1, empty.reduce(Load("phone", SavedStrip(listOf(c, c)))).columns.size)
    }

    // --- Full screen ---

    @Test
    fun fullScreenLastsAsLongAsTheWindow() {
        val s = two.reduce(Fullscreen(key("t1"), true))
        assertEquals(setOf(key("t1")), s.fullscreen)
        assertEquals(emptySet<WindowKey>(), s.reduce(Fullscreen(key("t1"), false)).fullscreen)
        assertEquals(emptySet<WindowKey>(), s.terminals(term("t2")).fullscreen)
        assertEquals(two, two.reduce(Fullscreen(key("w9"), true)))
    }
}
