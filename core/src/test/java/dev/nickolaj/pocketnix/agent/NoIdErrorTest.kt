package dev.nickolaj.pocketnix.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** An agent's error without an id (a line it couldn't read) answers no request. */
class NoIdErrorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun aCodedErrorWithoutAnIdLeavesThePendingRequestBe() {
        FakeAgent { c ->
            while (true) {
                val req = c.readJson() ?: break
                if (req.optString("type") != "history") continue
                c.send(JSONObject().put("type", "error").put("code", Wire.CODE_INVALID).put("message", "bad message: unexpected end of JSON input"))
                c.send(JSONObject().put("type", "history").put("id", req.getInt("id")).put("entries", listOf("ls")))
            }
        }.use { a ->
            val ch = ControlChannel(scope, "test")
            ch.start(a.dialer)
            runBlocking {
                withTimeout(5_000) { ch.link.first { it is ControlChannel.Link.Up } }
                val answer = ch.call(JSONObject().put("type", "history"))
                assertEquals("ls", answer.getJSONArray("entries").getString(0))
            }
        }
    }
}
