package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.WatchState
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The line under a host's name in the hosts sheet. */
class WatchLineTest {
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "", "SHA256:abc", watch = true)

    private fun line(state: WatchState?, sessions: List<String>? = null, phase: VmPhase = VmPhase.Stopped, guest: GuestRecord = desk, connected: Boolean = false) = hostStatusLine(guest, WorkspaceSummary(guest.id, guest.name, local = false, GuestStatus(phase, boots = false), focused = true, connected = connected), state, sessions)

    @Test
    fun withoutAWatchItsOnlyTheState() {
        assertEquals("Disconnected", line(null, guest = desk.copy(watch = false)))
        assertEquals("before anything is known of it", "Disconnected", hostStatusLine(desk.copy(watch = false), null, null, null))
    }

    @Test
    fun aWatchStandsBehindTheState() {
        for (state in listOf(null, WatchState.Connecting, WatchState.Up)) assertEquals("$state", "Disconnected · notifications on", line(state))
    }

    @Test
    fun aWatchThatIsUpNamesTheTerminals() {
        assertEquals("Disconnected · 2 terminals: shell, claude", line(WatchState.Up, listOf("shell", "claude")))
        assertEquals("Disconnected · 1 terminal: shell", line(WatchState.Up, listOf("shell")))
        assertEquals("Disconnected · notifications on", line(WatchState.Up, emptyList()))
    }

    @Test
    fun oneThatIsntSaysWhy() {
        assertEquals("Disconnected · no notifications: the reason", line(WatchState.Unreachable("the reason")))
        assertEquals("Disconnected · no notifications: the end", line(WatchState.Failed("the end")))
        val old = line(WatchState.TooOld)
        assertTrue(old, old.startsWith("Disconnected · no notifications: ") && "too old" in old)
    }

    @Test
    fun aHostThatFailedSaysWhyWhateverItsWatchDoes() {
        assertEquals("Failed: no route", line(WatchState.Up, listOf("shell"), VmPhase.Failed("no route")))
        assertEquals("one that refuses is connected", "Refused: too old", line(null, phase = VmPhase.Refused("too old"), connected = true))
    }

    @Test
    fun whileItsConnectedTheWatchHasNoWord() {
        assertEquals("Connected", line(null, phase = VmPhase.Running("desk"), connected = true))
    }
}
