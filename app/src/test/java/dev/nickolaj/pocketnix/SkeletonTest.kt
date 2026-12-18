package dev.nickolaj.pocketnix

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.RealAgent
import dev.nickolaj.pocketnix.agent.open
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.remote.SshEngine
import dev.nickolaj.pocketnix.engine.remote.TcpEngine
import dev.nickolaj.pocketnix.terminal.FontCache
import dev.nickolaj.pocketnix.terminal.PtyBackend
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.backend
import dev.nickolaj.pocketnix.terminal.termux.TermuxModel
import java.io.ByteArrayOutputStream
import java.io.File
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
import org.junit.Before
import org.junit.Test

/**
 * The walking skeleton: the app's main path against the real Go agent over
 * TCP, POCKETNIX_AGENT (which `nix run .#gradle` sets). Under CI it fails
 * rather than skips without the agent.
 */
class SkeletonTest {
    private lateinit var agent: RealAgent
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dialer get() = agent.dialer

    @Before
    fun startAgent() {
        agent = RealAgent("""{"shell":"/bin/sh", "terminal":{"profiles":[{"name":"shell"}]}}""")
    }

    @After
    fun stop() {
        scope.cancel()
        if (::agent.isInitialized) agent.close()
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
        val line = "echo skeleton-\$((6*7))\r".toByteArray()
        pty.write(line, 0, line.size)
        sink.awaitOutput("skeleton-42")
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
        assertEquals(2, up.features?.get("terminal"))
        assertTrue(up.serves("files"))
        ctl.stop()
    }

    /** The first tab of a boot, through the terminal feature in a host: a typed command's output reaches the dump's tab lines. */
    @Test
    fun aTabThroughTheTerminalFeature() = FeatureHarness().use { h ->
        val terminal = TerminalFeature(
            Tabs(ContextWrapper(null), ConsoleLog().backend(), "pocketnix skeleton"),
            FontCache(File(agent.dir, "fonts"), "pocketnix skeleton"),
            h.control,
            { dialer },
            "pocketnix skeleton",
            { null },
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
            (tab.model as TermuxModel).drainOutput()
            // The prompt may share the output's line: see [Recorder.awaitOutput].
            terminal.tabLines(tab.id, 40).any { it.startsWith("|${tab.id}| ") && "skeleton-42" in it }
        }
        assertTrue("the agent names its session", tab.agentId.isNotEmpty())
    }

    /** The debug TCP engine reaches the agent, and declares that it boots nothing: no power, no local disk. */
    @Test
    fun tcpEngineCapabilities() {
        val engine = TcpEngine("127.0.0.1", agent.port)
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

    /** D45: the extra makes the debug TCP agent the active guest's record, and its agent the one the features attach to. */
    @Test
    fun activeGuestIsTheDebugTcpRecord() = VmRig(Files.createTempDirectory("skeleton-guests").toFile(), agent.dialer).use { rig ->
        rig.onMain { rig.vm.tcpExtra("127.0.0.1:${agent.port}") }
        val record = rig.vm.features.guest.value as GuestRecord.Remote
        assertEquals(GuestRecord.Transport.TCP, record.transport)
        assertEquals("127.0.0.1" to agent.port, record.host to record.port)
        assertFalse(rig.vm.features.engine.value.power)
        val up = runBlocking { withTimeout(10_000) { rig.vm.control.link.filterIsInstance<ControlChannel.Link.Up>().first() } }
        assertTrue(up.serves("terminal"))
    }

    /** [mainPath] again with the active engine SSH's: Hellos, control and a pty tab through OpenSSH to the agent's unix socket. */
    @Test
    fun mainPathOverSsh() = SshFixture().use { ssh ->
        runBlocking {
            val engine = SshEngine(ssh.record, ssh.keys)
            engine.start({ VmSettings(memoryMb = 512, cpus = 1, network = false) }, ConsoleLog())
            withTimeout(10_000) { engine.state.first { it != VmState.Starting } }
            assertEquals(VmState.Running, engine.state.value)
            val dialer = engine.dialer!!
            val ctl = ControlChannel(scope, "pocketnix skeleton")
            ctl.start(dialer)
            withTimeout(10_000) { ctl.link.filterIsInstance<ControlChannel.Link.Up>().first() }
            assertEquals("shell", withTimeout(10_000) { ctl.config.filterNotNull().first() }.defaultProfile)

            val sink = Recorder()
            val pty = PtyBackend(dialer, null, "pocketnix skeleton")
            pty.start(80, 24, 10, 20, sink)
            val line = "echo skeleton-\$((6*7))\r".toByteArray()
            pty.write(line, 0, line.size)
            sink.awaitOutput("skeleton-42")
            pty.close()
            assertTrue(sink.done.await(10, TimeUnit.SECONDS))
            ctl.stop()
            engine.forceStop()
            assertNull(engine.dialer)
        }
    }

    private class Recorder : TerminalBackend.Sink {
        private val out = ByteArrayOutputStream()
        val done = CountDownLatch(1)

        override fun onOutput(data: ByteArray, offset: Int, count: Int): Boolean {
            synchronized(out) { out.write(data, offset, count) }
            return true
        }

        override fun onExit(status: Int?, reason: String?) = done.countDown()

        private fun text() = synchronized(out) { out.toString(Charsets.UTF_8.name()) }

        /**
         * Waits for [want] anywhere in the output, which the typed command must not contain. A line typed before the
         * shell's prompt is echoed by the tty at once, so a shell without line editing (dash) prints its prompt on the
         * output's line.
         */
        fun awaitOutput(want: String) {
            val deadline = System.currentTimeMillis() + 10_000
            while (want !in text()) {
                check(System.currentTimeMillis() < deadline) { "no '$want' in '${text()}'" }
                Thread.sleep(20)
            }
        }
    }
}
