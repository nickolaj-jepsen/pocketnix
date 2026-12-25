package dev.nickolaj.pocketnix.ui.shell

import android.content.Intent
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.guestWindowKeyId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowLinkTest {
    @Test
    fun aNotificationsWindowIsTheActiveGuests() {
        assertEquals(WindowKey("local", WindowKind.WINDOW, "00c0ffee/4"), windowLink("00c0ffee/4", "local"))
    }

    @Test
    fun anIdPastTheSignedNumbersIsOne() {
        val id = guestWindowKeyId("00c0ffee", -1)
        assertEquals("00c0ffee/4294967295", id)
        assertEquals(id, windowLink(id, "local")?.id)
    }

    @Test
    fun whateverElseAnotherAppSendsIsNoWindow() {
        for (extra in listOf(null, "", "4", "/4", "i/", "i/0", "i/04", "i/-4", "i/+4", "i/four", "a/b/4", "i/4\n", "i/42949672950", "i".repeat(200) + "/4")) assertNull("$extra", windowLink(extra, "local"))
    }

    @Test
    fun anIntentCountsOnce() {
        assertTrue(isFresh(restored = false, flags = Intent.FLAG_ACTIVITY_NEW_TASK))
        assertFalse(isFresh(restored = true, flags = Intent.FLAG_ACTIVITY_NEW_TASK))
        assertFalse(isFresh(restored = false, flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
    }
}
