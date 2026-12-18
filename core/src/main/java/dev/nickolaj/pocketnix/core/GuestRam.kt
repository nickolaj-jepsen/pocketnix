package dev.nickolaj.pocketnix.core

import android.os.ParcelFileDescriptor

/**
 * The VM's RAM, in shared memory the app makes and maps: the engine runs the
 * guest on it, and PAGES commits (gui-protocol.md) point into it, so frames
 * cross without going over the stream. One at a time: one local VM per app.
 * The process that runs the VM makes it ([create]) and can [share] it with
 * one that [adopt]s it.
 */
object GuestRam {
    /**
     * Whether the VM runs on the RAM this maps ([backsVm], [adopt]), so the
     * GUI link may ask for PAGES commits.
     */
    @Volatile var mapped = false
        private set

    private var fd: ParcelFileDescriptor? = null

    /**
     * Makes and maps [bytes] of guest RAM at [spec]'s base, replacing any
     * made before; returns the descriptor for the engine to back the VM
     * with, valid until [release], or throws. [memfd] asks for a real memfd,
     * which a child process can map, where Android's own shared memory may be
     * ashmem.
     */
    @Synchronized
    fun create(spec: GuestRamSpec, bytes: Long, memfd: Boolean = false): ParcelFileDescriptor {
        release()
        val n = GuestRamNative.create(spec.base, bytes, memfd)
        check(n >= 0) { "shared memory for guest RAM: errno ${-n}" }
        return ParcelFileDescriptor.adoptFd(n).also { fd = it }
    }

    /** The VM's config carries [create]'s descriptor as its RAM. */
    @Synchronized
    fun backsVm() {
        check(fd != null) { "no guest RAM made" }
        mapped = true
    }

    /** A descriptor of the RAM the VM runs on, the caller's to close, for another process to [adopt]; null unless [mapped]. */
    @Synchronized
    fun share(): ParcelFileDescriptor? = if (mapped) fd?.dup() else null

    /**
     * Maps the [bytes] of guest RAM at [spec]'s base that another process made
     * and runs the VM on, from its [share], replacing any mapped before. Takes
     * [memory] over, or throws with it closed and nothing mapped.
     */
    @Synchronized
    fun adopt(memory: ParcelFileDescriptor, spec: GuestRamSpec, bytes: Long) {
        release()
        try {
            val err = GuestRamNative.adopt(memory.fd, spec.base, bytes)
            check(err == 0) { "another process's guest RAM: errno ${-err}" }
        } catch (e: Throwable) {
            memory.close()
            throw e
        }
        fd = memory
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

    /**
     * Copies the first [len] bytes of the guest pages [src] lists (a PAGES
     * commit's data, gui-protocol.md) into [dst]. Returns 0, or a negative
     * error for a list that doesn't cover exactly [len] bytes of guest RAM,
     * or with none mapped. Safe against a concurrent [release].
     */
    fun gather(src: ByteArray, dst: ByteArray, len: Int): Int = GuestRamNative.gather(src, dst, len)
}

// Apart from GuestRam so that reading [GuestRam.mapped] loads no library (JVM tests).
private object GuestRamNative {
    init {
        System.loadLibrary("pocketnix_core")
    }

    /**
     * Makes shared memory of [size] bytes standing for guest-physical
     * [base, base + size) and maps it for the gather, replacing any mapped
     * before. Returns its fd, or minus errno.
     */
    @JvmStatic external fun create(base: Long, size: Long, memfd: Boolean): Int

    /**
     * Maps the first [size] bytes of the shared memory [fd] as [create] does
     * its own, replacing any mapped before. Returns 0, or minus errno.
     */
    @JvmStatic external fun adopt(fd: Int, base: Long, size: Long): Int

    /** Unmaps guest RAM once no [gather] reads it. */
    @JvmStatic external fun release()

    @JvmStatic external fun gather(src: ByteArray, dst: ByteArray, len: Int): Int
}
