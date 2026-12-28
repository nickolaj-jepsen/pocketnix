package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.guard

/**
 * The room the pages leave for the banners over them. A change of it gives every terminal another size, so it comes only
 * once the banners have stood that high for a while: one that comes and goes, as at a short drop of the link, moves nothing.
 */
internal class BannerRoom(
    private val postDelayed: (Runnable, Long) -> Unit,
    private val removeCallbacks: (Runnable) -> Unit,
    /** Gives the pages of the host in front another room. */
    private val give: (px: Int) -> Unit
) {
    private val rooms = HashMap<String, Int>()
    private var height = 0

    /** The host whose pages are in front. Those of another have the room they had there. */
    var host = ""
        set(v) {
            if (field == v) return
            val before = room
            rest()
            field = v
            if (room != before) give(room)
        }

    /** The room to come: while they stand higher than theirs, as low as they came; while lower, as they stand. */
    private var held: Int? = null
    private val settled = Runnable { guard("shell: the banners' room") { settle() } }

    /** What [give] was last given. */
    val room: Int get() = rooms[host] ?: 0

    /** The banners over the pages are [height] pixels high now, which may still be those of the host before. */
    fun stand(height: Int) {
        this.height = height
        val held = held
        this.held = when {
            height > room && held != null && held > room -> minOf(held, height)

            height < room && held != null && held < room -> height

            else -> {
                rest()
                if (height == room) return
                postDelayed(settled, if (height > room) STAYS_MS else GONE_MS)
                height
            }
        }
    }

    private fun rest() {
        removeCallbacks(settled)
        held = null
    }

    private fun settle() {
        val to = held ?: return
        held = null
        rooms[host] = to
        give(to)
        stand(height)
    }

    private companion object {
        /** Until then a banner covers the first lines, which is less than two sizes for one that goes again. */
        const val STAYS_MS = 3_000L

        /** The next banner may take its place. */
        const val GONE_MS = 1_000L
    }
}
