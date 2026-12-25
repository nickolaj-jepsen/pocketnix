package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import dev.nickolaj.pocketnix.coreui.WindowIcons
import dev.nickolaj.pocketnix.feature.gui.R
import kotlinx.coroutines.flow.StateFlow

/** [WindowIcons] backed by [GuiSession]'s app catalog and icon cache. */
class GuiWindowIcons(private val context: Context, private val session: GuiSession) : WindowIcons {
    override val revision: StateFlow<Int> get() = session.catalog.revision

    override fun fallbackDrawable(): Drawable? = context.getDrawable(R.drawable.ic_guest_app)?.mutate()

    override fun loadBitmap(app: String): Bitmap? {
        val key = session.catalog.app(app)?.icon.orEmpty()
        return session.catalog.picture(key, session.iconSize(large = false))
    }
}
