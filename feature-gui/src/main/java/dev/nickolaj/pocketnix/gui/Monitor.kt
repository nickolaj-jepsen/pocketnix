package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.util.DisplayMetrics
import android.view.Display
import dev.nickolaj.pocketnix.core.guard
import java.io.Closeable
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A monitor a window can show on: its size in pixels and its refresh rate in mHz, as `output` has them. */
internal data class Monitor(
    val displayId: Int,
    val width: Int,
    val height: Int,
    val refresh: Int,
    /** What tells it from another: its product, or Android's name for one that doesn't say. */
    val product: String
) {
    /** The shorter side, so a portrait monitor counts as its landscape twin. */
    val shorter: Int get() = min(width, height)

    /**
     * Pixels per logical pixel. A monitor's density is the system's guess, so
     * its resolution decides; a whole number, as a client that ignores
     * fractional scales would be resampled.
     */
    val scale: Float get() = if (shorter >= LARGE) 2f else 1f

    /** Whether the compositor takes a buffer that fills it. */
    val usable: Boolean get() = width > 0 && height > 0 && width.toLong() * height * 4 <= GuiWire.MAX_BUFFER_BYTES

    /** Whether [m] is this monitor at the same size, perhaps plugged in again since. */
    fun same(m: Monitor): Boolean = product == m.product && width == m.width && height == m.height

    private companion object {
        // The shorter side of 4K, where a window at scale 1 is too small to read.
        const val LARGE = 2160
    }
}

/** The monitors attached to the phone. */
internal interface Monitors {
    /** The first usable one; null with none. */
    fun first(): Monitor?

    /** The one on display [displayId]; null when it's gone, or no longer usable. */
    fun of(displayId: Int): Monitor?

    /** Calls [added], [changed] and [removed] with a display's id on the main thread, for every display. */
    fun listen(added: (Int) -> Unit, changed: (Int) -> Unit, removed: (Int) -> Unit): Closeable
}

/** Android's presentation displays, which leave out the phone's own. JVM tests have no display service, and so no monitors. */
internal class AndroidMonitors(context: Context, private val handler: Handler) : Monitors {
    private val displays: DisplayManager? = context.getSystemService(DisplayManager::class.java)
    private val all: List<Monitor>
        get() = displays?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).orEmpty().map(::monitor).filter { it.usable }

    override fun first(): Monitor? = all.firstOrNull()

    override fun of(displayId: Int): Monitor? = all.firstOrNull { it.displayId == displayId }

    override fun listen(added: (Int) -> Unit, changed: (Int) -> Unit, removed: (Int) -> Unit): Closeable {
        val dm = displays ?: return Closeable {}
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = guard("monitor $displayId: plugged in") { added(displayId) }
            override fun onDisplayChanged(displayId: Int) = guard("monitor $displayId: change") { changed(displayId) }
            override fun onDisplayRemoved(displayId: Int) = guard("monitor $displayId: removal") { removed(displayId) }
        }
        dm.registerDisplayListener(listener, handler)
        return Closeable { dm.unregisterDisplayListener(listener) }
    }

    private fun monitor(d: Display): Monitor {
        val m = DisplayMetrics()
        @Suppress("DEPRECATION") // WindowMetrics needs a window context on the display.
        d.getRealMetrics(m)
        val product = d.deviceProductInfo?.run { "$manufacturerPnpId $productId $name" } ?: d.name
        return Monitor(d.displayId, m.widthPixels, m.heightPixels, (d.refreshRate * 1000).roundToInt(), product)
    }
}

/** How a finger moves things in Trackpad mode. */
internal data class TrackpadFeel(
    /** Window pixels per finger pixel at 1:1 zoom: a phone's screen is a small pad. */
    val speed: Float = 1.5f,
    /** Window pixels scrolled per finger pixel at 1:1 zoom. */
    val scroll: Float = 1f,
    /** Whether two fingers spreading zoom the view; otherwise they scroll. */
    val pinch: Boolean = true
) {
    companion object {
        // The shorter side of a monitor on which the default speed feels right.
        private const val REFERENCE = 1080f

        /**
         * A pad with [padDensity] pixels per logical pixel, for [m]: the cursor
         * crosses any monitor in as many strokes, and a finger scrolls as many
         * logical pixels as it would on the phone.
         */
        fun on(m: Monitor, padDensity: Float) = TrackpadFeel(
            speed = TrackpadFeel().speed * max(1f, m.shorter / REFERENCE),
            scroll = m.scale / padDensity,
            pinch = false
        )
    }
}
