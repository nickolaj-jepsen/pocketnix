package dev.nickolaj.pocketnix.ui.shell

/**
 * The newest still of each page, for as long as there's room: of more than [max], the one taken longest ago goes. A page
 * hands its still over as it leaves the front, so that's also the page that was used longest ago. Main thread only.
 */
class StillCache<K : Any, V : Any>(private val max: Int = MAX_STILLS) {
    private val stills = LinkedHashMap<K, V>()

    operator fun get(key: K): V? = stills[key]

    /** Returns the keys whose still went for it. */
    fun put(key: K, still: V): List<K> {
        stills.remove(key)
        stills[key] = still
        return stills.keys.take((stills.size - max).coerceAtLeast(0)).onEach { stills.remove(it) }
    }

    fun remove(key: K) {
        stills.remove(key)
    }

    fun clear() = stills.clear()

    companion object {
        /** At [STILL_SCALE] a full screen is some 4 MB. */
        const val MAX_STILLS = 8
    }
}

/** A still's size against its page's. */
const val STILL_SCALE = 0.5f
