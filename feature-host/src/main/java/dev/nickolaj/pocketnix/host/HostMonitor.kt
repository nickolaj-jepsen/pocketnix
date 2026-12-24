package dev.nickolaj.pocketnix.host

import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import dev.nickolaj.pocketnix.agent.HostState
import dev.nickolaj.pocketnix.core.guard
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The phone's timezone, theme, network and power, for the guest (docs/configuration.md,
 * Phone state). Only state changes count: no battery level, which would
 * wake the guest every percent. Callbacks run on the main thread, where an
 * exception would take the VM down with the app, so each one catches.
 */
class HostMonitor(private val context: Context) : HostStateSource {
    private val _state = MutableStateFlow<HostState?>(null)

    override val state: StateFlow<HostState?> = _state.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private var started = false

    // A statfs reads the disk: off the main thread.
    private var storageReader: ScheduledExecutorService? = null

    private var timeZone = TimeZone.getDefault().id
    private var online = false
    private var metered = false
    private var charging = false
    private var batteryLow = false
    private var powerSave = false
    private var storageAvailable: Long? = null
    private var dark = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = guard(WHAT) {
            when (intent.action) {
                // The extra: the process's default zone may not have caught up yet.
                Intent.ACTION_TIMEZONE_CHANGED -> timeZone = intent.getStringExtra(Intent.EXTRA_TIMEZONE) ?: TimeZone.getDefault().id

                Intent.ACTION_POWER_CONNECTED -> charging = true

                Intent.ACTION_POWER_DISCONNECTED -> charging = false

                Intent.ACTION_BATTERY_LOW -> batteryLow = true

                Intent.ACTION_BATTERY_OKAY -> batteryLow = false

                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> powerSave = power.isPowerSaveMode
            }
            publish()
        }
    }

    private val configuration = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = guard(WHAT) {
            dark = newConfig.isNightModeActive
            publish()
        }

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(n: Network, caps: NetworkCapabilities) = guard(WHAT) {
            online = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            publish()
        }

        override fun onLost(n: Network) = guard(WHAT) {
            online = false
            publish()
        }
    }

    /** Starts watching; [state] is current from here on. */
    override fun start() = guard(WHAT) {
        if (started) return@guard
        started = true
        timeZone = TimeZone.getDefault().id
        powerSave = power.isPowerSaveMode
        // Sticky: the last battery broadcast, without registering for every level change.
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let {
            charging = it.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            batteryLow = it.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false)
        }
        online = false
        dark = context.resources.configuration.isNightModeActive
        context.registerComponentCallbacks(configuration)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_LOW)
            addAction(Intent.ACTION_BATTERY_OKAY)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        context.registerReceiver(receiver, filter, null, main, Context.RECEIVER_NOT_EXPORTED)
        // Calls back at once with the current default network, if any.
        connectivity.registerDefaultNetworkCallback(network, main)
        storageReader = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay(::readStorage, 0, StorageBalloon.READ_MS, TimeUnit.MILLISECONDS)
        }
        publish()
    }

    /** Reads the phone's free space for [StorageBalloon]. */
    private fun readStorage() {
        // A throw would end the schedule.
        try {
            // Not getAllocatableBytes: it counts other apps' cache, which only an allocateBytes call
            // clears, and the guest's writes into its image make none.
            val free = StatFs(context.filesDir.path).availableBytes
            main.post {
                guard(WHAT) {
                    storageAvailable = StorageBalloon.available(free)
                    publish()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "storage: ${e.message}")
        }
    }

    override fun stop() = guard(WHAT) {
        if (!started) return@guard
        started = false
        runCatching { context.unregisterReceiver(receiver) }
        runCatching { context.unregisterComponentCallbacks(configuration) }
        runCatching { connectivity.unregisterNetworkCallback(network) }
        storageReader?.shutdownNow()
        storageReader = null
        _state.value = null
    }

    private fun publish() {
        if (started) _state.value = HostState(timeZone, online, metered, charging, batteryLow, powerSave, storageAvailable, dark)
    }

    private companion object {
        const val TAG = "HostMonitor"
        const val WHAT = "host state"
    }
}
