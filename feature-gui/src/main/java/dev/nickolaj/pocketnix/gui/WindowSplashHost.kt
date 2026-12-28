package dev.nickolaj.pocketnix.gui

import android.app.ActivityManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.util.Log
import dev.nickolaj.pocketnix.core.AppForeground
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.core.mainActivityIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages the shortcut-launch splash state machine for [GuiWindowActivity], keeping the activity itself focused
 * on hosting popped-out guest windows.
 */
internal class WindowSplashHost(
    private val activity: GuiWindowActivity,
    private val target: GuiWindowActivity.AppTarget,
    private val featureProvider: () -> GuiFeature,
    private val scope: CoroutineScope,
    private val handler: Handler,
    private val isBound: () -> Boolean,
    private val isStarted: () -> Boolean,
    private val iconBitmap: (AppEntry) -> Bitmap?,
    private val onWindowReady: (Int) -> Unit
) {
    private val feature: GuiFeature get() = featureProvider()
    private val gui: GuiSession get() = feature.session
    private var launch: Launch? = null
    private var watch: Job? = null
    private var splash: SplashView? = null
    private var stale: Runnable? = null
    private var atStart: (() -> Unit)? = null

    fun create(saved: Bundle?, intentFlags: Int) {
        val savedWindow = saved?.getInt(KEY_WINDOW) ?: 0
        val savedLaunch = saved?.getString(KEY_LAUNCH)?.let { gui.launches[it] }
        showSplash()
        when {
            savedWindow != 0 && gui.bindLaunched(activity, savedWindow) -> {
                clearSplash()
                onWindowReady(savedWindow)
            }

            savedLaunch != null -> onceStarted { follow(savedLaunch) }

            // A card whose VM (and so its window or launch) died with the app: Recents restoring it, or a tap
            // on its pin reusing it, which follows as a new intent.
            saved != null || intentFlags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0 -> {
                Log.i(TAG, "a stale launch card for ${target.app}; removing it")
                stale = Runnable { activity.finishAndRemoveTask() }.also { handler.post(it) }
            }

            else -> onceStarted(::startLaunch)
        }
    }

    fun onStart() {
        atStart?.let {
            atStart = null
            guard("splash: start", it)
        }
    }

    fun onNewIntent() {
        guard("splash: new intent") {
            if (isBound()) return@guard
            val pending = stale
            if (pending != null) {
                handler.removeCallbacks(pending)
                stale = null
                onceStarted(::startLaunch)
            } else if (launch?.state?.value is LaunchState.Failed) {
                onceStarted(::startLaunch)
            }
        }
    }

    fun onSaveInstanceState(outState: Bundle) {
        launch?.let { outState.putString(KEY_LAUNCH, it.id) }
    }

    fun clearSplash() {
        splash = null
        watch?.cancel()
        launch?.let {
            gui.disown(it.id, activity)
            gui.launches.forget(it.id)
        }
        launch = null
    }

    fun onDestroy(isFinishing: Boolean) {
        watch?.cancel()
        launch?.let {
            if (isFinishing) {
                gui.launches.cancel(it.id)
                gui.launches.forget(it.id)
            }
            gui.disown(it.id, activity)
        }
    }

    private fun onceStarted(block: () -> Unit) {
        if (isStarted()) block() else atStart = block
    }

    private fun showSplash() {
        val app = gui.catalog.app(target.app)
        val label = app?.label ?: target.app
        val icon = app?.let(iconBitmap)
        val v = SplashView(activity, onCancel = ::cancelLaunch, onOpenApp = ::openPocketnix, onRetry = ::startLaunch, onClose = activity::finishAndRemoveTask)
        v.app(label, icon)
        splash = v
        activity.setContentView(v)
        activity.title = label
        @Suppress("DEPRECATION")
        activity.setTaskDescription(ActivityManager.TaskDescription(label, icon))
    }

    private fun startLaunch() {
        watch?.cancel()
        launch?.let {
            gui.launches.cancel(it.id)
            gui.disown(it.id, activity)
            gui.launches.forget(it.id)
        }
        val active = activity.featureHost.guest.value
        when (val g = GuiWindowActivity.launchGuest(target.guest, active, activity.guestLifecycle.guests.value)) {
            LaunchGuest.Active -> {}

            LaunchGuest.Gone -> {
                splash?.show(SplashStatus("This app's machine was removed from pocketnix.", failed = true, needsApp = true))
                return
            }

            is LaunchGuest.Other -> {
                switchAndLaunch(g.to)
                return
            }
        }
        when (val o = gui.openApp(target.app, target.action, newWindow = target.newWindow)) {
            is AppOpening.Raised -> activity.finishAndRemoveTask()
            is AppOpening.Missing -> splash?.show(cantStart(active))
            is AppOpening.Launched -> follow(o.launch)
        }
    }

    /** Switches focus to [to] without closing other hosts' sessions, then retries the launch. */
    private fun switchAndLaunch(to: GuestRecord) {
        activity.guestLifecycle.switchBlocked()?.let { why ->
            splash?.show(SplashStatus(why, failed = true, needsApp = true))
            return
        }
        splash?.show(SplashStatus("Switching to ${to.name}…"))
        scope.launch {
            if (activity.guestLifecycle.activateAndWait(to.id, activity.featureHost.guest)) {
                startLaunch()
            } else {
                splash?.show(SplashStatus(activity.guestLifecycle.switchBlocked() ?: "${to.name} can't be switched to.", failed = true, canRetry = true, needsApp = true))
            }
        }
    }

    private fun follow(l: Launch) {
        launch = l
        gui.own(l.id, activity)
        val name = gui.catalog.app(l.app)?.label ?: l.app
        watch?.cancel()
        watch = scope.launch {
            val vmFlows = combine(activity.guestLifecycle.status, activity.featureHost.control.config, feature.managedGuest.desktopApps, gui.ready) { guest, cfg, choice, ready ->
                val managed = if (cfg == null) choice != null else cfg.managedFlake != null
                val status = { ls: LaunchState -> splashStatus(name, gui.guest().name, guest, desktopApps(cfg, choice), ready, ls, guiOption(guest.boots, managed)) }
                status
            }
            launch { desktopInstead(feature.backends.active.first { it.launcher == null }) }
            combine(vmFlows, l.state) { status, ls -> status(ls) to ls }.collect { (status, ls) ->
                when (ls) {
                    is LaunchState.Opened -> {
                        awaitRaisable(ls.window)
                        bindTo(ls.window, opened = true)
                    }

                    is LaunchState.Activated -> {
                        awaitRaisable(ls.window)
                        bindTo(ls.window, opened = false)
                    }

                    else -> splash?.show(status)
                }
            }
        }
    }

    private suspend fun awaitRaisable(window: Int) {
        withContext(Dispatchers.Main) { gui.awaitRaisable(window, AppForeground.process.visible) }
    }

    private fun desktopInstead(desktop: GuiBackend) {
        desktop.open()
        activity.startActivity(activity.mainActivityIntent().addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        cancelLaunch()
    }

    private fun bindTo(window: Int, opened: Boolean) {
        if (isBound()) return
        if (gui.bindLaunched(activity, window)) {
            clearSplash()
            onWindowReady(window)
        } else {
            gui.raiseLaunched(window, opened, watching = isStarted())
            activity.finishAndRemoveTask()
        }
    }

    /** Leaves the launch for pocketnix, whose launcher says what's wrong with the host and has the buttons for it. */
    private fun openPocketnix() {
        activity.startActivity(activity.mainActivityIntent().addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT).putExtra(EXTRA_LAUNCHER, true))
        cancelLaunch()
    }

    private fun cancelLaunch() {
        launch?.let { gui.launches.cancel(it.id) }
        activity.finishAndRemoveTask()
    }

    private companion object {
        const val TAG = "WindowSplashHost"
        const val KEY_WINDOW = "window"
        const val KEY_LAUNCH = "launch"
    }
}
