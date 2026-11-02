package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.forward.ForwardOffers
import dev.nickolaj.pocketnix.terminal.WebOpen
import dev.nickolaj.pocketnix.terminal.rewriteLocalhost
import dev.nickolaj.pocketnix.terminal.webOpen
import org.junit.Assert.assertEquals
import org.junit.Test

/** A tapped link with real [ForwardOffers]: what [AppFeatures] hands the terminal is what its links need. */
class LinkOfferTest {
    @Test
    fun aLocalhostLinkToAnOfferedListenerAllowsThenOpensOnTheChosenPort() {
        val url = "http://localhost:8765/"
        val offers = ForwardOffers().observe(listOf(8765), lan = false, module = emptyList(), now = 0)
        val tap = webOpen(url, emptyList(), offers.listening)
        assertEquals(WebOpen.AllowThenOpen(8765, url), tap)
        val allowed = offers.allow(8765, 18765)
        assertEquals("http://localhost:18765/", rewriteLocalhost((tap as WebOpen.AllowThenOpen).url, allowed.forwards(emptyList())))
        // Once its forward listens, the next tap just goes through it.
        assertEquals(WebOpen.Now("http://localhost:18765/"), webOpen(url, allowed.forwards(emptyList()), allowed.listening))
    }
}
