package dev.nickolaj.pocketnix.service

import android.app.Notification
import android.app.PendingIntent
import android.os.PowerManager
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.agent.WakeHolder
import dev.nickolaj.pocketnix.core.ForegroundKeeper
import dev.nickolaj.pocketnix.core.R
import dev.nickolaj.pocketnix.core.VM_CHANNEL
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.mainActivityIntent
import dev.nickolaj.pocketnix.gui.StopActivity

/**
 * Keeps the process while a guest is up: a VM on the phone and the tabs of the guest in use live in it. It ends only on
 * `vm.notice` saying off, which `VmEngine.start`'s synchronous Starting is there to keep from happening too early.
 */
class VmService : ForegroundKeeper() {
    private val vm: Vm get() = (application as PocketnixApp).vm

    private var wakeLock: PowerManager.WakeLock? = null
    private var holders: List<WakeHolder>? = null

    override val notificationId = NOTIFICATION_ID
    override val foregroundType = SPECIAL_USE

    override fun onStarted() {
        vm.serviceStarted()
        // A start that crossed a stop: `notice` has nothing new to say, and a real start has left off by the time it gets here.
        if (vm.notice.value.off) finish()
    }

    override fun notification(): Notification {
        val notice = vm.notice.value
        val text = holders?.let { "${notice.text}\n${wakeText(it)}" } ?: notice.text
        val builder = Notification.Builder(this, VM_CHANNEL)
            .setSmallIcon(R.drawable.ic_pocketnix)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, mainActivityIntent(), PendingIntent.FLAG_IMMUTABLE))
        if (notice.stoppable) {
            // A stop with GUI windows open needs confirming, which only an activity can.
            val stop = PendingIntent.getActivity(this, 1, StopActivity.intent(this), PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(null, notice.stopLabel, stop).build())
        }
        return builder.build()
    }

    override fun observe() {
        follow(vm.notice) { notice ->
            if (notice.off) finish() else refresh()
        }
        follow(vm.wakeHolders) { now ->
            holders = now
            setWakeLock(now != null)
            if (!vm.notice.value.off) refresh()
        }
    }

    private fun setWakeLock(held: Boolean) {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.also {
            it.setReferenceCounted(false)
            wakeLock = it
        } ?: return
        if (held) {
            lock.acquire()
        } else if (lock.isHeld) {
            lock.release()
        }
    }

    override fun onDestroy() {
        guard("release the wake lock") { setWakeLock(false) }
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATION_ID = 1

        /** `wakeLockTag` in go/cmd/pocketnix/doctor.go holds the same value. */
        const val WAKE_LOCK_TAG = "pocketnix:guest"
    }
}
