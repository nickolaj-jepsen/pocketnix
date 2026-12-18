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

    /** Boots the active guest, into the boot menu if [bootMenu]; a stop in progress finishes first, and a running guest is left alone. */
    fun start(bootMenu: Boolean = false)

    /** What the active engine still needs from the phone, read now. */
    fun unmetRequirements(): List<Requirement>

    /** Every guest; [FeatureHost.guest] is the active one. */
    val guests: StateFlow<List<GuestRecord>>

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
