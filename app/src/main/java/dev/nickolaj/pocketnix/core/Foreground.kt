package dev.nickolaj.pocketnix.core

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A translucent helper over another app (a dialog, a picker): it doesn't
 * make pocketnix visible to [Foreground], so a window waiting to open doesn't
 * cover it.
 */
interface Helper

/** Whether any of the app's activities but a [Helper] is started: Android only lets a visible app launch activities. */
object Foreground : Application.ActivityLifecycleCallbacks {
    @Volatile private var started = 0
    private var created = false
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val firstCreated = CopyOnWriteArrayList<(Activity) -> Unit>()
    val visible: Boolean get() = started > 0

    /** Calls [listener] on the main thread whenever the app becomes visible. */
    fun onVisible(listener: () -> Unit) {
        listeners += listener
    }

    /** Calls [listener] on the main thread with the process's first created activity, if it's still to come. */
    fun onFirstCreated(listener: (Activity) -> Unit) {
        firstCreated += listener
    }

    override fun onActivityStarted(activity: Activity) {
        if (activity is Helper) return
        if (started++ == 0) for (l in listeners) l()
    }

    override fun onActivityStopped(activity: Activity) {
        if (activity is Helper) return
        started = (started - 1).coerceAtLeast(0)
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
}
