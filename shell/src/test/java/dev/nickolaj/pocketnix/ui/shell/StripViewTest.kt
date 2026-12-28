package dev.nickolaj.pocketnix.ui.shell

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import androidx.compose.runtime.Composable
import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.Origin
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost
import dev.nickolaj.pocketnix.coreui.PageView
import dev.nickolaj.pocketnix.coreui.ShellPage
import dev.nickolaj.pocketnix.coreui.WindowIcons
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** On the JVM no view has a size, so a flight is over as soon as it begins. Windows `a`, `b`… stand in the order of their column ids. */
class StripViewTest {
    private inner class Page(val id: String, private val host: PageHost) : PageView {
        override val view = object : View(context) {
            override fun requestFocus(direction: Int, previouslyFocusedRect: Rect?) = true.also { asked += this@Page.id }
        }
        override val keys = null
        override val footer: @Composable () -> Unit = {}
        override val keepsKeyboard = id in keepers
        override val edgeSwipes = id !in pads
        var flags = PageFlags()
        var covered = 0
        var above = 0
        var released = 0
        private var still: ((Bitmap?) -> Unit)? = null

        override fun flags(f: PageFlags) {
            flags = f
            if (f.focused) focuses += id
        }

        override fun covered(px: Int) {
            covered = px
        }

        override fun coveredAbove(px: Int) {
            above = px
        }

        override fun still(scale: Float, done: (Bitmap?) -> Unit) {
            still = done
        }

        override fun toggleKeyboard() {}

        override fun endSelection() = false

        override fun release() {
            released++
            live -= id
        }

        fun drawn() = host.drawn()

        fun askFullscreen(on: Boolean) = host.fullscreen(on)

        fun handOverStill() = still!!.invoke(null)
    }

    private val context = FakeContext(File("."))
    private val keepers = setOf("a", "b")
    private val broken = HashSet<String>()

    /** These keep the touches at their edges. */
    private val pads = HashSet<String>()

    /** These ask for the whole screen as they open. */
    private val greedy = HashSet<String>()

    /** What happens while a page opens. */
    private val opening = HashMap<String, () -> Unit>()
    private val pages = HashMap<String, Page>()

    /** Each window's own, which its entries share. */
    private val shellPages = HashMap<String, ShellPage>()

    /** The pages that are open, in the order they were opened. */
    private val live = ArrayList<String>()
    private val focuses = ArrayList<String>()

    /** The pages whose views were asked to take the view focus. */
    private val asked = ArrayList<String>()
    private val told = ArrayList<String>()
    private val fronts = ArrayList<Front>()
    private val zooms = ArrayList<StripZoom>()
    private val landed = ArrayList<String>()
    private val thresholds = ArrayList<Boolean>()
    private var strip = Strip("phone")

    private val callbacks = object : StripCallbacks {
        override fun held() = send(StripEvent.Held).also { told += "held" }

        override fun settled(at: Focus) {
            told += "settled ${name(at)}"
            send(StripEvent.Settled(at))
        }

        override fun landed(at: Focus) {
            landed += name(at)
        }

        override fun go(to: Focus) {}

        override fun close(key: WindowKey) {}

        override fun overview(open: Boolean, to: Focus) {
            told += "overview ${if (open) "opens" else "closes"} at ${name(to)}"
        }

        override fun zoom(zoom: StripZoom) {
            zooms += zoom
        }

        override fun threshold(past: Boolean) {
            thresholds += past
        }

        override fun fullscreen(key: WindowKey, on: Boolean) = send(StripEvent.Fullscreen(key, on))

        override fun front(front: Front) {
            fronts += front
        }

        override fun keyboard(stays: Boolean) {
            told += if (stays) "keyboard stays" else "keyboard goes"
        }
    }

    private val noIcons = object : WindowIcons {
        override val revision: StateFlow<Int> = MutableStateFlow(0)
        override fun fallbackDrawable(): Drawable? = null
        override fun loadBitmap(app: String): Bitmap? = null
    }
    private val view = StripView(context, View(context), ShellColors(0, 0, 0, 0), callbacks, noIcons, density = 1f)

    private fun name(f: Focus) = strip.shown.firstOrNull { Focus.On(it.id) == f }?.current?.key?.id ?: "launcher"

    private fun key(id: String) = WindowKey("phone", WindowKind.WINDOW, id)

