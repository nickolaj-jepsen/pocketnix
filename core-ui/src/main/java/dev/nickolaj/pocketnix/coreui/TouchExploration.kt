package dev.nickolaj.pocketnix.coreui

import android.content.Context
import android.view.accessibility.AccessibilityManager
import dev.nickolaj.pocketnix.core.guard

/** Follows whether a screen reader has the touches, which then never make a swipe of the app's own. [changed] hears it between [start] and [stop]. Main thread only. */
class TouchExploration(private val context: Context, private val changed: (Boolean) -> Unit) {
    private val listener = AccessibilityManager.TouchExplorationStateChangeListener(::tell)
    private var manager: AccessibilityManager? = null
    private var on = false

    fun start() {
        if (manager != null) return
        val m = context.getSystemService(AccessibilityManager::class.java) ?: return
        manager = m
        m.addTouchExplorationStateChangeListener(listener)
        tell(m.isTouchExplorationEnabled)
    }

    fun stop() {
        manager?.removeTouchExplorationStateChangeListener(listener)
        manager = null
    }

    private fun tell(now: Boolean) {
        if (now == on) return
        on = now
        guard("touch exploration") { changed(now) }
    }
}
