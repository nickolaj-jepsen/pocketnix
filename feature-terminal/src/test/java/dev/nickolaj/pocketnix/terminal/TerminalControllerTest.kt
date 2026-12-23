package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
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
    private val other = FakeEngine("other")
    private var next = plain
    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test", tabEngine = { next })
    private val modifiers = Modifiers()
    private val settings = TerminalSettings(
        FeatureHarness.DefaultKnobs,
        Knob("textSize", KnobType.INT, 20, Visibility.Always, KnobScope.LIVE, perGuest = false),
        Knob("keepScreenOn", KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = false)
    )

    private fun controller() = TerminalController(ContextWrapper(null), tabs, settings, modifiers) {}.also { it.create() }

    private fun open(engine: FakeEngine = plain): Tab {
        next = engine
        return tabs.open(Tab.Kind.Pty("shell"), QuietBackend())
    }

    @Test
    fun aTabMovesToTheControllerThatShowsItLast() {
        val tab = open()
        val first = controller()
        val second = controller()
        first.show(tab)
        second.show(tab)
        val (left, taken) = plain.made
        assertNull(left.model)
        assertSame(taken, tabs.surfaces.surfaceOf(tab.model))
        first.release()
        assertSame(taken, tabs.surfaces.surfaceOf(tab.model))
    }

    @Test
    fun aReleasedControllerLeavesNoSurfaceOfEitherEngine() {
        val c = controller()
        c.show(open(plain))
        c.show(open(other))
        c.release()
        assertNull(plain.made.single().model)
        assertNull(other.made.single().model)
    }

    @Test
    fun aHiddenControllersTabIsDrawnOnceItIsVisible() {
        val c = controller()
        c.visible = false
        c.show(open(), focus = false)
        val surface = plain.made.single()
        assertEquals(0, surface.draws)
        c.visible = true
        assertEquals(1, surface.draws)
    }

    @Test
    fun onlyTheShownEnginesSurfaceIsOnScreen() {
        val before = open(plain)
        val after = open(other)
        val c = controller()
        c.show(before)
        c.show(after)
        assertNull(tabs.surfaces.surfaceOf(before.model))
        assertSame(other.made.single(), tabs.surfaces.surfaceOf(after.model))
        c.show(before)
        assertSame(plain.made.single(), tabs.surfaces.surfaceOf(before.model))
    }

    @Test
    fun aHeldKeyIsLetGoWhenTheViewIsNoLongerTheActiveOne() {
        val c = controller()
        modifiers.hold(Modifier.CTRL, true)
        c.active = false
        assertFalse(modifiers.active(Modifier.CTRL))
    }

    @Test
    fun aTextSizeFromAnotherViewReachesEverySurfaceAndIsNotTold() {
        val told = mutableListOf<Int>()
        val c = controller().apply { onTextSize = { told += it } }
        c.show(open(plain))
        c.show(open(other))
        c.setTextSize(31)
        assertEquals(31, plain.made.single().textPx)
        assertEquals(31, other.made.single().textPx)
        assertEquals(emptyList<Int>(), told)
    }

    @Test
    fun aHeldKeyIsLetGoWhenTheWindowLosesFocus() {
        val view = controller().view!!
        modifiers.hold(Modifier.CTRL, true)
        view.onWindowFocusChanged(true)
        assertTrue(modifiers.active(Modifier.CTRL))
        view.onWindowFocusChanged(false)
        assertFalse(modifiers.active(Modifier.CTRL))
    }
}
