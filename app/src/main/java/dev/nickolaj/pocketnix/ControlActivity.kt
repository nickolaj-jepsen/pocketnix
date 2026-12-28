package dev.nickolaj.pocketnix

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import dev.nickolaj.pocketnix.agent.Plan
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStore
import dev.nickolaj.pocketnix.core.guestUri
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.gui.GuiWindowActivity
import dev.nickolaj.pocketnix.gui.validAppId
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.managed.Selections
import kotlinx.coroutines.launch

/**
 * Scripted control over adb (`am start -n <pkg>/dev.nickolaj.pocketnix.ControlActivity -a …`).
 * Invisible and without history, so the system never replays its intent: restoring
 * a task relaunches it from its base intent, which would start the VM again.
 */
class ControlActivity : Activity() {
    private val vm: Vm get() = (applicationContext as PocketnixApp).vm

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent?.action) {
            ACTION_START -> {
                val guest = intent.getStringExtra(EXTRA_GUEST)
                if (guest == null) start(intent) else named(guest, vm::startGuest)
                if (intent.getBooleanExtra(EXTRA_OPEN, true)) {
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }

            ACTION_STOP -> {
                val guest = intent.getStringExtra(EXTRA_GUEST)
                if (guest == null) vm.stop() else named(guest, vm::stopGuest)
            }

            // Debug builds: what a pin does, for an app-list entry id.
            ACTION_LAUNCH -> if (BuildConfig.DEBUG) {
                val app = intent.getStringExtra(EXTRA_APP).orEmpty()
                if (validAppId(app)) {
                    startActivity(GuiWindowActivity.appIntent(this, app, intent.getStringExtra(EXTRA_ACTION).orEmpty(), intent.getBooleanExtra(EXTRA_NEW, false), vm.active.guest.value.id))
                }
            }

            // Debug builds: the setup screen's button (`--es user alice --es services ssh,gui`).
            ACTION_SETUP -> if (BuildConfig.DEBUG) {
                // A setup is the local guest's: its disk, and its selections.
                vm.activate(GuestRecord.LOCAL_ID)
                knobs(intent, ACTION_SETUP)
                requireFeature<ManagedFeature>().install(Selections.forNewGuest(intent.getStringExtra(EXTRA_USER).orEmpty(), services(intent))) { vm.start() }
            }

            // Debug builds: what the managed guest's sheets and the launcher do; results show in `pocketnix control dump`.
            ACTION_MANAGED -> if (BuildConfig.DEBUG) managed(intent)

            // Debug builds: the add form and its fingerprint prompt, for `--es host … --es user … [--ei port …] [--ez trust true]`.
            ACTION_ADD_REMOTE -> if (BuildConfig.DEBUG) addRemote(intent)

            // Debug builds: choosing a guest in the hosts sheet.
            ACTION_GUEST -> if (BuildConfig.DEBUG) {
                val id = intent.getStringExtra(EXTRA_GUEST).orEmpty()
                if (!vm.activate(id)) Log.w(TAG, "can't switch to guest '$id': ${vm.switchBlocked() ?: "no such guest"}")
            }

            else -> Log.w(TAG, "unknown action ${intent?.action}")
        }
        finish()
    }

    private fun named(guest: String, act: (String) -> Unit) {
        if (vm.guests.value.any { it.id == guest }) act(guest) else Log.w(TAG, "no guest '$guest'")
    }

    private fun addRemote(intent: Intent) {
        val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        val user = intent.getStringExtra(EXTRA_USER).orEmpty()

        @Suppress("DEPRECATION") // Bundle.get: `--ei` and `--es` both name a port
        val port = portExtra(intent.extras?.get(EXTRA_PORT))
        val added = vm.active.debugAddRemote(host, port, user, intent.getBooleanExtra(EXTRA_TRUST, false))
        if (added == null) Log.w(TAG, "no ssh machine in host='$host' port=$port user='$user'")
    }

    private fun services(intent: Intent): Set<String> = intent.getStringExtra(EXTRA_SERVICES).orEmpty().split(',').filter { it.isNotBlank() }.toSet()

    private fun managed(intent: Intent) {
        val m = requireFeature<ManagedFeature>()
        val allow = intent.getBooleanExtra(EXTRA_ALLOW_BUILDS, false)
        val pkg = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
        val confirm: suspend (Plan) -> Boolean = { allow }
        vm.debugScope.launch {
            val result = when (intent.getStringExtra(EXTRA_OP)) {
                "rebuild" -> {
                    val old = m.store.selections ?: Selections("", emptySet())
                    val user = intent.getStringExtra(EXTRA_USER) ?: old.user
                    val services = if (intent.hasExtra(EXTRA_SERVICES)) services(intent) else old.services
                    m.rebuild(Selections(user, services, intent.getIntExtra(EXTRA_KEEP, old.keepGenerations)), confirm)?.why
                }

                "update" -> m.update(confirm)?.why

                "add" -> m.addPackage(pkg, allow).error

                "remove" -> m.removePackage(pkg).error

                "run" -> m.run(pkg, allow).let { u -> u.error ?: "run ${u.run}" }

                else -> "unknown op"
            }
            Log.i(TAG, "managed ${intent.getStringExtra(EXTRA_OP)} $pkg: ${result ?: "done"}")
        }
    }

    // The guest first: per-guest knobs among the extras are its.
    @Suppress("DEPRECATION") // Bundle.get: anything but a String isn't the extra's
    private fun start(intent: Intent) {
        vm.tcpExtra(intent.extras?.get(EXTRA_TCP))
        knobs(intent, null)
        vm.start()
    }

    /** Stores the extras of the knobs that come with [action] (`--ei memoryMb 1024`), for the active guest where they're per guest. */
    @Suppress("DEPRECATION") // Bundle.get: a knob's parse takes whichever type its extra was sent as
    private fun knobs(intent: Intent, action: String?) {
        val s = vm.settings
        val extras = intent.extras ?: return
        KnobRegistry.applyExtras(vm.knobs, s, s::visible, action) { extras.get(it) }
    }

    companion object {
        private const val TAG = "ControlActivity"

        // The CLI's actionStart, actionStop and actionLaunch mirror these, and its activityClass this class.
        const val ACTION_START = "dev.nickolaj.pocketnix.action.START"
        const val ACTION_STOP = "dev.nickolaj.pocketnix.action.STOP"
        const val ACTION_LAUNCH = "dev.nickolaj.pocketnix.action.DEBUG_LAUNCH"
        const val ACTION_SETUP = "dev.nickolaj.pocketnix.action.DEBUG_SETUP"
        const val ACTION_MANAGED = "dev.nickolaj.pocketnix.action.DEBUG_MANAGED"
        const val ACTION_ADD_REMOTE = "dev.nickolaj.pocketnix.action.DEBUG_ADD_REMOTE"
        const val ACTION_GUEST = "dev.nickolaj.pocketnix.action.DEBUG_GUEST"

        /** START, debug builds: `host:port` activates that TCP agent's guest record, and `""` the local guest ([ActiveGuest.tcpExtra]). */
        const val EXTRA_TCP = "tcp"

        // Knob extras (START's, and SETUP's releaseUrl) are in KnobRegistry.all.
        const val EXTRA_USER = "user"

        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"

        /** ADD_REMOTE: pin the host key a first connection shows, unasked. */
        const val EXTRA_TRUST = "trust"

        /** GUEST: the id of the guest to switch to. START, whose knobs are then left out, and STOP: the one to act on in place of the one in front. */
        const val EXTRA_GUEST = "guest"

        /** [raw], the port extra as sent, or the default without one; a port that's no number stays invalid. */
        internal fun portExtra(raw: Any?): Int = when (raw) {
            null -> GuestStore.SSH_PORT
            is Int -> raw
            else -> raw.toString().toIntOrNull() ?: 0
        }

        /** Comma-separated service ids ([dev.nickolaj.pocketnix.managed.SERVICES]). */
        const val EXTRA_SERVICES = "services"

        /** MANAGED's operation: rebuild, update, add, remove or run. */
        const val EXTRA_OP = "op"
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_KEEP = "keepGenerations"

        /** MANAGED: say yes when an operation would compile on the phone. */
        const val EXTRA_ALLOW_BUILDS = "allowBuilds"
        const val EXTRA_APP = "app"
        const val EXTRA_ACTION = "action"
        const val EXTRA_NEW = "newWindow"

        /** START opens the app afterwards unless false (the Quick Settings tile). */
        const val EXTRA_OPEN = "open"

        /** Starts [guest] and leaves the app where it is. */
        fun startIntent(context: Context, guest: String): Intent = Intent(context, ControlActivity::class.java)
            .setAction(ACTION_START)
            .setData(guestUri(guest))
            .putExtra(EXTRA_GUEST, guest)
            .putExtra(EXTRA_OPEN, false)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
