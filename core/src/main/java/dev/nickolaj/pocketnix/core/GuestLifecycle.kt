package dev.nickolaj.pocketnix.core

import android.content.Context
import kotlinx.coroutines.flow.StateFlow

/**
 * The active guest's run state and how to start it, for screens outside `:app`
 * that show or need a running guest. The application implements it, with the
 * same thread and timing guarantees as [FeatureHost]. Stopping stays with
 * `:app`'s own surfaces.
 */
interface GuestLifecycle {
    val state: StateFlow<VmState>

    val status: StateFlow<GuestStatus>

    /**
     * Boots or connects the active guest if nothing is missing, on the main
     * thread; a stop in progress finishes first, and a guest that's up is left
     * alone.
     *
     * @return what the guest's engine still needs, read now: empty for one that's up or starting
     */
    fun startIfReady(): List<Requirement>

    /** Every guest; [FeatureHost.guest] is the active one. */
    val guests: StateFlow<List<GuestRecord>>

    /** The [guests]' names by id, for places that have to tell them apart: none while there's only one that this phone can run or reach. */
    val hostNames: StateFlow<Map<String, String>>

    /**
     * Makes guest [id] active, on the main thread: the old guest's tabs and
     * windows end, a local VM keeps running, and a remote connects. False when
     * there is no such guest, or a switch must wait ([switchBlocked]).
     */
    fun activate(id: String): Boolean

    /** Why a switch can't happen now, or null. */
    fun switchBlocked(): String?
}

/** The application, as the [GuestLifecycle] of its active guest. */
val Context.guestLifecycle: GuestLifecycle get() = applicationContext as GuestLifecycle
