package dev.nickolaj.pocketnix.coreui

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import kotlinx.coroutines.flow.StateFlow

/** Resolves app icons for shell chrome (overview captions and the page list) without knowing the GUI backend. */
interface WindowIcons {
    /** Bumped when icon availability or catalog entries change. */
    val revision: StateFlow<Int>

    /** Generic icon shown until an app's icon loads or when it has none. */
    fun fallbackDrawable(): Drawable?

    /** Loads the icon bitmap for [app] at the shell's small icon size, or null when none exists. May block for I/O. */
    fun loadBitmap(app: String): Bitmap?
}
