package dev.nickolaj.pocketnix.terminal

import android.content.Context
import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.coreui.Modifier
import dev.nickolaj.pocketnix.coreui.Modifiers
import dev.nickolaj.pocketnix.coreui.PageFlags
import dev.nickolaj.pocketnix.coreui.PageHost
import dev.nickolaj.pocketnix.engine.ConsoleLog
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** A tab as a page of the strip: whose the tab is, what the page does with its flags, and what the pages share. */
class TerminalPageTest {
    // The app's main thread runs what it's given at once too, when that comes from itself.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val harness = FeatureHarness()
    private val cache = Files.createTempDirectory("terminal-page").toFile()
    private val engine = FakeEngine("fake")
    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test", tabEngine = { engine })
    private val feature = TerminalFeature(tabs, FontCache(cache, "test"), harness.control, { null }, "test", { null }, {})
    private val keepScreenOn = MutableStateFlow(false)
    private val textSize = MutableStateFlow(20)
    private val knobs = object : KnobValues {
        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> flow(knob: Knob<T>): MutableStateFlow<T> = (if (knob.id == "keepScreenOn") keepScreenOn else textSize) as MutableStateFlow<T>

        override fun <T : Any> get(knob: Knob<T>): T = flow(knob).value

        override fun <T : Any> set(knob: Knob<T>, value: T) {
            flow(knob).value = value
        }
    }
    private val settings = TerminalSettings(
        knobs,
        Knob("textSize", KnobType.INT, 0, Visibility.Always, KnobScope.LIVE, perGuest = false),
        Knob("keepScreenOn", KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = false)
    )
    private val actions = TerminalActions(ContextWrapper(null), scope, harness.control, NoLinks)
    private val ui = TerminalUi(feature, harness.control, scope, settings, actions, MutableStateFlow(EngineCapabilities.REMOTE), { true })
    private val posted = mutableListOf<() -> Unit>()
    private val screen = TerminalPages(feature, ui, harness.control, settings, actions, scope, { 2f }) { _, run -> posted += run }
    private val activity = ContextWrapper(null)

    private val shown = PageFlags(visible = true)
    private val focused = PageFlags(focused = true, visible = true)

    private class Host : PageHost {
        var drawn = 0

        override fun drawn() {
            drawn++
        }

        override fun fullscreen(on: Boolean) = Unit
    }

    private val host = Host()

    @After
    fun tearDown() {
        scope.cancel()
        harness.close()
        cache.deleteRecursively()
    }

    private fun open(): Tab = tabs.open(Tab.Kind.Pty("shell"), QuietBackend())

    private fun page(tab: Tab, context: Context = activity) = screen.page(tab.id).open(context, host) as TerminalPage

    @Test
    fun aPageHasItsTabFromTheStartButIsNotOnScreen() {
        val tab = open()
        page(tab)
        assertSame(tab.model, engine.made.single().model)
        assertNull(tabs.surfaces.surfaceOf(tab.model))
    }

    @Test
    fun pagesOfDifferentTabsLiveSideBySide() {
        val one = open()
        val two = open()
        page(one).flags(shown)
        page(two).flags(shown)
        val (first, second) = engine.made
        assertSame(first, tabs.surfaces.surfaceOf(one.model))
        assertSame(second, tabs.surfaces.surfaceOf(two.model))
    }

    @Test
    fun aTabAnotherViewTookComesBackWhenThePageShows() {
        val tab = open()
        val first = page(tab)
        first.flags(shown)
        first.flags(PageFlags())
        page(tab, ContextWrapper(null)).flags(shown)
        val (left, taken) = engine.made
        assertNull(left.model)
        // A change of the tabs is no reason to take it from who shows it.
        open()
        assertSame(tab.model, taken.model)
        first.flags(shown)
        assertSame(left, tabs.surfaces.surfaceOf(tab.model))
        assertNull(taken.model)
    }

    @Test
    fun aPageThatStillHasItsTabIsNotDrawnAnewForItsFocus() {
        val page = page(open())
        page.flags(shown)
        val before = engine.made.single().draws
        page.flags(focused)
        assertEquals(before, engine.made.single().draws)
    }

