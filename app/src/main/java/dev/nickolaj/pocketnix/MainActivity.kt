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
import dev.nickolaj.pocketnix.gui.EXTRA_WINDOW
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.terminal.TabAlerts
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.shell.AppShellHost
import dev.nickolaj.pocketnix.ui.shell.ShellRoot
import dev.nickolaj.pocketnix.ui.shell.StripEvent
import dev.nickolaj.pocketnix.ui.shell.isFresh
import dev.nickolaj.pocketnix.ui.shell.windowLink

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
    }

    private fun showShell(saved: Bundle?) {
        // A page is a text editor to Android, which would open the keyboard with the app.
        val adjust = window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE.inv()
        window.setSoftInputMode(adjust or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        val root = ShellRoot(this, AppShellHost.of(this, vm, lifecycleScope))
        shell = root
        vm.features.shell = root
        setContentView(root)
        if (isFresh(saved != null, intent.flags)) openWindow(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openTab(intent)
        openWindow(intent)
        cameForward(intent)
        guestNotificationOpened(intent)
    }

    override fun onStart() {
        super.onStart()
        terminal.tabs.screenStarted()
        guard("shell: start") { shell?.start() }
        // A VM started from the background (adb, a locked phone) may run without its service.
        vm.retryService()
        // Back to a remote that dropped: no reason to wait out the backoff.
        vm.retryNow()
    }

    override fun onResume() {
        super.onResume()
        away = false
        // Android's question about the battery only pauses this, and its settings may have been the way back here.
        vm.jobs.repair()
        guard("shell: readiness") { vm.readiness.check() }
    }

    override fun onStop() {
        away = true
        guard("shell: stop") { shell?.stop() }
        terminal.tabs.screenStopped()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) guard("shell: trim") { shell?.trim() }
    }

    override fun onDestroy() {
        // The next one may be here already.
        if (vm.features.shell === shell) vm.features.shell = null
        guard("shell: destroy") { shell?.dispose() }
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
        requireFeature<ClipboardFeature>().focused { getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 } }
    }

    /** Edge to edge, with bar icons that read on a [dark] or light background. */
    private fun systemBars(dark: Boolean) {
        val style = if (dark) SystemBarStyle.dark(TRANSPARENT) else SystemBarStyle.light(TRANSPARENT, TRANSPARENT)
        enableEdgeToEdge(style, style)
    }

    /** A tab notification opens its tab. */
    private fun openTab(intent: Intent?) {
        val id = intent?.getIntExtra(TabAlerts.EXTRA_TAB, -1) ?: -1
        if (id < 0) return
        terminal.tabs.select(id)
        shell?.closeOverview()
    }

    /** A window's notification goes to it in the shell. Any app can send this too, so it does no more than that. */
    private fun openWindow(intent: Intent) = guard("a window's notification") {
        val s = shell ?: return@guard
        val key = windowLink(intent.getStringExtra(EXTRA_WINDOW), vm.active.guest.value.id)
        intent.removeExtra(EXTRA_WINDOW)
        key?.let(s::goTo)
    }

    /** After the page that [intent] names has the focus. */
    private fun cameForward(intent: Intent) = guard("a notification brings the app forward") {
        if (away && intent.getBooleanExtra(EXTRA_NOTICE, false)) vm.strip.send(StripEvent.Anew)
    }

    /** A tapped guest notification without a default action is gone, which its program may wait for. */
    private fun guestNotificationOpened(intent: Intent?) {
        if (intent == null || !GuestNotifications.isNotificationTap(intent.component?.className, intent.flags)) return
        val guest = intent.getStringExtra(GuestNotificationReceiver.EXTRA_GUEST) ?: return
        val id = intent.getLongExtra(GuestNotificationReceiver.EXTRA_ID, 0L)
        if (id != 0L) requireFeature<NotifyFeature>().answer(guest, id, null)
    }
}
