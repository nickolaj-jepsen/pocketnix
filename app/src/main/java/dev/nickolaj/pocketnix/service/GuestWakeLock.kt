package dev.nickolaj.pocketnix.service

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager

/** Keeps the phone awake for the guest, from whichever service keeps that. */
internal class GuestWakeLock(private val context: Context) {
    private var lock: PowerManager.WakeLock? = null

    // Held for the life of a guest logind inhibitor or job, released via hold(false).
    @SuppressLint("Wakelock", "WakelockTimeout")
    fun hold(held: Boolean) {
        if (!held) {
            lock?.let { if (it.isHeld) it.release() }
            return
        }
        val lock = lock ?: context.getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG)?.also {
            it.setReferenceCounted(false)
            lock = it
        }
        lock?.acquire()
    }

    private companion object {
        /** `wakeLockTag` in go/cmd/pocketnix/doctor_smoke.go holds the same value. */
        const val TAG = "pocketnix:guest"
    }
}
