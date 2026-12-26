package dev.nickolaj.pocketnix.core

import android.view.KeyEvent

/** Takes the app's own shortcuts from a hardware keyboard's keys before any view gets them, as the main screen's shell does. Main thread only. */
fun interface KeyTaker {
    /**
     * Whether [e] is a shortcut's, or the end of one; else it's for the caller's views. The keys go to [window], which a
     * shortcut for a window then acts on; null when they go to the page in front of the strip. A shortcut takes its modifiers
     * along: [release] gets the releases of those that the views saw go down.
     */
    fun key(e: KeyEvent, window: WindowKey?, release: (KeyEvent) -> Unit): Boolean
}

/** What a main activity shows. Main thread only. */
interface Shell : KeyTaker {
    /** Lets go of every page, for good. Can be called again. */
    fun dispose()
}
