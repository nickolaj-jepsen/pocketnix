package dev.nickolaj.pocketnix.ui.shell

/** A page on [host]. A [Focus] alone may name one on every host. */
internal data class Spot(val host: String, val at: Focus)

/**
 * Where the person was before the shell went to another host, which no host's own [Strip] knows: for Back and for the page that
 * was used last. Remembers the latest switch only.
 */
internal class HostTrail {
    /** What Back returns to, once. */
    private var back: Spot? = null
    private var last: Spot? = null

    /** The page the switch brought the person to. */
    private var arrived: Focus? = null

    /** The person has done something since, so that another page is no longer the switch's. */
    private var acted = false
    private var strayed = false
    private var returning = false

    /** The page the overview was opened on, while it's open. Looking at another host in it is no switch. */
    var origin: Spot? = null
        private set

    /** The shell went to another host from [spot]. */
    fun left(spot: Spot) {
        back = spot.takeUnless { returning }
        last = spot
        arrived = null
        acted = false
        strayed = false
        returning = false
    }

    /** The overview opened on [spot]. */
    fun opened(spot: Spot) {
        origin = spot
    }

    /** The overview closed on [host]; whether that's another than it was opened on. */
    fun closed(host: String): Boolean {
        val from = origin ?: return false
        origin = null
        if (from.host == host) return false
        left(from)
        return true
    }

    /** The strip rests on [at] at full size. A notification's window comes a moment after its host, and is what the switch was for. */
    fun landed(at: Focus) {
        if (!acted) {
            arrived = at
        } else if (at != arrived) {
            strayed = true
        }
    }

    /** A touch or a key. */
    fun acted() {
        if (arrived != null) acted = true
    }

    /** Where Back goes from page [at] of this host, whose own strip has [before] for it; null leaves it to that. */
    fun back(at: Focus, before: Focus?): Spot? = back?.takeIf { at == arrived || before == null }

    /** Runs [go], a Back to another host, which leaves nothing here to come back to. It's false when it can't be now. */
    fun returns(go: () -> Boolean) {
        returning = true
        if (!go()) returning = false
    }

    /** The page on another host that was used last; null when it was one of this host. */
    fun lastUsed(): Spot? = last?.takeUnless { strayed }

    /** Back is to leave the app: [StripEvent.Anew]. */
    fun anew() {
        back = null
    }
}