    private fun entry(id: String) = WindowEntry(
        key(id),
        id,
        id,
        id,
        Origin.User,
        page = shellPages.getOrPut(id) {
            ShellPage { _, host ->
                if (id in broken) error("no page for $id")
                live += id
                if (id in greedy) host.fullscreen(true)
                opening.remove(id)?.invoke()
                Page(id, host).also { pages[id] = it }
            }
        }
    )

    /** Window [id] shows another page from now on. */
    private fun swap(id: String) {
        shellPages -= id
        show()
    }

    private fun show() = view.show(strip, strip.shown.mapNotNull { it.current?.key }.associateWith { entry(it.id) })

    private fun send(e: StripEvent) {
        strip = strip.reduce(e)
        show()
    }

    private fun windows(ids: String) = send(StripEvent.Windows("phone", setOf(WindowKind.WINDOW), ids.map { Seen(key("$it"), "$it", "$it", Origin.Restored) }, emptySet(), complete = true))

    private fun go(id: String) = send(StripEvent.Go(Target.Window(key(id)), By.USER))

    private fun page(id: String) = pages.getValue(id)

    /** Windows [ids] with [at] in front, all drawn. */
    private fun start(ids: String, at: String) {
        view.started = true
        windows(ids)
        go(at)
        live.toList().forEach { page(it).drawn() }
        told.clear()
        fronts.clear()
        focuses.clear()
    }

    @Test
    fun theFrontPageAndItsNeighboursAreLive() {
        start("abcde", at = "c")
        assertEquals(setOf("b", "c", "d"), live.toSet())
        assertEquals(PageFlags(focused = true, visible = true), page("c").flags)
        assertEquals(PageFlags(), page("b").flags)
    }

    @Test
    fun aFourthGuestWindowOpensOnlyOnceTheLeavingOneIsReleased() {
        start("abcde", at = "c")
        go("d")
        assertEquals(setOf("b", "c", "d"), live.toSet())
        assertEquals(0, page("b").released)
        page("b").handOverStill()
        assertEquals(1, page("b").released)
        assertEquals(setOf("c", "d", "e"), live.toSet())
    }

    @Test
    fun aPageWantedAgainBeforeItsStillStaysOpen() {
        start("abcde", at = "c")
        go("d")
        go("c")
        page("b").handOverStill()
        assertEquals(0, page("b").released)
        assertEquals(setOf("b", "c", "d"), live.toSet())
    }

    @Test
    fun aPageThatNeverDrewIsLetGoWithoutAStill() {
        view.started = true
        windows("abcde")
        go("c")
        go("d")
        assertEquals(setOf("c", "d", "e"), live.toSet())
    }

    @Test
    fun aDragHoldsTheStripAndSettlesItOnce() {
        start("abc", at = "b")
        view.grab()
        assertTrue(strip.held)
        view.drag(3f)
        view.release(0f)
        assertEquals(listOf("held", "keyboard stays", "settled a"), told)
        assertFalse(strip.held)
        assertEquals("a", strip.focusedKey?.id)
        assertEquals(listOf("a"), focuses)
    }

    @Test
    fun aCancelledDragSettlesWhereItBegan() {
        start("abc", at = "b")
        view.grab()
        view.drag(3f)
        view.cancel()
        assertEquals(listOf("held", "settled b"), told)
    }

    @Test
    fun aMoveByKeyEndsTheDragWithoutSettlingIt() {
        start("abc", at = "b")
        view.grab()
        view.drag(3f)
        go("c")
        view.release(0f)
        assertEquals(listOf("held", "keyboard goes"), told)
        assertEquals("c", name(fronts.last().at))
    }

    @Test
    fun aMoveToThePageInFrontEndsTheDragToo() {
        start("abc", at = "b")
        view.grab()
        view.drag(3f)
        go("b")
        assertFalse(view.moving)
        assertEquals("b", strip.focusedKey?.id)
    }

    @Test
    fun aStoppedActivitySettlesTheDragAndShowsNothing() {
        start("abc", at = "b")
        view.grab()
        view.drag(3f)
        view.started = false
        assertEquals(listOf("held", "settled b"), told)
        assertEquals(PageFlags(focused = true), page("b").flags)
        view.started = true
        assertEquals(PageFlags(focused = true, visible = true), page("b").flags)
    }

    @Test
    fun aWindowOpeningOnTheLeftMovesNothing() {
        start("bc", at = "b")
        windows("abc")
        strip = strip.copy(columns = strip.columns.sortedBy { it.windows.single().saved })
        show()
        assertEquals(emptyList<String>(), told)
        assertEquals("b", name(Focus.On(strip.columns[1].id)))
        assertEquals(emptyList<String>(), focuses)
    }

