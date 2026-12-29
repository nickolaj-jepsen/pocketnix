package dev.nickolaj.pocketnix

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color.TRANSPARENT
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import dev.nickolaj.pocketnix.core.EXTRA_NOTICE
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.gui.EXTRA_LAUNCHER
import dev.nickolaj.pocketnix.gui.EXTRA_WINDOW
import dev.nickolaj.pocketnix.gui.EXTRA_WINDOW_GUEST
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.terminal.TabAlerts
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.notifies
import dev.nickolaj.pocketnix.ui.shell.AppShellHost
import dev.nickolaj.pocketnix.ui.shell.By
import dev.nickolaj.pocketnix.ui.shell.ShellRoot
import dev.nickolaj.pocketnix.ui.shell.StripEvent
import dev.nickolaj.pocketnix.ui.shell.Target
import dev.nickolaj.pocketnix.ui.shell.isFresh
import dev.nickolaj.pocketnix.ui.shell.windowLink
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: Vm get() = (applicationContext as PocketnixApp).vm
    private val terminal: TerminalFeature get() = requireFeature()

    /** The screen; null if it couldn't be made, which mustn't take the process and its VM down. */
    private var shell: ShellRoot? = null

    /** Out of sight since it was last in front. */
    private var away = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        systemBars(dark = resources.configuration.isNightModeActive)
        // The strip remembers where it was: only a new intent may move it.
        if (isFresh(savedInstanceState != null, intent.flags)) openTab(intent)
        guestNotificationOpened(intent)
        // Tab notifications; `pocketnix provision` grants it, this asks otherwise. Asked once.
        if (savedInstanceState == null && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        guard("shell: create") { showShell(savedInstanceState) }
        if (isFresh(savedInstanceState != null, intent.flags)) cameForward(intent)
        // Switching hosts while the app already has window focus won't re-fire onWindowFocusChanged.
        lifecycleScope.launch {
            vm.currentSession.drop(1).collect {
                if (hasWindowFocus()) guard("clipboard: focus switch") { syncClipboard() }
            }
        }
    }

    private fun showShell(saved: Bundle?) {
        // A page is a text editor to Android, which would open the keyboard with the app.
        val adjust = window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE.inv()
        window.setSoftInputMode(adjust or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        val root = vm.newShell { ShellRoot(this, AppShellHost.of(this, vm, lifecycleScope)) }
        shell = root
        setContentView(root)
        if (isFresh(saved != null, intent.flags)) {
            openWindow(intent)
            openVmSettings(intent)
            openLauncher(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openTab(intent)
        openWindow(intent)
        openVmSettings(intent)
        openLauncher(intent)
        guestNotificationOpened(intent)
        cameForward(intent)
    }

    override fun onStart() {
        super.onStart()
        vm.screenStarted()
        guard("shell: start") { shell?.start() }
        // Back to a remote that dropped: no reason to wait out the backoff.
        vm.retryNow()
    }

    override fun onResume() {
        super.onResume()
        away = false
        // A VM started from the background (adb, a locked phone) may run without its service.
        vm.retryService(notifies(this))
        vm.guestNotifications.lookAgain()
        vm.offerNotices.lookAgain()
        // Android's question about the battery only pauses this, and its settings may have been the way back here.
        vm.jobs.repair()
        guard("shell: readiness") { vm.readiness.check() }
    }

    override fun onStop() {
        away = true
        guard("shell: stop") { shell?.stop() }
        vm.screenStopped()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) guard("shell: trim") { shell?.trim() }
    }

    override fun onDestroy() {
        guard("shell: destroy") { shell?.let(vm::endShell) }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val s = shell ?: return
        guard("shell: configuration") {
            systemBars(newConfig.isNightModeActive)
            s.configurationChanged()
        }
    }

    @SuppressLint("RestrictedApi") // Activity's dispatchKeyEvent is public; lint sees ComponentActivity's @RestrictTo override
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = guard("shell: key", false) { shell?.key(event) == true } || super.dispatchKeyEvent(event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        syncClipboard()
    }

    private fun syncClipboard() {
        requireFeature<ClipboardFeature>().focused { getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 } }
    }

    /** Edge to edge, with bar icons that read on a [dark] or light background. */
    private fun systemBars(dark: Boolean) {
        val style = if (dark) SystemBarStyle.dark(TRANSPARENT) else SystemBarStyle.light(TRANSPARENT, TRANSPARENT)
        enableEdgeToEdge(style, style)
    }

    /** A tab notification opens its tab, switching to its host first when it came from a background host. */
    private fun openTab(intent: Intent?) {
        if (intent == null) return
        val id = intent.getIntExtra(TabAlerts.EXTRA_TAB, -1)
        if (id < 0) return
        val guest = intent.getStringExtra(TabAlerts.EXTRA_TAB_GUEST)
        if (!guest.isNullOrEmpty() && guest != vm.active.guest.value.id) {
            if (!guard("tab notification: switch guest", false) { vm.appUi.switchTo(guest) }) return
        }
        terminal.tabs.select(id)
        shell?.closeOverview()
    }

    /** A window's notification goes to it in the shell, switching hosts first when it belongs to another host. Any app can send this too, so it does no more than that. */
    private fun openWindow(intent: Intent) = guard("a window's notification") {
        val s = shell ?: return@guard
        val guest = intent.getStringExtra(EXTRA_WINDOW_GUEST)
        val extra = intent.getStringExtra(EXTRA_WINDOW)
        intent.removeExtra(EXTRA_WINDOW)
        intent.removeExtra(EXTRA_WINDOW_GUEST)
        if (extra == null) return@guard
        if (!guest.isNullOrEmpty() && guest != vm.active.guest.value.id && !vm.appUi.switchTo(guest)) return@guard
        val key = windowLink(extra, vm.active.guest.value.id)
        key?.let(s::goTo)
    }

    /** The notice about the VM's memory goes to that setting. Any app can send this too, so it does no more than that. */
    private fun openVmSettings(intent: Intent) = guard("the VM's settings") {
        if (!intent.getBooleanExtra(EXTRA_VM_SETTINGS, false)) return@guard
        intent.removeExtra(EXTRA_VM_SETTINGS)
        if (vm.appUi.showVmSettings()) LimiterKills.dismiss(this)
    }

    /** The splash of an app that can't open sends the person to the launcher. */
    private fun openLauncher(intent: Intent) = guard("a splash's way to the launcher") {
        val asked = intent.getBooleanExtra(EXTRA_LAUNCHER, false)
        intent.removeExtra(EXTRA_LAUNCHER)
        if (!asked) return@guard
        vm.strip.send(StripEvent.Go(Target.Launcher, By.USER))
        shell?.closeOverview()
    }

    /** After the page that [intent] names has the focus. */
    private fun cameForward(intent: Intent) = guard("a notification brings the app forward") {
        if (away && intent.getBooleanExtra(EXTRA_NOTICE, false)) shell?.cameForward()
    }

    /** A tapped guest notification without a default action is gone, and switches to that host if it isn't focused. */
    private fun guestNotificationOpened(intent: Intent?) {
        if (intent == null || !GuestNotifications.isNotificationTap(intent.component?.className, intent.flags)) return
        val guest = intent.getStringExtra(GuestNotificationReceiver.EXTRA_GUEST) ?: return
        val id = intent.getLongExtra(GuestNotificationReceiver.EXTRA_ID, 0L)
        if (id != 0L) requireFeature<NotifyFeature>().answer(guest, id, null)
        if (guest != vm.active.guest.value.id) guard("notification: switch guest") { vm.appUi.switchTo(guest) }
    }
}
