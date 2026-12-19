package dev.nickolaj.pocketnix.service

import android.app.Notification
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.Watches
import dev.nickolaj.pocketnix.agent.WakeHolder
import dev.nickolaj.pocketnix.core.ForegroundKeeper
import dev.nickolaj.pocketnix.core.guard

/**
 * Keeps the app's main process while a guest that lives in it is up: a VM on the phone, unless it has a process of its own
 * ([VmHostService]), and the tabs of a guest elsewhere. It also keeps the connections to the machines the user wants watched
 * ([Watches]), with or without a guest up, and a job the app runs by itself, from before the VM starts for it until that's
 * down ([dev.nickolaj.pocketnix.JobRunner]). It ends only on `vm.notice` saying off, which `VmEngine.start`'s
 * synchronous Starting is there to keep from happening too early.
 */
class VmService : ForegroundKeeper() {
    private val vm: Vm get() = (application as PocketnixApp).vm

    private val wakeLock = GuestWakeLock(this)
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
        return keeperNotification(text, notice.stopLabel.takeIf { notice.stoppable })
    }

    override fun observe() {
        follow(vm.notice) { notice ->
            if (notice.off) finish() else refresh()
        }
        follow(vm.wakeHoldersHere) { now ->
            holders = now
            wakeLock.hold(now != null)
            if (!vm.notice.value.off) refresh()
        }
    }

    override fun onDestroy() {
        guard("release the wake lock") { wakeLock.hold(false) }
        super.onDestroy()
    }

    private companion object {
        const val NOTIFICATION_ID = 1
    }
}
