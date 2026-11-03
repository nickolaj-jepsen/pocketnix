package dev.nickolaj.pocketnix.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import dev.nickolaj.pocketnix.MainActivity
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.agent.WakeHolder
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.R
import dev.nickolaj.pocketnix.core.VM_CHANNEL
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.gui.StopActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps the app process, and so a local VM and the active guest's tabs, alive while any guest is up. */
class VmService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    private var lastStartId = 0
    private var wakeWatch: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Why the phone is kept awake, for the notification; null while it may sleep. */
    private var wakeLine: String? = null
    private var last = VmNotice(notificationText(VmPhase.Starting), stoppable = true, off = false)

    override fun onBind(intent: Intent?): IBinder? = null

    private val vm: Vm get() = (applicationContext as PocketnixApp).vm

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every start must reach startForeground, or the system kills the app.
        startForeground(NOTIFICATION, notification(last), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        lastStartId = startId
        vm.serviceStarted()
        if (watch == null) {
            watch = scope.launch {
                vm.notice.collect { notice ->
                    if (notice.off) {
                        // Only for the latest start: a restart's start may be on its way.
                        if (stopSelfResult(lastStartId)) stopForeground(STOP_FOREGROUND_REMOVE)
                    } else {
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(notice))
                    }
                }
            }
        }
        if (wakeWatch == null) {
            wakeWatch = scope.launch { vm.wakeHolders.collect { holdWake(it) } }
        }
        return START_NOT_STICKY
    }

    /** Holds the wake lock while the guest asks for it (docs/configuration.md, Power), and says so. */
    @SuppressLint("WakelockTimeout") // held exactly as long as the guest's inhibitor; released on every way out
    private fun holdWake(holders: List<WakeHolder>?) {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            // The CLI's wakeLockTag mirrors this tag.
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pocketnix:guest")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        if (holders != null) {
            if (!lock.isHeld) Log.i(TAG, "wake lock for $holders")
            lock.acquire()
        } else if (lock.isHeld) {
            Log.i(TAG, "wake lock released")
            lock.release()
        }
        val line = holders?.let(::wakeText)
        if (line == wakeLine) return
        wakeLine = line
        if (!vm.notice.value.off) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(last))
        }
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun notification(notice: VmNotice): Notification {
        last = notice
        val line = wakeLine?.let { "${notice.text} · $it" } ?: notice.text
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        // An activity, so it can ask first while GUI windows are open.
        val stop = PendingIntent.getActivity(this, 1, StopActivity.intent(this), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(line)
            .setStyle(Notification.BigTextStyle().bigText(line))
            .setContentIntent(open)
            .setOngoing(true)
            .apply { if (notice.stoppable) addAction(Notification.Action.Builder(null, notice.stopLabel, stop).build()) }
            .build()
    }

    companion object {
        private const val CHANNEL = VM_CHANNEL
        private const val NOTIFICATION = 1
        private const val TAG = "VmService"
    }
}

/**
 * What the foreground notification tells of the guests. The active one's [text]
 * names it, and [stoppable] is whether Stop has anything of it to end; [off] is
 * when the service has nothing to keep alive, which a local VM behind another
 * guest prevents, as it dies with the process.
 */
data class VmNotice(val text: String, val stoppable: Boolean, val off: Boolean, val stopLabel: String = "Stop")

/** [VmNotice] for active [guest] in [phase], with the local VM, named [localName], in [local]. */
internal fun vmNotice(guest: GuestRecord, phase: VmPhase, local: VmState, localName: String): VmNotice {
    val behind = guest !is GuestRecord.Local && (local == VmState.Running || local == VmState.Starting)
    val text = "${guest.name} · ${notificationText(phase, guest is GuestRecord.Local)}" + if (behind) " · $localName keeps running" else ""
    return VmNotice(text, stoppable = !phase.off, off = phase.off && !behind, stopLabel = if (guest is GuestRecord.Local) "Stop" else "Disconnect")
}

/** The foreground notification's line for [phase], of a guest the phone [boots] or only connects to. */
internal fun notificationText(phase: VmPhase, boots: Boolean = true): String = when (phase) {
    VmPhase.Stopped -> "Stopped"
    is VmPhase.Failed -> "Failed: ${phase.message}"
    VmPhase.Starting -> if (boots) "Starting" else "Connecting"
    VmPhase.Booting -> if (boots) "Booting" else "Waiting for the agent"
    VmPhase.AgentLate -> if (boots) "Booting, no agent yet: the console tab shows the boot" else "Can't reach the agent there"
    is VmPhase.Running -> phase.host?.let { "Running · $it" } ?: "Running"
    is VmPhase.Refused -> "The agent refused pocketnix: ${phase.reason}"
    VmPhase.Stopping -> "Stopping"
}
