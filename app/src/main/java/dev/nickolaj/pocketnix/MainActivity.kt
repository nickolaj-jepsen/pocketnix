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
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.lifecycleScope
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.gui.EXTRA_WINDOW
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.terminal.TabAlerts
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.MainScreen
import dev.nickolaj.pocketnix.ui.TerminalChromeTheme
import dev.nickolaj.pocketnix.ui.isDarkBackground
import dev.nickolaj.pocketnix.ui.shell.ShellRoot
import dev.nickolaj.pocketnix.ui.shell.isFresh
import dev.nickolaj.pocketnix.ui.shell.windowLink
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: Vm get() = (applicationContext as PocketnixApp).vm
    private val terminal: TerminalFeature get() = requireFeature()

    /** The screen with [KnobRegistry.shell] on; null with it off, when it's [MainScreen]. */
    private var shell: ShellRoot? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val inShell = vm.settings[KnobRegistry.shell]
        lifecycleScope.launch {
            vm.settings.flow(KnobRegistry.shell).first { it != inShell }
            guard("changing the main screen") {
                // The new activity gets the same intent, whose notification was answered by this one.
                intent.removeExtra(TabAlerts.EXTRA_TAB)
                intent.removeExtra(GuestNotificationReceiver.EXTRA_ID)
                recreate()
            }
        }
        // Through the feature: making it applies the saved terminal colours.
        systemBars(dark = if (inShell) resources.configuration.isNightModeActive else isDarkBackground(terminal.background))
        // The shell's strip remembers where it was: only a new intent may move it.
        if (!inShell || isFresh(savedInstanceState != null, intent.flags)) openTab(intent)
        guestNotificationOpened(intent)
        // Tab notifications; `pocketnix provision` grants it, this asks otherwise. Asked once.
        if (savedInstanceState == null && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        if (inShell) return guard("shell: create") { showShell(savedInstanceState) }
        setContent {
            val themeRevision by terminal.themeRevision.collectAsState()
            // The colours aren't snapshot state: the revision says when they changed.
            val background = remember(themeRevision) { terminal.background }
            val foreground = remember(themeRevision) { terminal.foreground }
            val dark = isDarkBackground(background)
            LaunchedEffect(dark) { systemBars(dark) }
            TerminalChromeTheme(background, foreground) {
                MainScreen(vm)
            }
        }
    }

    private fun showShell(saved: Bundle?) {
        // A page is a text editor to Android, which would open the keyboard with the app.
        val adjust = window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE.inv()
        window.setSoftInputMode(adjust or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        val root = ShellRoot(this, vm)
        shell = root
        setContentView(root)
        if (isFresh(saved != null, intent.flags)) openWindow(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openTab(intent)
        openWindow(intent)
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
        // Android's question about the battery only pauses this, and its settings may have been the way back here.
        vm.jobs.repair()
        if (shell != null) guard("shell: readiness") { vm.readiness.check() }
    }

    override fun onStop() {
        guard("shell: stop") { shell?.stop() }
        terminal.tabs.screenStopped()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) guard("shell: trim") { shell?.trim() }
    }

    override fun onDestroy() {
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

    /** A tapped guest notification without a default action is gone, which its program may wait for. */
    private fun guestNotificationOpened(intent: Intent?) {
        if (intent == null || !GuestNotifications.isNotificationTap(intent.component?.className, intent.flags)) return
        val guest = intent.getStringExtra(GuestNotificationReceiver.EXTRA_GUEST) ?: return
        val id = intent.getLongExtra(GuestNotificationReceiver.EXTRA_ID, 0L)
        if (id != 0L) requireFeature<NotifyFeature>().answer(guest, id, null)
    }
}