    @Test
    fun aMenuOverThePageIsWaitedForButNotForGood() {
        val tab = open()
        val other = open()
        val page = page(tab).apply { flags(focused) }
        val surface = engine.made.single()
        val waiting = scope.launch { page.controller.awaitWindow(limitMs = 10 * FeatureHarness.TIMEOUT_MS) }
        assertTrue(waiting.isActive)
        surface.windowFocus = true
        runBlocking { withTimeout(FeatureHarness.TIMEOUT_MS) { waiting.join() } }
        surface.windowFocus = false
        assertTrue("a page nobody works in", scope.launch { screen.awaitWindow(other.id) }.isCompleted)
        runBlocking { withTimeout(FeatureHarness.TIMEOUT_MS) { screen.awaitWindow(tab.id) } }
    }

    @Test
    fun aReopenedTabStaysOnItsPage() {
        val backend = QuietBackend()
        val tab = tabs.open(Tab.Kind.Pty("shell"), backend)
        page(tab).flags(shown)
        backend.sink.onExit(0, null)
        tab.drainOutput()
        val again = tabs.reopen(tab.id, QuietBackend())!!
        assertNotSame(tab.model, again.model)
        assertSame(engine.made.single(), tabs.surfaces.surfaceOf(again.model))
    }

    @Test
    fun aReopenedTabStaysWithThePageThatShowsIt() {
        val backend = QuietBackend()
        val tab = tabs.open(Tab.Kind.Pty("shell"), backend)
        val shows = page(tab)
        page(tab, ContextWrapper(null))
        shows.flags(shown)
        backend.sink.onExit(0, null)
        tab.drainOutput()
        val again = tabs.reopen(tab.id, QuietBackend())!!
        assertSame(engine.made.first(), tabs.surfaces.surfaceOf(again.model))
    }

    @Test
    fun aReleasedPageLetsGoOfItsTabForGood() {
        val tab = open()
        val page = page(tab)
        page.flags(focused)
        page.release()
        page.release()
        page.flags(focused)
        assertNull(engine.made.single().model)
        assertFalse(screen.isFocused(tab.id))
    }

    @Test
    fun theScreenStaysOnOnlyWhileThePageShows() {
        val page = page(open())
        keepScreenOn.value = true
        assertFalse(page.controller.keepScreenOn)
        page.flags(shown)
        assertTrue(page.controller.keepScreenOn)
        keepScreenOn.value = false
        assertFalse(page.controller.keepScreenOn)
        keepScreenOn.value = true
        page.flags(PageFlags())
        assertFalse(page.controller.keepScreenOn)
    }

    @Test
    fun theStripHearsOfTheFirstPictureOnceAndOutsideTheDraw() {
        page(open())
        val client = engine.made.single().client!!
        client.drawn()
        client.drawn()
        assertEquals(0, host.drawn)
        posted.forEach { it() }
        assertEquals(1, host.drawn)
    }

    @Test
    fun theStripHearsNothingOfAPageItReleased() {
        val page = page(open())
        engine.made.single().client!!.drawn()
        page.release()
        posted.forEach { it() }
        assertEquals(0, host.drawn)
    }

    @Test
    fun aPageWithoutASizeAnswersThatThereIsNoPicture() {
        val answers = mutableListOf<Any?>()
        page(open()).still(0.5f) { answers += it }
        assertEquals(listOf<Any?>(null), answers)
    }

    @Test
    fun aPinchInOnePageSizesTheTextOfTheOthers() {
        val left = page(open())
        page(open())
        val (from, other) = engine.made
        from.client!!.onScale(2f)
        // The view is gone before the pinch's delay is over.
        left.release()
        assertEquals(40, other.textPx)
        assertEquals(40, textSize.value)
    }

    @Test
    fun aSizeSetInTheSettingsReachesTheOpenPagesOfEveryHost() {
        page(open())
        val desk = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test", tabEngine = { engine })
        val deskFeature = TerminalFeature(desk, FontCache(cache, "test"), harness.control, { null }, "test", { null }, {})
        val onDesk = desk.open(Tab.Kind.Pty("shell"), QuietBackend())
        TerminalPages(deskFeature, ui, harness.control, settings, actions, scope, { 2f }) { _, run -> posted += run }.page(onDesk.id).open(activity, host)
        textSize.value = 31
        assertEquals(listOf(31, 31), engine.made.map { it.textPx })
    }

