package dev.nickolaj.pocketnix.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.nickolaj.pocketnix.core.ForegroundKeeper
import dev.nickolaj.pocketnix.core.R
import dev.nickolaj.pocketnix.core.VM_CHANNEL
import dev.nickolaj.pocketnix.core.mainActivityIntent
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.managed.ManagedFeature

/**
 * Keeps the process through a base image's download and unpack, which take minutes and which Android would end with the
 * process once the app is behind. It says how far that's got, and goes when it ends.
 */
class SetupService : ForegroundKeeper() {
    private val setup get() = requireFeature<ManagedFeature>().setup

    override val notificationId = NOTIFICATION_ID
    override val foregroundType = DATA_SYNC

    // A start that crossed the end: `setup` has nothing new to say.
    override fun onStarted() {
        if (setup.value !is ManagedFeature.Setup.Working) finish()
    }

    override fun notification(): Notification {
        val now = setup.value as? ManagedFeature.Setup.Working
        val builder = Notification.Builder(this, VM_CHANNEL)
            .setSmallIcon(R.drawable.ic_pocketnix)
            .setContentTitle(getString(R.string.app_name))
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, mainActivityIntent(), PendingIntent.FLAG_IMMUTABLE))
        if (now == null) return builder.setContentText("Setting up…").setProgress(0, 0, true).build()
        // Notification progress takes an int, and these are many GiB of bytes.
        val total = (now.total shr MIB_SHIFT).toInt()
        val done = (now.done shr MIB_SHIFT).toInt()
        return builder
            .setContentText(if (now.unpacking) "Unpacking the system image" else "Downloading the system image")
            .setProgress(total, done, total == 0)
            .build()
    }

    override fun observe() = follow(setup) { state ->
        if (state is ManagedFeature.Setup.Working) refresh() else finish()
    }

    companion object {
        private const val NOTIFICATION_ID = 2
        private const val TAG = "SetupService"
        private const val MIB_SHIFT = 20

        /** Starts it for the work about to begin. A refusal from the background is logged, and nothing else fails. */
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, SetupService::class.java)) }
                .onFailure { Log.w(TAG, "foreground service refused: ${it.message}") }
        }
    }
}
