package dev.nickolaj.pocketnix.core

import android.os.ParcelFileDescriptor

/**
 * The VM's RAM, in shared memory the app makes and maps: the engine runs the
 * guest on it, and PAGES commits (gui-protocol.md) point into it, so frames
 * cross without going over the stream. One at a time: one local VM per app.
 */
object GuestRam {
    /**
     * Whether the VM runs on the RAM this maps ([backsVm]), so the GUI link
     * may ask for PAGES commits.
     */
    @Volatile var mapped = false
        private set

    private var fd: ParcelFileDescriptor? = null

    /**
     * Makes and maps [bytes] of guest RAM at [spec]'s base, replacing any
     * made before; returns the descriptor for the engine to back the VM
     * with, valid until [release], or throws.
     */
    @Synchronized
    fun create(spec: GuestRamSpec, bytes: Long): ParcelFileDescriptor {
        release()
        val n = GuestRamNative.create(spec.base, bytes)
        check(n >= 0) { "shared memory for guest RAM: errno ${-n}" }
        return ParcelFileDescriptor.adoptFd(n).also { fd = it }
    }

    /** The VM's config carries [create]'s descriptor as its RAM. */
    @Synchronized
    fun backsVm() {
        check(fd != null) { "no guest RAM made" }
        mapped = true
    }

    /** Unmaps guest RAM, after any copy from it ends. */
    @Synchronized
    fun release() {
        if (fd == null) return
        mapped = false
        GuestRamNative.release()
        fd?.close()
        fd = null
    }
}

// Apart from GuestRam so that reading [GuestRam.mapped] loads no library (JVM tests).
// The gather that reads this memory is the GUI's (GuiNative.guestRamGather), in the same library.
private object GuestRamNative {
    init {
        System.loadLibrary("pocketnix_gui")
    }

    /**
     * Makes shared memory of [size] bytes standing for guest-physical
     * [base, base + size) and maps it for the gather, replacing any mapped
     * before. Returns its fd, or minus errno.
     */
    @JvmStatic external fun create(base: Long, size: Long): Int

    /** Unmaps guest RAM once no gather reads it. */
    @JvmStatic external fun release()
}
