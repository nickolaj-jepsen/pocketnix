package dev.nickolaj.pocketnix.forward

import dev.nickolaj.pocketnix.core.FakeContext
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one notification of every guest's offers. */
class OfferNotificationsTest {
    private val pixel = GuestRecord.Local("Pixel", "avf")
    private val laptop = GuestRecord.Remote("laptop", "laptop", GuestRecord.Transport.SSH, "laptop.lan", 22, "me", "", null)
    private val vite = PortOffer(laptop, 5173, 5173)
    private val board = OfferNotifications(FakeContext(File("unused")))

    private fun ports() = board.shown.value.map { it.guest.id to it.port }

    @Test
    fun guestsOfferTheSamePortWithoutTakingEachOthersPlace() {
        board.post(listOf(vite, vite.copy(port = 80, phonePort = 8080)))
        board.post(listOf(vite.copy(guest = pixel, phonePort = 5174)))
        assertEquals(listOf("laptop" to 5173, "laptop" to 80, GuestRecord.LOCAL_ID to 5173), ports())
        board.cancel("laptop", listOf(5173))
        assertEquals(listOf("laptop" to 80, GuestRecord.LOCAL_ID to 5173), ports())
    }

    @Test
    fun anOfferThatChangedReplacesItself() {
        board.post(listOf(vite))
        board.post(listOf(vite.copy(lan = true)))
        assertEquals(listOf(vite.copy(lan = true)), board.shown.value)
    }

    @Test
    fun oneOfferIsAllowedFromTheNotification() {
        val notice = offerNotice(listOf(vite.copy(phonePort = 5174)))
        assertEquals("Port 5173 is open on laptop", notice.title)
        assertTrue(notice.text, "localhost:5174" in notice.text)
        assertFalse(notice.text, "network" in notice.text)
        assertEquals("Allow 5173 on laptop", notice.allow?.allow)
        assertTrue("who else could reach it", "network" in offerNotice(listOf(vite.copy(lan = true))).text)
    }

    @Test
    fun anOfferWithoutAFreePhonePortHasNothingToAllow() {
        assertNull(offerNotice(listOf(vite.copy(phonePort = null))).allow)
    }

    /** Whether anything listens there, the app can't tell. */
    @Test
    fun aForwardOfTheMachinesConfigIsAskedForAndNotCalledOpen() {
        val asked = vite.copy(port = 8080, asked = true)
        assertEquals("laptop asks for port 8080", offerNotice(listOf(asked)).title)
        assertEquals("laptop asks for 2 ports", offerNotice(listOf(vite, asked)).title)
        assertEquals("laptop, Pixel ask for 2 ports", offerNotice(listOf(asked, vite.copy(guest = pixel))).title)
    }

    /** What each Allow opens takes more room than a notification has. */
    @Test
    fun severalOffersAreListedByHostAndAllowedInTheDialog() {
        val onLaptop = listOf(vite, vite.copy(port = 80))
        assertNull(offerNotice(onLaptop).allow)
        assertEquals("80, 5173", offerNotice(onLaptop).text)
        assertEquals("2 ports are open on laptop", offerNotice(onLaptop).title)
        val both = offerNotice(onLaptop + vite.copy(guest = pixel))
        assertEquals(listOf("laptop: 80, 5173", "Pixel: 5173"), both.text.lines())
        assertNotNull(onLaptop.first().allow)
    }
}