    @Test
    fun aPinchUnderWayOutlastsASizeFromElsewhere() {
        val page = page(open())
        val surface = engine.made.single()
        surface.client!!.onScale(2f)
        textSize.value = 31
        assertEquals(20, surface.textPx)
        page.release()
        assertEquals(40, textSize.value)
    }

    @Test
    fun onlyTheFocusedPageMayHaveTheKeysAndASelection() {
        val tab = open()
        val page = page(tab)
        assertFalse(page.controller.active)
        page.flags(focused)
        assertTrue(page.controller.active)
        assertTrue(screen.isFocused(tab.id))
        engine.made.single().selecting = true
        page.flags(shown)
        assertFalse(page.controller.active)
        assertFalse(screen.isFocused(tab.id))
        assertFalse(engine.made.single().selecting)
    }

    @Test
    fun theFocusPassesInEitherOrder() {
        val one = open()
        val two = open()
        val first = page(one)
        val second = page(two)
        first.flags(focused)
        second.flags(focused)
        first.flags(shown)
        assertTrue(screen.isFocused(two.id))
        second.flags(shown)
        first.flags(focused)
        assertTrue(screen.isFocused(one.id))
    }

    @Test
    fun endingASelectionSaysWhetherThereWasOne() {
        val page = page(open())
        assertFalse(page.endSelection())
        engine.made.single().selecting = true
        assertTrue(page.endSelection())
    }

    @Test
    fun theKeyboardTakesFromTheTerminalsBottom() {
        val page = page(open())
        assertEquals(8, page.place.bottomMargin)
        page.covered(300)
        assertEquals(308, page.place.bottomMargin)
        page.covered(0)
        assertEquals(8, page.place.bottomMargin)
    }

    @Test
    fun aBannerThatStaysTakesFromTheTerminalsTop() {
        val page = page(open())
        page.coveredAbove(120)
        assertEquals(128, page.place.topMargin)
        page.covered(300)
        assertEquals(128 to 308, page.place.topMargin to page.place.bottomMargin)
        page.coveredAbove(0)
        assertEquals(8, page.place.topMargin)
    }

    @Test
    fun aLowTerminalStaysUnderTheBanner() {
        assertEquals(120, roomAbove(above = 120, height = 360, least = 240))
        assertEquals(0, roomAbove(above = 120, height = 359, least = 240))
    }

    @Test
    fun theRowThatSaysWhatEndedTheTerminalTakesFromItsHeight() {
        val backend = QuietBackend()
        val tab = tabs.open(Tab.Kind.Pty("shell"), backend)
        val page = page(tab)
        assertFalse(page.footShows)
        backend.sink.onExit(1, null)
        tab.drainOutput()
        assertTrue(page.footShows)
        assertEquals(104, page.place.bottomMargin)
        page.covered(300)
        assertEquals(404, page.place.bottomMargin)
        tabs.reopen(tab.id, QuietBackend())
        assertFalse(page.footShows)
        assertEquals(308, page.place.bottomMargin)
    }

    @Test
    fun aTerminalThatOnlyLostItsLinkHasNoSuchRow() {
        val backend = QuietBackend()
        val tab = tabs.open(Tab.Kind.Pty("shell"), backend, session("s1"))
        val page = page(tab)
        backend.sink.onExit(null, "lost")
        tab.drainOutput()
        assertTrue(tab.ended)
        assertFalse(page.footShows)
    }

    /** That screen has no scrollback for what the row would push off it. */
    @Test
    fun aFullScreenProgramsLastScreenKeepsItsHeight() {
        val backend = QuietBackend()
        val tab = tabs.open(Tab.Kind.Pty("shell"), backend)
        val page = page(tab)
        val screen = "\u001b[?1049h".toByteArray()
        backend.sink.onOutput(screen, 0, screen.size)
        backend.sink.onExit(-9, null)
        tab.drainOutput()
        assertTrue(tab.over)
        assertEquals(8, page.place.bottomMargin)
    }