    @Test
    fun theFrontPagesWindowClosingLandsOnItsLeft() {
        start("abc", at = "b")
        landed.clear()
        windows("ac")
        assertEquals(1, page("b").released)
        assertEquals(listOf("a"), landed)
        assertEquals(PageFlags(focused = true, visible = true), page("a").flags)
        assertEquals(listOf("keyboard stays"), told)
    }

    @Test
    fun onlyThePageInFrontHearsOfTheKeyboard() {
        start("abc", at = "b")
        view.covered = 300
        assertEquals(300, page("b").covered)
        assertEquals(0, page("a").covered)
        view.grab()
        view.covered = 400
        assertEquals(300, page("b").covered)
        view.drag(3f)
        view.release(0f)
        assertEquals(0, page("b").covered)
        assertEquals(400, page("a").covered)
    }

    /** Else a terminal would get another size each time it comes in front. */
    @Test
    fun everyPageMakesRoomForTheBannersButOneWithTheWholeScreen() {
        start("abc", at = "b")
        view.above = 60
        assertEquals("but for the frame's margin", listOf(56, 56), listOf(page("a").above, page("b").above))
        windows("abcd")
        go("c")
        page("a").handOverStill()
        assertEquals("one that opens later", 56, page("d").above)
        page("c").askFullscreen(true)
        assertEquals(0, page("c").above)
        page("c").askFullscreen(false)
        assertEquals(56, page("c").above)
    }

    @Test
    fun fullScreenWaitsForTheStripToRest() {
        start("abc", at = "b")
        view.grab()
        page("b").askFullscreen(true)
        assertFalse(page("b").flags.fullscreen)
        view.release(0f)
        assertTrue(page("b").flags.fullscreen)
        assertTrue(fronts.last().fullscreen)
    }

    @Test
    fun aPageMayAskForTheScreenAsItOpens() {
        greedy += "b"
        start("abc", at = "b")
        assertEquals(PageFlags(focused = true, visible = true, fullscreen = true), page("b").flags)
        assertEquals(setOf("a", "b", "c"), live.toSet())
    }

    @Test
    fun aLandingIsToldOnceThePageIsOpen() {
        greedy += "a"
        view.started = true
        windows("abcde")
        told.clear()
        go("a")
        assertEquals(listOf("keyboard stays"), told)
    }

    @Test
    fun aWindowThatGoesWhileAnotherOpensIsNotOpened() {
        view.started = true
        windows("abcdef")
        opening["b"] = { windows("abdef") }
        go("b")
        assertEquals(setOf("a", "b", "d"), live.toSet())
    }

    @Test
    fun aWindowThatGoesAsItOpensIsReleased() {
        view.started = true
        windows("abcdef")
        opening["b"] = { windows("acdef") }
        go("b")
        assertEquals(1, page("b").released)
        assertEquals(setOf("a", "c"), live.toSet())
    }

    @Test
    fun aNeighboursFullScreenIsNotTheShells() {
        start("abc", at = "b")
        page("a").askFullscreen(true)
        assertEquals(emptyList<Front>(), fronts)
        go("a")
        assertTrue(fronts.last().fullscreen)
    }

    @Test
    fun aWindowIsStillInFullScreenOnceItIsOutOfSight() {
        start("abcde", at = "b")
        val b = page("b")
        b.askFullscreen(true)
        go("a")
        assertFalse(fronts.last().fullscreen)
        assertEquals(PageFlags(fullscreen = true), b.flags)
        go("e")
        assertEquals("let go", PageFlags(fullscreen = true), b.flags)
    }

    @Test
    fun aReleasedPageCannotAskForTheScreen() {
        start("abcde", at = "c")
        val b = page("b")
        go("d")
        b.handOverStill()
        b.askFullscreen(true)
        assertEquals(emptySet<WindowKey>(), strip.fullscreen)
    }

    @Test
    fun theOverviewTakesTheFocusFromThePageAndGivesItBack() {
        start("abc", at = "b")
        view.overview = true
        assertEquals(PageFlags(visible = true), page("b").flags)
        assertEquals(PageFlags(visible = true), page("a").flags)
        view.overview = false
        assertEquals(PageFlags(focused = true, visible = true), page("b").flags)
        assertEquals(PageFlags(), page("a").flags)
    }

