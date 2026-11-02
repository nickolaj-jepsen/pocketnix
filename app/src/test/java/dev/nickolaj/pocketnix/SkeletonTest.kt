package dev.nickolaj.pocketnix

import android.content.ContextWrapper
import com.termux.terminal.TerminalBackend
import com.termux.terminal.drainOutput
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.FontCache
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.PtyBackend
import dev.nickolaj.pocketnix.agent.TcpDialer
import dev.nickolaj.pocketnix.agent.open
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.TcpEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.backend
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The walking skeleton: the app's main path against the real Go agent over
 * TCP, POCKETNIX_AGENT (which `nix run .#gradle` sets). Under CI it fails
 * rather than skips without the agent. A step whose work item hasn't landed
 * is skipped as `pending: <item>`.
 */
class SkeletonTest {
    private lateinit var agent: Process
    private lateinit var dir: File
    private var port = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dialer get() = TcpDialer("127.0.0.1", port)

    @Before
    fun startAgent() {
        val bin = System.getenv("POCKETNIX_AGENT")
        if (System.getenv("CI") == "true") check(!bin.isNullOrEmpty()) { "POCKETNIX_AGENT must be set under CI" }
        assumeTrue("POCKETNIX_AGENT not set", !bin.isNullOrEmpty())
        dir = Files.createTempDirectory("pocketnix-skeleton").toFile()
        File(dir, "agent.json").writeText("""{"shell":"/bin/sh", "terminal":{"profiles":[{"name":"shell"}]}}""")
        port = ServerSocket(0).use { it.localPort }
        agent = ProcessBuilder(
            bin,
            "--config",
            File(dir, "agent.json").path,
            "--listen",
            "tcp:127.0.0.1:$port",
            "--no-power",
            "--guest-socket",
            File(dir, "guest.sock").path
        ).redirectErrorStream(true).redirectOutput(File(dir, "agent.log")).start()
        val deadline = System.currentTimeMillis() + 10_000
        while (runCatching { Socket("127.0.0.1", port).close() }.isFailure) {
            check(System.currentTimeMillis() < deadline) { "agent didn't listen: " + File(dir, "agent.log").readText() }
            Thread.sleep(50)
        }
    }

    @After
    fun stop() {
        scope.cancel()
        if (::agent.isInitialized) agent.destroy().also { agent.waitFor(5, TimeUnit.SECONDS) }
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    /** Dial, Hellos, the control stream's config, then a pty tab that echoes and closes. */
    @Test
    fun mainPath() = runBlocking {
        val (s, hello) = dialer.open(Protocol.hello("control", "pocketnix skeleton"))
        s.close()
        assertEquals("hello", hello.getString("type"))
        assertEquals(1, hello.getInt("version"))

        val ctl = ControlChannel(scope, "pocketnix skeleton")
        ctl.start(dialer)
        withTimeout(10_000) { ctl.link.filterIsInstance<ControlChannel.Link.Up>().first() }
        val cfg = withTimeout(10_000) { ctl.config.filterNotNull().first() }
        assertEquals("shell", cfg.defaultProfile)

        val sink = Recorder()
        val pty = PtyBackend(dialer, null, "pocketnix skeleton")
        pty.start(80, 24, 10, 20, sink)
        val line = "echo skeleton-ok\r".toByteArray()
        pty.write(line, 0, line.size)
        sink.awaitLine("skeleton-ok")
        pty.close()
        assertTrue(sink.done.await(10, TimeUnit.SECONDS))
        ctl.stop()
    }

    /** The agent's features map arrives with the control link (the app's goes out in its Hello). */
    @Test
    fun featuresMapIsExchanged() = runBlocking {
        val ctl = ControlChannel(scope, "pocketnix skeleton")
        ctl.start(dialer)
        val up = withTimeout(10_000) { ctl.link.filterIsInstance<ControlChannel.Link.Up>().first() }
        assertEquals(1, up.features?.get("terminal"))
        assertTrue(up.serves("files"))
        ctl.stop()
    }

    /** The first tab of a boot, through the terminal feature in a host: a typed command's output reaches the dump's tab lines. */
    @Test
    fun aTabThroughTheTerminalFeature() = FeatureHarness().use { h ->
        val terminal = TerminalFeature(
            Tabs(ContextWrapper(null), ConsoleLog().backend(), "pocketnix skeleton"),
            FontCache(File(dir, "fonts"), "pocketnix skeleton"),
            h.control,
            { dialer },
            "pocketnix skeleton",
            null,
            {}
        )
        h.start(dialer, listOf(terminal))
        val deadline = System.currentTimeMillis() + 10_000
        fun await(what: String, condition: () -> Boolean) {
            while (!h.onHost(condition)) {
                check(System.currentTimeMillis() < deadline) { "no $what: " + h.onHost { terminal.tabLines(null, 40) } }
                Thread.sleep(20)
            }
        }
        await("first tab") { terminal.tabs.all().any { it.kind is Tab.Kind.Pty } }
        val tab = h.onHost { terminal.tabs.all().first { it.kind is Tab.Kind.Pty } }
        h.onHost { terminal.debugType(tab.id, "echo skeleton-$((6*7))", enter = true) }
        await("echo") {
            tab.session.drainOutput()
            "|${tab.id}| skeleton-42" in terminal.tabLines(tab.id, 40)
        }
        assertTrue("the agent names its session", tab.agentId.isNotEmpty())
    }

    /** The debug TCP engine reaches the agent, and declares that it boots nothing: no power, no local disk. */
    @Test
    fun tcpEngineCapabilities() {
        val engine = TcpEngine("127.0.0.1", port)
        assertFalse(engine.capabilities.power)
        assertFalse(engine.capabilities.localDisk)
        engine.start({ VmSettings(memoryMb = 512, cpus = 1, network = false) }, ConsoleLog())
        assertEquals(VmState.Running, engine.state.value)
        val (s, hello) = engine.dialer!!.open(Protocol.hello("control", "pocketnix skeleton"))
        s.close()
        assertEquals("hello", hello.getString("type"))
        engine.forceStop()
        assertNull(engine.dialer)
    }

    @Test
    fun activeGuestIsTheDebugTcpRecord() = pending("F12")

    @Test
    fun mainPathOverSsh() = pending("R3")

    private fun pending(item: String) = assumeTrue("pending: $item", false)

    private class Recorder : TerminalBackend.Sink {
        private val out = ByteArrayOutputStream()
        val done = CountDownLatch(1)

        override fun onOutput(data: ByteArray, offset: Int, count: Int): Boolean {
            synchronized(out) { out.write(data, offset, count) }
            return true
        }

        override fun onExit(status: Int?, reason: String?) = done.countDown()

        private fun text() = synchronized(out) { out.toString(Charsets.UTF_8.name()) }

        /** Waits for a line that is exactly [want]: command output, not the echoed command. */
        fun awaitLine(want: String) {
            val deadline = System.currentTimeMillis() + 10_000
            while (text().lines().none { it.trimEnd('\r') == want }) {
                check(System.currentTimeMillis() < deadline) { "no line '$want' in '${text()}'" }
                Thread.sleep(20)
            }
        }
    }
}
