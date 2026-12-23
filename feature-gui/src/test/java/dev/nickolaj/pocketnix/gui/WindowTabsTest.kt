package dev.nickolaj.pocketnix.gui

import org.junit.Assert.assertEquals
import org.junit.Test

class WindowTabsTest {
    @Test
    fun aWindowsKeyHasItsNumberUnsigned() {
        assertEquals("i-1/4294967295", windowKeyId("i-1", -1))
    }
}
