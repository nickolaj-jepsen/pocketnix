package dev.nickolaj.pocketnix.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * What the app's foreground services are: one that keeps the process while something outlives the screen, tells
 * of it on a notification, and ends itself when it's done. A service's other rules are the contract here.
 *
 * - Android kills an app whose foreground-service start doesn't reach `startForeground`, so every [onStartCommand] does,
 *   also for a service already running, and with what's true now.
 * - The service ends only by [finish], which uses the start id of the most recent start, as a newer start may be on its way.
 * - `START_NOT_STICKY`, and a service that binds says so in its own doc; a throw here would cost the process, and with it any
 *   VM it holds.
 */
abstract class ForegroundKeeper : Service() {
    /** The scope of what [observe] runs, which ends with the service. */
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lastStartId = 0
    private var observing = false

    /** The notification's id. */
    protected abstract val notificationId: Int

    /** The foreground type, which the manifest declares. */
    protected abstract val foregroundType: Int

    /** The notification for what's true now. */
    protected abstract fun notification(): Notification

    /** Every start reaches here, once in the foreground. */
    protected open fun onStarted() = Unit

    /** Starts following what the service reports on, once. */
    protected abstract fun observe()

    override fun onCreate() {
        super.onCreate()
        // Before any startForeground, which would be a crash without its channel. All services' channel, as any can come first.
        guard("the channel") {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(NotificationChannel(VM_CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW))
        }
    }

    final override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        guard("startForeground") { startForeground(notificationId, notification(), foregroundType) }
        guard("onStarted") { onStarted() }
        if (!observing) {
            observing = true
            guard("observe") { observe() }
        }
        return START_NOT_STICKY
    }

    /** Shows what's true now in place of what's up. */
    protected fun refresh() {
        guard("notify") { getSystemService(NotificationManager::class.java)?.notify(notificationId, notification()) }
    }

    /**
     * Ends the service, unless a newer start is on its way; the notification goes only if the service really stopped.
     *
     * @return whether it stopped
     */
    protected fun finish(): Boolean {
        val stopped = stopSelfResult(lastStartId)
        if (stopped) guard("stopForeground") { stopForeground(STOP_FOREGROUND_REMOVE) }
        return stopped
    }

    /** Follows [flow] for as long as the service lasts, with what [each] throws logged. */
    protected fun <T> follow(flow: Flow<T>, each: suspend (T) -> Unit) {
        scope.launch {
            flow.collect {
                try {
                    each(it)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(javaClass.simpleName, "following a state", e)
                }
            }
        }
    }

    /** A foreground type's time limit (`dataSync`, from 15): not stopping now is a crash, which would cost the process. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(javaClass.simpleName, "the foreground service's time is up")
        guard("stopForeground") { stopForeground(STOP_FOREGROUND_REMOVE) }
        guard("stopSelf") { stopSelf() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        /** The [foregroundType] of a service that keeps a VM: Android 14 and up throw without it. */
        const val SPECIAL_USE = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE

        /** The [foregroundType] of one that downloads and unpacks. */
        const val DATA_SYNC = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    }
}
