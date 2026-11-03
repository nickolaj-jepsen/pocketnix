package dev.nickolaj.pocketnix.engine.qemu

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class HybridVsockTest {
    private val written = ByteArrayOutputStream()

    private fun answer(text: String) = ByteArrayInputStream(text.toByteArray())

    @Test
    fun itAsksForThePortAndLeavesWhatFollowsTheAnswer() {
        val input = answer("OK 1073741824\n{\"type\":\"hello\"}\n")
        connectToGuestPort(input, written, 9100)
        assertEquals("CONNECT 9100\n", written.toString())
        assertEquals('{'.code, input.read())
    }

    @Test
    fun anAgentNotListeningYetIsAnIoError() {
        assertThrows(IOException::class.java) { connectToGuestPort(answer(""), written, 9100) }
        assertThrows(IOException::class.java) { connectToGuestPort(answer("no such port\n"), written, 9100) }
        assertThrows(IOException::class.java) { connectToGuestPort(answer("x".repeat(1000)), written, 9100) }
    }
}
