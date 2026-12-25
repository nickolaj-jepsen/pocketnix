package dev.nickolaj.pocketnix.ui.shell

import android.os.Build
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import dev.nickolaj.pocketnix.core.guard

/** Hands Android's Back to [onBack] between [start] and [stop]. Can be started and stopped again. */
class ShellBack(private val activity: ComponentActivity, private val onBack: () -> Unit) {
    private var started = false
    private val callback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = back()
    }

    // By its own field: a new method reference each time couldn't be unregistered.
    private val overlay = OnBackInvokedCallback { back() }

    private fun back() = guard("shell: Back") { onBack() }

    fun start() {
        if (started) return
        started = true
        if (Build.VERSION.SDK_INT >= OVERLAY_SDK) {
            // Over the keyboard's own callback, as [BackOrder] decides about the keyboard too.
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, overlay)
        } else {
            activity.onBackPressedDispatcher.addCallback(callback)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        if (Build.VERSION.SDK_INT >= OVERLAY_SDK) activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(overlay) else callback.remove()
    }

    private companion object {
        /** The first to give an app of this target SDK the platform's Back callbacks without a word in the manifest. */
        const val OVERLAY_SDK = Build.VERSION_CODES.BAKLAVA
    }
}
