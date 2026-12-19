package dev.nickolaj.pocketnix.vmproc

import android.os.SystemClock
import dev.nickolaj.pocketnix.core.VmState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * How long the process that holds the VM is needed, by what its service hears. Everything here runs on the service's one
 * thread, but for [diskHeld].
 */
internal class HostLife(
    /** [VmHost.state]. */
    private val state: StateFlow<VmState>,
    /** The disk is claimed by this process, or that can't be told. */
    private val diskHeld: suspend () -> Boolean,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val pause: suspend () -> Unit = { delay(CHECK_MS) }
) {
    private var hadVm = false
    private var abandoned = false
    private var downSince = now()

    /** The service was started, for a VM that's up or on its way: the one before it is no reason to end. */
    fun started() {
        if (state.value.up()) return
        hadVm = false
        abandoned = false
        downSince = now()
    }

    /** A client bound to the process, the first or one after the last was [unbound]. */
    fun bound() {
        abandoned = false
    }

    fun unbound() {
        abandoned = true
    }

    /** Returns, in the turn of the thread in which [retire] said yes, once [VmHost.done] does. */
    suspend fun awaitDone(retire: () -> Boolean) {
        while (true) {
            // Not left to a change of [state]: a VM that came and went between two looks is none.
            if (state.value.up()) {
                state.first { !it.up() }
                hadVm = true
                downSince = now()
            }
            val held = diskHeld()
            if (VmHost.done(state.value.up(), held, hadVm, abandoned, now() - downSince) && retire()) return
            pause()
        }
    }

    private companion object {
        /** How often a process without a VM looks whether it's done. */
        const val CHECK_MS = 250L
    }
}
