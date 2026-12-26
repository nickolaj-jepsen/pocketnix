package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.terminal.TabAlerts.Companion.shouldNotify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TabAlertsTest {
    @Test
    fun notificationsPostUnlessTheirTabIsInView() {
        assertEquals(false, shouldNotify(watched = true, screenShown = true, bell = false, sinceLastBellMs = null))
        assertEquals(true, shouldNotify(watched = false, screenShown = true, bell = false, sinceLastBellMs = null))
        assertEquals(true, shouldNotify(watched = false, screenShown = false, bell = false, sinceLastBellMs = null))
    }

    @Test
    fun bellsPostOnlyWhileTheShellIsHiddenAndNotTooOften() {
        assertEquals(false, shouldNotify(watched = false, screenShown = true, bell = true, sinceLastBellMs = null))
        assertEquals(true, shouldNotify(watched = false, screenShown = false, bell = true, sinceLastBellMs = null))
        assertEquals(false, shouldNotify(watched = false, screenShown = false, bell = true, sinceLastBellMs = 5_000))
        assertEquals(true, shouldNotify(watched = false, screenShown = false, bell = true, sinceLastBellMs = 60_000))
    }

    @Test
    fun aBellNotifiesWhileAGuiWindowIsInFront() {
        val console = Idle()
        val tabs = Tabs(ContextWrapper(null), console, "test")
        val posted = mutableListOf<Boolean>()
        tabs.alerts = object : Tabs.Alerts {
            override fun alert(tab: Tab, watched: Boolean, screenShown: Boolean, title: String?, body: String?) {
                posted += shouldNotify(watched, screenShown, bell = true, sinceLastBellMs = null)
            }

            override fun seen(tab: Tab) {}
        }
        // The shell stops when a popped-out window's activity, in a task of its own, comes in front.
        tabs.screenStarted()
        tabs.screenStopped()
        val bell = byteArrayOf(7)
        console.sink.onOutput(bell, 0, bell.size)
        tabs.console.drainOutput()
        assertEquals(listOf(true), posted)
    }

    @Test
    fun alertTagsSeparateHostsSoSameTabIdsDoNotCollide() {
        val localTag = TabAlerts.notifyTag(GuestRecord.LOCAL_ID)
        val deskTag = TabAlerts.notifyTag("desk")
        val buildTag = TabAlerts.notifyTag("build")
        assertNotEquals(localTag, deskTag)
        assertNotEquals(deskTag, buildTag)
    }

    private class Idle : TerminalBackend {
        lateinit var sink: TerminalBackend.Sink

        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
            this.sink = sink
        }

        override fun write(data: ByteArray, offset: Int, count: Int) {}
        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {}
        override fun close() {}
    }
}
