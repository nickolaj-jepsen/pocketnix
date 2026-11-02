package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.core.MAIN_ACTIVITY
import org.junit.Assert.assertEquals
import org.junit.Test

class MainActivityNameTest {
    @Test
    fun theNameFeaturesOpenItByIsItsClass() {
        assertEquals(MainActivity::class.java.name, MAIN_ACTIVITY)
    }
}