    @Test
    fun theTerminalStandsClearOfTheFramesCorners() {
        val place = page(open()).place
        assertEquals(listOf(12, 8, 12), listOf(place.leftMargin, place.topMargin, place.rightMargin))
    }

    @Test
    fun theModifiersAreOneStateForAnActivitysPagesAndNewForTheNext() {
        val first = page(open())
        first.controller.modifiers.tap(Modifier.CTRL)
        assertTrue(page(open()).controller.modifiers.active(Modifier.CTRL))
        assertFalse(page(open(), ContextWrapper(null)).controller.modifiers.active(Modifier.CTRL))
    }

    @Test
    fun aKeyHeldInTheFocusedPageStaysHeldWhileANeighbourComesAndGoes() {
        val page = page(open())
        page.flags(focused)
        page.controller.modifiers.hold(Modifier.CTRL, Modifiers.Holder.VOLUME_KEY)
        val neighbour = page(open())
        neighbour.flags(shown)
        neighbour.flags(PageFlags())
        assertTrue(page.controller.modifiers.active(Modifier.CTRL))
        page.flags(shown)
        assertFalse(page.controller.modifiers.active(Modifier.CTRL))
    }

    @Test
    fun unsentTextStaysWithItsTerminal() {
        val one = open()
        val two = open()
        val first = page(one)
        first.draft.text.value = "git status"
        assertEquals("", page(two).draft.text.value)
        first.release()
        assertEquals("git status", page(one).draft.text.value)
    }

    @Test
    fun aClosedTerminalsUnsentTextIsForgotten() {
        val tab = open()
        val other = open()
        page(tab).draft.text.value = "one"
        page(other).draft.text.value = "two"
        screen.keepDrafts(listOf(other))
        assertEquals("", screen.draft(tab.id).text.value)
        assertEquals("two", screen.draft(other.id).text.value)
    }

    private fun session(id: String) = TabSession("desk", "shell", null, "test", { null }, { _, _, _ -> }, existing = id)

    @Test
    fun unsentTextWaitsForASessionThatLeavesTheScreen() {
        val tab = tabs.open(Tab.Kind.Pty("shell"), QuietBackend(), session("s1"))
        page(tab).draft.text.value = "git status"
        tabs.releaseAll()
        screen.keepDrafts(tabs.all())
        val other = tabs.open(Tab.Kind.Pty("shell"), QuietBackend(), session("s2"))
        val again = tabs.open(Tab.Kind.Pty("shell"), QuietBackend(), session("s1"))
        screen.keepDrafts(tabs.all())
        assertEquals("git status", page(again).draft.text.value)
        assertEquals("", page(other).draft.text.value)
    }

    @Test
    fun unsentTextGoesWithASessionThatIsClosed() {
        val tab = tabs.open(Tab.Kind.Pty("shell"), QuietBackend(), session("s1"))
        page(tab).draft.text.value = "git status"
        tabs.close(tab.id)
        screen.keepDrafts(tabs.all())
        val again = tabs.open(Tab.Kind.Pty("shell"), QuietBackend(), session("s1"))
        screen.keepDrafts(tabs.all())
        assertEquals("", page(again).draft.text.value)
    }

    @Test
    fun composeOpensTheKeyboardForItsField() {
        val page = page(open()).apply { flags(focused) }
        var shown = 0
        page.draft.place.show = { shown++ }
        screen.compose()
        assertEquals(1, shown)
    }

    @Test
    fun theKeyboardIsTheTerminalsWhereNobodyTypesInTheComposer() {
        val page = page(open()).apply { flags(focused) }
        var shown = 0
        page.draft.place.show = { shown++ }
        page.controller.showKeyboard()
        assertEquals(0, shown)
    }

    @Test
    fun theComposerClosesWithTheLastPage() {
        val first = page(open())
        val second = page(open())
        ui.compose()
        first.release()
        assertTrue(ui.composerOpen.value)
        second.release()
        assertFalse(ui.composerOpen.value)
    }
}
