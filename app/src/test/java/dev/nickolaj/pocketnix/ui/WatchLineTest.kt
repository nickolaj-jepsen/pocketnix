package dev.nickolaj.pocketnix.ui

import dev.nickolaj.pocketnix.WatchState
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.WorkspaceSummary
import org.junit.Assert.assertEquals
import org.junit.Test

/** The line under a host's name in the hosts sheet. */
class WatchLineTest {
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.SSH, "desk.lan", 22, "me", "", "SHA256:abc", watch = true)

    private val asleep = LinkFailure("Can't reach desk.lan:22: host unreachable", "host unreachable", "connect failed: EHOSTUNREACH (No route to host)")

    private fun line(state: WatchState?, sessions: List<String>? = null, phase: VmPhase = VmPhase.Stopped, guest: GuestRecord = desk, connected: Boolean = false, failure: LinkFailure? = null) = hostStatusLine(guest, WorkspaceSummary(guest.id, guest.name, local = false, GuestStatus(phase, boots = guest is GuestRecord.Local, failure = failure), focused = true, connected = connected, pages = if (connected) 3 else 0), state, sessions)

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
        assertEquals("Disconnected · no notifications: host unreachable", line(WatchState.Unreachable(asleep)))
        assertEquals("No notifications: ${asleep.message}", watchDetail(WatchState.Unreachable(asleep), null))
        assertEquals("Disconnected · no notifications: host unreachable", line(WatchState.Failed(asleep)))
        assertEquals("Disconnected · no notifications: the agent there is too old", line(WatchState.TooOld))
    }

    /** The host's own reason is as good as the watch's, until the watch gets through. */
    @Test
    fun aHostThatFailedSaysSoOnce() {
        fun failed(state: WatchState?, sessions: List<String>? = null) = line(state, sessions, VmPhase.Failed(asleep.message), failure = asleep)
        assertEquals("Failed: host unreachable", failed(null))
        assertEquals("Failed: host unreachable", failed(WatchState.Connecting))
        assertEquals("Failed: host unreachable · no notifications", failed(WatchState.Unreachable(asleep)))
        assertEquals("Failed · 2 terminals: shell, claude", failed(WatchState.Up, listOf("shell", "claude")))
    }

    @Test
    fun oneThatIsConnectedSaysWhatsWrongOrItsPages() {
        fun connected(phase: VmPhase, guest: GuestRecord = desk, failure: LinkFailure? = null) = line(null, phase = phase, guest = guest, connected = true, failure = failure)
        assertEquals("Connected · 3 pages", connected(VmPhase.Running("desk")))
        assertEquals("Refused: too old", connected(VmPhase.Refused("too old")))
        assertEquals("Not answering: host unreachable", connected(VmPhase.AgentLate, failure = asleep))
        for (silent in listOf(VmPhase.Lost, VmPhase.AgentLate)) assertEquals("Not answering: see the console", connected(silent, GuestRecord.Local("Phone VM", "avf")))
        assertEquals("one that's dialed again", "Connecting · 3 pages", connected(VmPhase.Lost, failure = asleep))
    }
}