    // --- The drag up and down: without a size, the way to the overview is 72 px, and a page 4 px from the next ---

    @Test
    fun aDragUpOpensTheOverviewOnThePageItWentTo() {
        start("abc", at = "b")
        view.grab()
        view.drag(-3f, 60f)
        assertFalse(view.overview)
        view.release(0f)
        assertTrue(view.overview)
        assertEquals(listOf("held", "overview opens at c", "keyboard goes", "settled c"), told)
        assertEquals("c", strip.focusedKey?.id)
        assertEquals(PageFlags(visible = true), page("c").flags)
    }

    @Test
    fun theStripHasLandedOnlyWhereItRestsAtFullSize() {
        start("abc", at = "b")
        landed.clear()
        view.overview = true
        view.grab()
        view.drag(3f, 0f)
        view.release(0f)
        assertEquals("looked at", emptyList<String>(), landed)
        view.overview = false
        assertEquals(listOf("a"), landed)
        view.grab()
        view.drag(-3f, 0f)
        assertEquals(listOf("a"), landed)
        view.release(0f)
        assertEquals(listOf("a", "b"), landed)
    }

    @Test
    fun aDragUpAndBackChangesNothing() {
        start("abc", at = "b")
        view.grab()
        view.drag(0f, 60f)
        assertTrue(zooms.last().leansOut)
        view.drag(0f, 0f)
        view.release(0f)
        assertFalse(view.overview)
        assertEquals(StripZoom(), zooms.last())
        assertEquals(listOf("held", "settled b"), told)
    }

    @Test
    fun aFingerHearsOfThePointOfTheOverviewBothWaysAndNothingOfALanding() {
        start("abc", at = "b")
        view.grab()
        view.drag(0f, 20f)
        assertEquals(emptyList<Boolean>(), thresholds)
        view.drag(0f, 60f)
        view.drag(0f, 65f)
        assertEquals(listOf(true), thresholds)
        view.drag(0f, 0f)
        assertEquals(listOf(true, false), thresholds)
        view.drag(-10f, 60f)
        view.release(0f)
        assertEquals(listOf(true, false, true), thresholds)
        view.grab(30f)
        view.drag(0f, -11f)
        assertEquals("closing it is another thing to do", listOf(true, false, true, true), thresholds)
        view.cancel()
        assertEquals(4, thresholds.size)
    }

    @Test
    fun thePageKeepsItsFocusUntilADragUpIsLetGo() {
        start("abc", at = "b")
        view.grab()
        view.drag(0f, 60f)
        assertTrue(page("b").flags.focused)
        view.drag(0f, 0f)
        view.release(0f)
        assertTrue(page("b").flags.focused)
        assertEquals("it never got it anew", emptyList<String>(), focuses)
        view.grab()
        view.drag(0f, 60f)
        view.release(0f)
        assertFalse(page("b").flags.focused)
    }

    @Test
    fun aDragUpThatIsTakenAwayOrCutOffEndsAtThePage() {
        start("abc", at = "b")
        view.grab()
        view.drag(-3f, 60f)
        view.cancel()
        assertFalse(view.overview)
        view.grab()
        view.drag(-3f, 60f)
        view.started = false
        assertFalse(view.overview)
        assertEquals(StripZoom(), zooms.last())
        assertEquals("b", strip.focusedKey?.id)
    }

    @Test
    fun aDragDownClosesTheOverviewOnThePageInTheMiddle() {
        start("abc", at = "b")
        view.overview = true
        told.clear()
        view.grab(30f)
        view.drag(3f, -11f)
        view.release(0f)
        assertFalse(view.overview)
        assertEquals(listOf("held", "overview closes at a", "keyboard stays", "settled a"), told)
        assertTrue(page("a").flags.focused)
    }

    @Test
    fun aDragDownAndBackUpKeepsTheOverview() {
        start("abc", at = "b")
        view.overview = true
        told.clear()
        view.grab(30f)
        view.drag(0f, -20f)
        view.drag(0f, -5f)
        view.release(0f)
        assertTrue(view.overview)
        assertEquals(listOf("held", "settled b"), told)
        assertFalse(page("b").flags.focused)
    }

