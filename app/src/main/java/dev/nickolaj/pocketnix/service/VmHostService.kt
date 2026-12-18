package dev.nickolaj.pocketnix.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.core.ForegroundKeeper
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.engine.disk.DiskLock
import dev.nickolaj.pocketnix.vmproc.VmHost
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Keeps the local VM, in the process of its own, while that's up. The app's main process starts it, and binds to it for the
 * [VmHost]; it keeps main in turn, through [MainKeepService]. Once it has nothing left to keep ([VmHost.done]) the process
 * ends, and what it held with it.
 *
 * A crash of this process's main thread is the VM's power-off, so nothing here throws, blocks or waits on main. Nor may
 * anything in this process use a content provider of main's: a reference to one would end this process with that one.
 */
class VmHostService : ForegroundKeeper() {
    private val host: VmHost get() = (application as PocketnixApp).vmHost
    private val wakeLock = GuestWakeLock(this)

    override val notificationId = NOTIFICATION_ID
    override val foregroundType = SPECIAL_USE

    /** There is a notification to refresh, which there isn't for a service that's only bound to. */
    private var inForeground = false

    /** The guest's, as the app last named it. */
    private var guestName: String? = null

    // What [VmHost.done] goes by.
    private var hadVm = false
    private var abandoned = false
    private var downSince = SystemClock.elapsedRealtime()
    private var ending: Job? = null

    private var keepsMain = false
    private val mainProcess = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) = Unit

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.i(TAG, "the app's process ended; Android starts it again")
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Not in [observe]: a service that Android refused the foreground is only bound to, and has a VM to keep all the same.
        guard("following the VM") {
            follow(host.state) { state -> guard("the VM's state") { vmIs(state.up()) } }
            follow(host.wake) { why ->
                guard("the wake lock") { wakeLock.hold(why != null) }
                show()
            }
            follow(host.notice) { notice ->
                notice?.let { guestName = it.name }
                show()
            }
        }
    }

    override fun onStarted() {
        inForeground = true
        if (host.state.value.up()) return
        // For a VM that's on its way: the one before it is no reason to end.
        hadVm = false
        abandoned = false
        downSince = SystemClock.elapsedRealtime()
    }

    // [onCreate] has it all.
    override fun observe() = Unit

    override fun notification(): Notification {
        val notice = host.notice.value
        return keeperNotification(hostText(notice, guestName, host.wake.value), STOP.takeIf { notice?.stoppable == true })
    }

    private fun show() {
        if (inForeground) refresh()
    }

    private fun vmIs(up: Boolean) {
        keepMain(up)
        if (up) {
            hadVm = true
        } else {
            downSince = SystemClock.elapsedRealtime()
            endWhenDone()
        }
    }

    private fun keepMain(keep: Boolean) {
        if (keep == keepsMain) return
        keepsMain = keep
        guard("keeping the app's process") {
            if (!keep) {
                unbindService(mainProcess)
            } else if (!bindService(Intent(this, MainKeepService::class.java), mainProcess, Context.BIND_AUTO_CREATE)) {
                Log.w(TAG, "Android refused to keep the app's process")
            }
        }
    }

    /** Asks [VmHost.done] until it says so or a VM is up. */
    private fun endWhenDone() {
        ending?.cancel()
        ending = scope.launch {
            while (!host.state.value.up()) {
                val held = withContext(Dispatchers.IO) { diskHeld(this@VmHostService) }
                val downMs = SystemClock.elapsedRealtime() - downSince
                // In one turn of the main thread: a start that this process has been told of was weighed, and one that it
                // hasn't is the next process's.
                if (VmHost.done(host.state.value.up(), held, hadVm, abandoned, downMs) && host.retire()) {
                    keepMain(false)
                    finish()
                    endProcess()
                }
                delay(CHECK_MS)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        abandoned = false
        return guard("the VM's interface", null) { host }
    }

    override fun onRebind(intent: Intent?) {
        abandoned = false
    }

    override fun onUnbind(intent: Intent?): Boolean {
        abandoned = true
        // Android tells of the next client only if asked to.
        return true
    }

    override fun onDestroy() {
        keepMain(false)
        guard("release the wake lock") { wakeLock.hold(false) }
        super.onDestroy()
        guard("the end of the service") { leave(applicationContext, host) }
    }

    private companion object {
        const val TAG = "VmHostService"
        const val NOTIFICATION_ID = 3
        const val STOP = "Stop"

        /** How often a process without a VM looks whether it's done. */
        const val CHECK_MS = 250L

        /** The disk is claimed by this process, or that can't be told. */
        fun diskHeld(context: Context): Boolean = guard("the disk's claim", true) { DiskLock.heldHere(context) }

        fun endProcess() {
            Log.i(TAG, "nothing left to keep; the VM's process ends")
            Process.killProcess(Process.myPid())
        }

        /** The service is gone, with or without [endWhenDone]'s word. One that Android never let into the foreground goes with its last client. */
        fun leave(context: Context, host: VmHost) {
            if (host.state.value.up()) {
                Log.w(TAG, "the VM runs on with nothing to keep it: Android may end it at any time")
                return
            }
            thread(name = "vm-host-end", isDaemon = true) {
                val until = SystemClock.elapsedRealtime() + VmHost.CLAIM_GRACE_MS
                while (diskHeld(context) && SystemClock.elapsedRealtime() < until) Thread.sleep(CHECK_MS)
                if (host.retire()) endProcess()
            }
        }
    }
}
