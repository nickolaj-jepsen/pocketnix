package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.core.GuestLifecycle
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchStartTest {
    private val local = GuestRecord.Local("Phone", "avf")
    private val desk = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "h", 1, "", "", null)

    /** A stopped guest whose [activate] answers [activates] and switches only when the test says. */
    private class Guest(private val activates: Boolean = true) : GuestLifecycle {
        override val state: StateFlow<VmState> = MutableStateFlow(VmState.Stopped)
        override val status: StateFlow<GuestStatus> = MutableStateFlow(GuestStatus(VmPhase.Stopped, boots = true))
        override val guests: StateFlow<List<GuestRecord>> = MutableStateFlow(emptyList())
        override val hostNames: StateFlow<Map<String, String>> = MutableStateFlow(emptyMap())
        override fun startIfReady() = emptyList<Requirement>()
        override fun activate(id: String) = activates
        override fun switchBlocked(): String? = null
    }

    @Test
    fun aSwitchWaitsUntilTheOtherGuestIsActive() = runBlocking {
        val active = MutableStateFlow<GuestRecord>(local)
        val switching = async(Dispatchers.Default) { Guest().activateAndWait(desk.id, active) }
        // Its stop is still under way.
        assertNull(withTimeoutOrNull(STILL_WAITING_MS) { switching.await() })
        active.value = desk
        assertTrue(switching.await())
    }

    @Test
    fun aRefusedSwitchSaysSo() = runBlocking {
        assertFalse(Guest(activates = false).activateAndWait(desk.id, MutableStateFlow(local)))
    }

    private companion object {
        // Nothing here waits on anything but the flow: a return it shouldn't make shows well within this.
        const val STILL_WAITING_MS = 200L
    }
}