    @Test
    fun aFingerOnTheStripAndOneOnTheBarDoNotBothDragIt() {
        start("abc", at = "b")
        view.overview = true
        told.clear()
        view.grab(30f)
        view.act(StripAction.Grab)
        view.act(StripAction.Drag(-3f, -60f))
        view.act(StripAction.Release(0f))
        view.act(StripAction.Tap(0f, 0f))
        assertTrue("the bar's was first", view.dragging)
        assertEquals(listOf("held"), told)
        view.release(0f)
        assertTrue(view.overview)
        view.act(StripAction.Grab)
        view.grab(30f)
        view.drag(-3f, -60f)
        view.release(0f)
        view.cancel()
        assertTrue("the strip's was first", view.dragging)
        view.act(StripAction.Release(0f))
        assertFalse(view.dragging)
        assertTrue(view.overview)
    }

    @Test
    fun aPageWithTheWholeScreenEndsLowerUntilTheOverviewIsOpen() {
        view.room(Sides(bottom = 100), Sides())
        start("abc", at = "b")
        page("b").askFullscreen(true)
        view.grab()
        view.drag(0f, 18f)
        assertEquals("a tenth smaller", 90, zooms.last().bottom)
        view.drag(0f, 60f)
        assertEquals(67, zooms.last().bottom)
        view.release(0f)
        assertTrue(view.overview)
        assertEquals(0, zooms.last().bottom)
    }

    @Test
    fun aPageThatCannotBeMadeIsTriedAgainOnceItWasOutOfReach() {
        broken += "c"
        start("abcde", at = "b")
        assertEquals(setOf("a", "b"), live.toSet())
        broken.clear()
        show()
        assertEquals(setOf("a", "b"), live.toSet())
        go("a")
        go("b")
        assertEquals(setOf("a", "b", "c"), live.toSet())
    }

    @Test
    fun aPageMayKeepItsEdges() {
        pads += "b"
        start("abc", at = "a")
        assertTrue("a neighbour's edges aren't those touched", view.swipes)
        go("b")
        assertFalse(view.swipes)
        pads.clear()
        swap("b")
        assertTrue(view.swipes)
        view.edges = false
        assertFalse("the setting", view.swipes)
    }

    @Test
    fun aViewFocusThatNothingUsesGoesToThePageInFront() {
        start("abc", at = "b")
        view.refocus(null)
        view.refocus(view)
        assertEquals(listOf("b", "b"), asked)
        view.refocus(View(context))
        assertEquals("a text field beside the strip keeps it", 2, asked.size)
    }

    @Test
    fun aViewFocusStaysWhereNoPageIsToHaveIt() {
        start("abc", at = "b")
        view.overview = true
        view.refocus(view)
        view.overview = false
        send(StripEvent.Go(Target.Launcher, By.USER))
        view.refocus(view)
        assertEquals(emptyList<String>(), asked)
    }

    // --- A window whose page is another one ---

    @Test
    fun anotherPageOfTheWindowInFrontTakesItsPlaceAndTheFocus() {
        start("abc", at = "b")
        val before = page("b")
        swap("b")
        assertEquals(1, before.released)
        assertNotSame(before, page("b"))
        assertEquals(PageFlags(focused = true, visible = true), page("b").flags)
        assertEquals(listOf("b"), focuses)
        assertSame("the footer and the keyboard are the new one's", page("b"), fronts.single().page)
        assertEquals("it's no landing", emptyList<String>(), told)
    }

    @Test
    fun aNeighboursOtherPageOpensWithoutTheFocus() {
        start("abc", at = "b")
        val before = page("a")
        swap("a")
        assertEquals(1, before.released)
        assertEquals("it has yet to draw", PageFlags(visible = true), page("a").flags)
        assertEquals(emptyList<String>(), focuses)
    }

    @Test
    fun aPageOutlivesItsWindowsEntry() {
        start("abc", at = "b")
        val before = page("b")
        show()
        assertSame(before, page("b"))
        assertEquals(0, before.released)
    }

    @Test
    fun aPageOutlivesAMomentWithoutItsWindowsEntry() {
        start("abc", at = "b")
        val before = page("b")
        view.show(strip, emptyMap())
        show()
        assertEquals(0, before.released)
        shellPages -= "b"
        view.show(strip, emptyMap())
        show()
        assertEquals("another one is still told apart", 1, before.released)
    }

    @Test
    fun aPageSwappedAsItOpensIsReleasedAndTheOtherOneOpens() {
        view.started = true
        windows("abcdef")
        var first: Page? = null
        opening["b"] = {
            opening["b"] = { first = pages["b"] }
            swap("b")
        }
        go("b")
        assertEquals(1, first!!.released)
        assertEquals(0, page("b").released)
        assertEquals(setOf("a", "b", "c"), live.toSet())
        assertTrue(page("b").flags.focused)
    }

