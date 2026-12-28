package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.WatchState
import dev.nickolaj.pocketnix.core.GuestRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchLineTest {
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "", "SHA256:abc", watch = true)

    private fun line(state: WatchState?, sessions: List<String>? = null) = watchLine(desk, active = false, state, sessions)

    @Test
    fun aRemoteThatIsntWatchedHasNoLine() {
        assertNull(watchLine(desk.copy(watch = false), active = false, null, null))
        assertNull(watchLine(desk.copy(watch = false), active = true, null, null))
    }

    @Test
    fun theActiveOneSaysWhenItWillBe() {
        assertEquals("Watched while another guest is active.", watchLine(desk, active = true, null, null))
        assertEquals("on its card too", "Watched while another guest is active.", hostStatusLine(desk, summary = null, focused = true, null, null))
    }

    @Test
    fun aWatchThatIsUpNamesTheTerminals() {
        assertEquals("Watching. 2 terminals: shell, claude", line(WatchState.Up, listOf("shell", "claude")))
        assertEquals("Watching. 1 terminal: shell", line(WatchState.Up, listOf("shell")))
        assertEquals("Watching. No terminals.", line(WatchState.Up, emptyList()))
        assertEquals("not known", "Watching.", line(WatchState.Up))
    }

    @Test
    fun oneThatIsntSaysWhy() {
        assertEquals("Connecting…", line(WatchState.Connecting))
        assertEquals("the reason", line(WatchState.Unreachable("the reason")))
        assertEquals("the end", line(WatchState.Failed("the end")))
        assertTrue(line(WatchState.TooOld), line(WatchState.TooOld)!!.contains("too old"))
    }
}
