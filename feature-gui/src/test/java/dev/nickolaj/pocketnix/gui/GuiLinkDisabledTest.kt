package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** An agent with the GUI off stops the link's retries, from an agent with codes and from an older one. */
@RunWith(Parameterized::class)
class GuiLinkDisabledTest(private val codes: Boolean) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "codes={0}")
        fun modes() = listOf(true, false)
    }

    @Test
    fun aDisabledGuiIsNotRetried() {
        val disabled = LinkedBlockingQueue<AgentException>()
        val listener = object : GuiLink.Listener {
            override fun connected(hello: GuiMessage.Hello) = Unit

            override fun message(msg: GuiMessage) = Unit

            override fun disconnected(error: Throwable?) = Unit

            override fun disabled(reason: AgentException) {
                disabled.add(reason)
            }
        }
        FakeAgent(codes, refuse = { Refusal("GUI is not enabled", Wire.CODE_DISABLED) }) {}.use { agent ->
            val link = GuiLink("pocketnix test", listener)
            link.start(agent.dialer)
            try {
                assertNotNull(disabled.poll(5, TimeUnit.SECONDS))
                // Well past the link's first backoff: a retry would have dialed by now.
                Thread.sleep(1_000)
                assertEquals(1, agent.connections.get())
            } finally {
                link.stop()
            }
        }
    }
}