    @Test
    fun aPageSwappedUnderAFingerKeepsTheFocusAndTheDrag() {
        start("abc", at = "b")
        view.grab()
        view.drag(0f, 60f)
        val before = page("b")
        swap("b")
        assertEquals(1, before.released)
        assertTrue(view.dragging)
        assertTrue(page("b").flags.focused)
        view.drag(3f)
        view.release(0f)
        assertEquals(listOf("held", "keyboard stays", "settled a"), told)
        assertFalse(page("b").flags.focused)
    }

    @Test
    fun aTouchHeldAtTheEdgeIsNotForThePageThatTookItsPagesPlace() {
        start("abc", at = "b")
        // The JVM's stub has a constructor, which Android's own hides.
        val touch = MotionEvent::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

        fun held(meanwhile: () -> Unit): Boolean {
            assertTrue(view.hold.down(touch, 5f, 500f, 1000f, finger = true, enabled = true))
            meanwhile()
            view.hold.end()
            return view.hold.lost
        }
        assertFalse("the same page still stands there", held { show() })
        assertTrue(held { swap("b") })
        assertFalse("a neighbour's isn't touched", held { swap("a") })
    }

    @Test
    fun aPageSwappedWhileItLeavesIsGoneAtOnce() {
        start("abcde", at = "c")
        val before = page("b")
        go("d")
        swap("b")
        assertEquals(1, before.released)
        assertEquals("its place is another's", setOf("c", "d", "e"), live.toSet())
        before.handOverStill()
        assertEquals(1, before.released)
        go("c")
        assertEquals(setOf("b", "c", "d"), live.toSet() - "e")
    }

    @Test
    fun aPageSwappedInAStoppedShellOpensOnceItStarts() {
        start("abc", at = "b")
        val before = page("b")
        view.started = false
        swap("b")
        assertEquals(1, before.released)
        assertNull(fronts.last().page)
        view.started = true
        assertEquals(PageFlags(focused = true, visible = true), page("b").flags)
        assertSame(page("b"), fronts.last().page)
    }

    @Test
    fun anotherPageIsTriedWhereTheLastOneCouldNotBeMade() {
        broken += "c"
        start("abc", at = "b")
        broken.clear()
        show()
        assertEquals(setOf("a", "b"), live.toSet())
        swap("c")
        assertEquals(setOf("a", "b", "c"), live.toSet())
    }

    @Test
    fun trimmingAStoppedShellKeepsOnlyTheFrontPage() {
        start("abc", at = "b")
        view.started = false
        view.trim()
        assertEquals(listOf("b"), live)
        show()
        assertEquals(listOf("b"), live)
        view.started = true
        assertEquals(setOf("a", "b", "c"), live.toSet())
    }

    @Test
    fun anotherGuestsStripReplacesEveryPage() {
        start("abc", at = "b")
        strip = Strip("other")
        show()
        assertEquals(emptyList<String>(), live)
        assertEquals(Focus.Launcher, fronts.last().at)
        assertNull(fronts.last().page)
    }

    @Test
    fun aDisposedStripHoldsNoPageAndTakesNone() {
        start("abc", at = "b")
        view.dispose()
        assertEquals(emptyList<String>(), live)
        show()
        assertEquals(emptyList<String>(), live)
    }

    @Test
    fun aDisposedStripReportsNothing() {
        start("abc", at = "b")
        view.dispose()
        view.grab()
        view.drag(3f)
        view.release(0f)
        assertEquals(emptyList<String>(), told)
        assertEquals(emptyList<Front>(), fronts)
    }

    // --- Where a new strip takes the view ---

    private val a = Focus.On(ColumnId(1))
    private val b = Focus.On(ColumnId(2))

    @Test
    fun theViewGoesWhereTheFocusIs() {
        assertEquals(b, destination(Strip("phone", focus = b), holding = false, heading = a))
        assertNull(destination(Strip("phone", focus = b), holding = false, heading = b))
    }

    @Test
    fun aHeldStripStaysUnderTheFinger() {
        assertNull(destination(Strip("phone", focus = b, held = true), holding = true, heading = a))
    }

    @Test
    fun aHoldThatEndedElsewhereGoesToTheFocusEvenWhereItBegan() {
        assertEquals(a, destination(Strip("phone", focus = a), holding = true, heading = a))
    }
}
