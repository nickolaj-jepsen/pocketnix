package dev.nickolaj.pocketnix.gui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.core.mainActivityIntent
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.PocketnixTheme

/**
 * The guest's apps, from the cached list, so it works with the VM off: a
 * tap launches one on a splash (booting the VM if it's off), a long press
 * offers a new window, the entry's actions and a home-screen pin. Its
 * drawer icon is an activity-alias that shows while the guest has GUI on.
 */
class LauncherActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PocketnixTheme {
                Surface(Modifier.fillMaxSize()) {
                    LauncherContent(
                        guestLifecycle.status,
                        featureHost.control.config,
                        requireFeature<GuiFeature>().session,
                        requireFeature<GuiFeature>().managedGuest,
                        ::open,
                        ::pin,
                        ::runInTab,
                        Modifier.fillMaxSize().safeDrawingPadding()
                    )
                }
            }
        }
    }

    /** A fetched program without a window: it runs in a new tab of the main screen. */
    private fun runInTab(command: String) = guard("launcher: run $command") {
        if (!requireFeature<GuiFeature>().runInTab(command)) return@guard
        startActivity(mainActivityIntent().addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
    }

    private fun open(app: AppEntry, action: String, newWindow: Boolean) = guard("launcher: open ${app.id}") {
        startActivity(GuiWindowActivity.appIntent(this, app.id, action, newWindow, featureHost.guest.value.id))
    }

    private fun pin(app: AppEntry) = guard("launcher: pin ${app.id}") {
        when (requireFeature<GuiFeature>().session.shortcuts.pin(app)) {
            AppShortcuts.Pin.ALREADY -> Toast.makeText(this, "${app.label} is already on the home screen", Toast.LENGTH_SHORT).show()
            AppShortcuts.Pin.UNSUPPORTED -> Toast.makeText(this, "This launcher can't add shortcuts", Toast.LENGTH_SHORT).show()
            AppShortcuts.Pin.ASKED -> {}
        }
    }
}
