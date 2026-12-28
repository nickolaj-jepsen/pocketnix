package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import android.view.KeyEvent
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.coreui.Modifier
import dev.nickolaj.pocketnix.coreui.Modifiers
import dev.nickolaj.pocketnix.engine.ConsoleLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** One view among several: which tab it has, when it's drawn, and what it leaves behind. */
class TerminalControllerTest {
    private val plain = FakeEngine("plain")
    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test", tabEngine = { plain })
    private val modifiers = Modifiers()
    private val settings = TerminalSettings(
        FeatureHarness.DefaultKnobs,
        Knob("textSize", KnobType.INT, 20, Visibility.Always, KnobScope.LIVE, perGuest = false),
        Knob("keepScreenOn", KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = false)
    )

    private fun controller() = TerminalController(ContextWrapper(null), tabs, settings, modifiers, 2f).also { it.create() }

    private fun open(): Tab = tabs.open(Tab.Kind.Pty("shell"), QuietBackend())

    private lateinit var shows: TerminalController

    private fun enter() = plain.made.single().client!!.onKeyDown(KeyEvent.KEYCODE_ENTER, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))

    private fun session(existing: String? = null, closed: MutableList<String> = mutableListOf()) = TabSession("desk", "shell", null, "test", { null }, { _, id, _ -> closed += id }, existing)

    /** Shows a tab of [session] whose stream has ended. */
    private fun ended(session: TabSession, reopened: MutableList<Int>): Tab {
        val backend = QuietBackend()
        val tab = tabs.open(Tab.Kind.Pty("shell"), backend, session)
        shows = controller().apply { onReopen = { reopened += it } }
        shows.show(tab)
        backend.sink.onExit(null, null)
        tab.drainOutput()
        return tab
    }

    @Test
    fun aTabMovesToTheControllerThatShowsItLast() {
        val tab = open()
        val first = controller().apply { visible = true }
        val second = controller().apply { visible = true }
        first.show(tab)
        second.show(tab)
        val (left, taken) = plain.made
        assertNull(left.model)
        assertSame(taken, tabs.surfaces.surfaceOf(tab.model))
        first.release()
        assertSame(taken, tabs.surfaces.surfaceOf(tab.model))
    }

    @Test
    fun aReleasedControllerLeavesNoSurface() {
        val c = controller()
        c.show(open())
        c.release()
        assertNull(plain.made.single().model)
    }

    @Test
    fun aHiddenControllersTabIsDrawnOnceItIsVisible() {
        val c = controller()
        c.show(open())
        val surface = plain.made.single()
        assertEquals(0, surface.draws)
        c.visible = true
        assertEquals(1, surface.draws)
    }

    @Test
    fun aHeldKeyIsLetGoWhenTheViewIsNoLongerTheActiveOne() {
        val c = controller().apply { active = true }
        modifiers.hold(Modifier.CTRL, Modifiers.Holder.VOLUME_KEY)
        c.active = false
        assertFalse(modifiers.active(Modifier.CTRL))
    }

    @Test
    fun aTextSizeFromElsewhereReachesTheSurface() {
        val c = controller()
        c.show(open())
        c.setTextSize(31)
        assertEquals(31, plain.made.single().textPx)
    }

    @Test
    fun enterOnALostTabGetsItsSessionBackAndEndsNothing() {
        val reopened = mutableListOf<Int>()
        val closed = mutableListOf<String>()
        val held = session("s1", closed)
        val tab = ended(held, reopened)
        assertTrue(enter())
        assertEquals(listOf(tab.id), reopened)
        assertTrue(tab in tabs.all())
        assertFalse(held.closedForGood)
        assertEquals(emptyList<String>(), closed)
    }

    @Test
    fun enterOnAnEndedTabClosesIt() {
        val reopened = mutableListOf<Int>()
        val tab = ended(session(), reopened)
        assertTrue(enter())
        assertEquals(emptyList<Int>(), reopened)
        assertFalse(tab in tabs.all())
    }

    @Test
    fun theEnterThatBroughtATabBackTypesNothingWhileHeld() {
        val tab = ended(session("s1"), mutableListOf())
        assertTrue(shows.enter(repeated = false))
        assertTrue(tab.model.resume(QuietBackend()))
        assertTrue(shows.enter(repeated = true))
        assertFalse(shows.enter(repeated = false))
        assertFalse(shows.enter(repeated = true))
    }

    @Test
    fun anEnterHeldSinceBeforeTheEndNeitherReopensNorCloses() {
        val reopened = mutableListOf<Int>()
        val tab = ended(session("s1"), reopened)
        assertTrue(shows.enter(repeated = true))
        assertEquals(emptyList<Int>(), reopened)
        assertTrue(tab in tabs.all())
    }

    @Test
    fun aBarKeyFollowsWhatTheKeyboardIsComposing() {
        val c = controller()
        c.show(open())
        val surface = plain.made.single()
        surface.composing = "ls"
        c.press("ENTER")
        surface.composing = "a"
        c.press("/")
        assertEquals("ls<66>a/", surface.typed.toString())
    }

    @Test
    fun aModifierIsForWhatComesAfterIt() {
        val c = controller()
        c.show(open())
        val surface = plain.made.single()
        surface.composing = "ls"
        c.press("CTRL")
        assertEquals("ls", surface.typed.toString())
        assertTrue(modifiers.active(Modifier.CTRL))
    }

    @Test
    fun shiftIsForTheNextOfTheBarsLetters() {
        val c = controller()
        c.show(open())
        c.press("SHIFT")
        c.press("a")
        c.press("b")
        assertEquals("Ab", plain.made.single().typed.toString())
    }

    @Test
    fun aPasteFollowsWhatTheKeyboardIsComposing() {
        val c = controller().apply { visible = true }
        c.show(open())
        val surface = plain.made.single()
        surface.composing = "ls"
        c.paste("-la", submit = false)
        assertEquals("ls", surface.typed.toString())
        surface.composing = "ls"
        surface.client!!.pasteRequested()
        assertEquals("lsls", surface.typed.toString())
    }

    @Test
    fun textSharedInTheTerminalGoesToThePagesShare() {
        val shared = mutableListOf<String>()
        val c = controller().apply { onShare = { shared += it } }
        c.show(open())
        plain.made.single().client!!.share("picked")
        assertEquals(listOf("picked"), shared)
    }

    @Test
    fun aHeldKeyIsLetGoWhenTheWindowLosesFocus() {
        val view = controller().apply { active = true }.view!!
        modifiers.hold(Modifier.CTRL, Modifiers.Holder.VOLUME_KEY)
        view.onWindowFocusChanged(true)
        assertTrue(modifiers.active(Modifier.CTRL))
        view.onWindowFocusChanged(false)
        assertFalse(modifiers.active(Modifier.CTRL))
    }
}
