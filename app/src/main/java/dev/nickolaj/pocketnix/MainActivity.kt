package dev.nickolaj.pocketnix

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color.TRANSPARENT
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.files.ClipboardFeature
import dev.nickolaj.pocketnix.notify.NotifyFeature
import dev.nickolaj.pocketnix.terminal.TabAlerts
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.ui.MainScreen
import dev.nickolaj.pocketnix.ui.TerminalChromeTheme
import dev.nickolaj.pocketnix.ui.isDarkBackground

class MainActivity : ComponentActivity() {
    private val vm: Vm get() = (applicationContext as PocketnixApp).vm
    private val terminal: TerminalFeature get() = requireFeature()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Through the feature: making it applies the saved terminal colours.
        systemBars(dark = isDarkBackground(terminal.background))
        openTab(intent)
        guestNotificationOpened(intent)
        // Tab notifications; `pocketnix provision` grants it, this asks otherwise. Asked once.
        if (savedInstanceState == null && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openTab(intent)
        guestNotificationOpened(intent)
    }

    override fun onStart() {
        super.onStart()
        terminal.tabs.screenStarted()
        // A VM started from the background (adb, a locked phone) may run without its service.
        if (vm.serviceRefused.value) vm.startService()
        // Back to a remote that dropped: no reason to wait out the backoff.
        vm.control.retryNow()
    }

    override fun onStop() {
        terminal.tabs.screenStopped()
        super.onStop()
    }

    // Android lets an app read the clipboard only while it has focus, and tells the user it looked.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val clipboard = requireFeature<ClipboardFeature>()
        // A machine that doesn't take the phone's clipboard isn't worth that notice.
        if (!clipboard.wantsClipboard()) return
        clipboard.clipboardSeen(getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 })
    }

    /** Edge to edge, with bar icons that read on a [dark] or light terminal background. */
    private fun systemBars(dark: Boolean) {
        val style = if (dark) SystemBarStyle.dark(TRANSPARENT) else SystemBarStyle.light(TRANSPARENT, TRANSPARENT)
        enableEdgeToEdge(style, style)
    }

    /** A tab notification opens its tab. */
    private fun openTab(intent: Intent?) {
        val id = intent?.getIntExtra(TabAlerts.EXTRA_TAB, -1) ?: -1
        if (id >= 0) terminal.tabs.select(id)
    }

    /** A tapped guest notification without a default action is gone, which its program may wait for. */
    private fun guestNotificationOpened(intent: Intent?) {
        if (intent == null || !GuestNotifications.isNotificationTap(intent.component?.className, intent.flags)) return
        val guest = intent.getStringExtra(GuestNotificationReceiver.EXTRA_GUEST) ?: return
        val id = intent.getLongExtra(GuestNotificationReceiver.EXTRA_ID, 0L)
        if (id != 0L) requireFeature<NotifyFeature>().answer(guest, id, null)
    }
}
