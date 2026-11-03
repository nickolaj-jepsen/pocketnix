package dev.nickolaj.pocketnix.engine.qemu

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class QmpTest {
    private val greeting = """{"QMP": {"version": {"qemu": {"micro": 4, "minor": 2, "major": 10}}, "capabilities": ["oob"]}}"""
    private val ok = """{"return": {}}"""
    private val written = ByteArrayOutputStream()

    private fun qmp(vararg lines: String) = Qmp(ByteArrayInputStream(lines.joinToString("") { it + "\n" }.toByteArray()), written)

    private fun shutdown(reason: String) = """{"timestamp": {"seconds": 1793586232, "microseconds": 929547}, "event": "SHUTDOWN", "data": {"guest": true, "reason": "$reason"}}"""

    @Test
    fun negotiationLeavesCapabilitiesMode() {
        qmp(greeting, ok).negotiate()
        assertEquals("qmp_capabilities", JSONObject(written.toString().trim()).getString("execute"))
    }

    @Test
    fun aGuestRebootAndAPoweroffAreToldApart() {
        for (reason in listOf("guest-reset", "guest-shutdown")) {
            val q = qmp(greeting, ok, shutdown(reason))
            q.negotiate()
            q.follow()
            assertEquals(reason, q.shutdownReason)
        }
    }

    @Test
    fun noShutdownEventLeavesNoReason() {
        val q = qmp(greeting, ok, """{"timestamp": {"seconds": 1, "microseconds": 2}, "event": "RESUME"}""")
        q.negotiate()
        q.follow()
        assertNull(q.shutdownReason)
    }

    @Test
    fun aLineThatIsntJsonIsSkipped() {
        val q = qmp(greeting, ok, "garbage", shutdown("guest-reset"))
        q.negotiate()
        q.follow()
        assertEquals("guest-reset", q.shutdownReason)
    }

    @Test
    fun aQemuGoneBeforeNegotiatingIsAnError() {
        assertThrows(IOException::class.java) { qmp().negotiate() }
        assertThrows(IOException::class.java) { qmp(greeting).negotiate() }
    }

    @Test
    fun aRefusalIsAnError() {
        assertThrows(IOException::class.java) { qmp(greeting, """{"error": {"class": "GenericError", "desc": "no"}}""").negotiate() }
    }

    @Test
    fun quitAsksForIt() {
        qmp().quit()
        assertEquals("quit", JSONObject(written.toString().trim()).getString("execute"))
    }
}
