package dev.nickolaj.pocketnix.core

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A translucent helper over another app (a dialog, a picker): it doesn't put
 * pocketnix in the [AppForeground], so a window waiting to open doesn't
 * cover it.
 */
interface Helper

/**
 * Whether the user is looking at pocketnix: any of its activities but a
 * [Helper] is started, whichever screen or task that is. Android lets only an
 * app in front start activities, so every start the app makes on the guest's
 * behalf waits for this, or goes to a notification instead.
 *
 * Fed by its [Application.ActivityLifecycleCallbacks], which Android calls on
 * the main thread; [visible] may be read from any thread.
 */
class AppForeground : Application.ActivityLifecycleCallbacks {
    private var started = 0
    private var created = false
    private val _visible = MutableStateFlow(false)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val firstCreated = CopyOnWriteArrayList<(Activity) -> Unit>()

    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    /** Calls [listener] on the main thread whenever the app comes to the foreground, within the starting activity's `onStart`. */
    fun onVisible(listener: () -> Unit): Closeable {
        listeners += listener
        return Closeable { listeners.remove(listener) }
    }

    /** Calls [listener] on the main thread with the process's first created activity, if it's still to come. */
    fun onFirstCreated(listener: (Activity) -> Unit) {
        firstCreated += listener
    }

    override fun onActivityStarted(activity: Activity) {
        if (activity is Helper) return
        if (started++ > 0) return
        _visible.value = true
        for (l in listeners) l()
    }

    override fun onActivityStopped(activity: Activity) {
        if (activity is Helper) return
        started = (started - 1).coerceAtLeast(0)
        if (started == 0) _visible.value = false
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (created) return
        created = true
        for (l in firstCreated) guard("a first-activity listener") { l(activity) }
    }
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {}

    companion object {
        /** The process's, registered by the application before any activity starts. */
        val process = AppForeground()
    }
}
