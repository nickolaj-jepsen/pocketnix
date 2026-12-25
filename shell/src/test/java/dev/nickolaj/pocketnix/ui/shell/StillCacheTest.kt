package dev.nickolaj.pocketnix.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StillCacheTest {
    private val stills = StillCache<String, Int>(max = 2)

    @Test
    fun theStillTakenLongestAgoGoes() {
        stills.put("a", 1)
        stills.put("b", 2)
        assertEquals(listOf("a"), stills.put("c", 3))
        assertNull(stills["a"])
        assertEquals(2, stills["b"])
        assertEquals(3, stills["c"])
    }

    @Test
    fun aNewStillOfAPageTakesTheOldOnesPlaceAndIsTheNewest() {
        stills.put("a", 1)
        stills.put("b", 2)
        assertEquals(emptyList<String>(), stills.put("a", 3))
        assertEquals(listOf("b"), stills.put("c", 4))
        assertEquals(3, stills["a"])
    }

    @Test
    fun aClearedOrRemovedStillIsGone() {
        stills.put("a", 1)
        stills.put("b", 2)
        stills.remove("a")
        assertNull(stills["a"])
        stills.clear()
        assertNull(stills["b"])
    }
}
