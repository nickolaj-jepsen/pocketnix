package dev.nickolaj.pocketnix.gui

import kotlin.math.max
import kotlin.math.min

/** A monitor a window can show on: its size in pixels and its refresh rate in mHz, as `output` has them. */
internal data class Monitor(val displayId: Int, val width: Int, val height: Int, val refresh: Int) {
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

    private companion object {
        // The shorter side of 4K, where a window at scale 1 is too small to read.
        const val LARGE = 2160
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
