package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.engine.ConsoleLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Several surfaces at once: who has a model, and when each is drawn. */
class TerminalSurfacesTest {
    private class Quiet : TerminalBackend {
        lateinit var sink: TerminalBackend.Sink

        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
            this.sink = sink
        }

        override fun write(data: ByteArray, offset: Int, count: Int) = Unit
        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = Unit
        override fun close() = Unit
    }

    private val tabs = Tabs(ContextWrapper(null), ConsoleLog().backend(), "test")
    private val surfaces = tabs.surfaces
    private val guest = Quiet()
    private val tab = tabs.open(Tab.Kind.Pty("shell"), guest)
    private val other = tabs.open(Tab.Kind.Pty("shell"), Quiet())
    private val first = FakeSurface()
    private val second = FakeSurface()

    private fun output(text: String) {
        val bytes = text.toByteArray()
        guest.sink.onOutput(bytes, 0, bytes.size)
        tab.drainOutput()
    }

    private fun FakeSurface.shows(tab: Tab) {
        surfaces.attach(this, tab.model)
        surfaces.setVisible(this, true)
    }

    @Test
    fun aModelLeavesTheSurfaceThatHadItForTheNext() {
        first.shows(tab)
        second.shows(tab)
        assertNull(first.model)
        assertSame(tab.model, second.model)
        assertSame(second, surfaces.surfaceOf(tab.model))
    }

    @Test
    fun surfacesOfDifferentModelsLiveSideBySide() {
        first.shows(tab)
        second.shows(other)
        assertSame(first, surfaces.surfaceOf(tab.model))
        assertSame(second, surfaces.surfaceOf(other.model))
    }

    @Test
    fun aLateDetachOfTheOldSurfaceLeavesTheNewOneItsModel() {
        first.shows(tab)
        second.shows(tab)
        surfaces.detach(first)
        assertSame(second, surfaces.surfaceOf(tab.model))
    }

    @Test
    fun aDetachedSurfaceHasNoModelAndIsFoundForNone() {
        first.shows(tab)
        surfaces.detach(first)
        assertNull(first.model)
        assertNull(surfaces.surfaceOf(tab.model))
    }

    @Test
    fun aHiddenSurfaceIsFoundForNoModel() {
        first.shows(tab)
        surfaces.setVisible(first, false)
        assertNull(surfaces.surfaceOf(tab.model))
    }

    @Test
    fun outputDrawsOnlyItsOwnSurface() {
        tabs.screenStarted()
        first.shows(tab)
        second.shows(other)
        output("hello")
        assertEquals(1, first.draws)
        assertEquals(0, second.draws)
    }

    @Test
    fun outputForAHiddenSurfaceIsDrawnOnceItIsVisible() {
        tabs.screenStarted()
        first.shows(tab)
        surfaces.setVisible(first, false)
        output("one")
        output("two")
        assertEquals(0, first.draws)
        surfaces.setVisible(first, true)
        assertEquals(1, first.draws)
    }

    @Test
    fun aSurfaceWithNothingNewIsNotDrawnWhenItBecomesVisible() {
        first.shows(tab)
        surfaces.setVisible(first, false)
        surfaces.setVisible(first, true)
        assertEquals(0, first.draws)
    }

    @Test
    fun outputWhileTheScreenIsStoppedIsDrawnAtItsStartInEverySurface() {
        first.shows(tab)
        tabs.select(other.id)
        output("hello")
        assertEquals(0, first.draws)
        tabs.screenStarted()
        assertEquals(1, first.draws)
    }

    @Test
    fun theSelectedTabIsDrawnAtEveryStart() {
        first.shows(tab)
        tabs.select(tab.id)
        tabs.screenStarted()
        assertEquals(1, first.draws)
    }

    @Test
    fun aProgramsNewColoursRepaintEverySurface() {
        first.shows(tab)
        second.shows(other)
        output("\u001b]11;#102030\u0007")
        assertEquals(1, first.repaints)
        assertEquals(1, second.repaints)
    }
}
