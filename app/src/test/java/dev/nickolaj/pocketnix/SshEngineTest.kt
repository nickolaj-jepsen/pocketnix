package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.RealAgent
import dev.nickolaj.pocketnix.agent.TestSshd
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.agent.open
import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.VmSettings
import dev.nickolaj.pocketnix.engine.remote.NoSocketAnswer
import dev.nickolaj.pocketnix.engine.remote.SshEngine
import dev.nickolaj.pocketnix.engine.remote.SshIdentity
import dev.nickolaj.pocketnix.engine.remote.SshKeys
import dev.nickolaj.pocketnix.engine.remote.remoteEngine
import dev.nickolaj.pocketnix.engine.remote.sshKeyLine
import dev.nickolaj.pocketnix.engine.remote.watchDialer
import dev.nickolaj.pocketnix.forward.PortForwards
import dev.nickolaj.pocketnix.terminal.PtyBackend
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.concurrent.thread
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The SSH engine through OpenSSH to the real agent's unix socket: what a remote record does end to end. */
class SshEngineTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val made = lazy { SshFixture() }
    private val fixture by made
    private val engines = mutableListOf<SshEngine>()
    private val settings = { VmSettings(memoryMb = 512, cpus = 1, network = false) }

    @After
    fun tearDown() {
        scope.cancel()
        engines.forEach { it.forceStop() }
        if (made.isInitialized()) fixture.close()
    }

    private fun engine(
        record: GuestRecord.Remote = fixture.record,
        keys: SshKeys = fixture.keys,
        factory: SocketFactory = SocketFactory.getDefault(),
        timeoutMs: Int = TIMEOUT_MS.toInt()
    ) = SshEngine(record, keys, factory, timeoutMs).also { engines += it }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(POLL_MS)
        }
    }

    private fun SshEngine.started(): SshEngine = apply {
        start(settings, ConsoleLog())
        await("the engine's state to settle, last $state") { state.value == VmState.Running || state.value is VmState.Failed }
    }

    private fun running(record: GuestRecord.Remote = fixture.record, timeoutMs: Int = TIMEOUT_MS.toInt()): AgentDialer = engine(record, timeoutMs = timeoutMs).started().let {
        assertEquals(VmState.Running, it.state.value)
        it.dialer!!
    }

    private suspend fun ControlChannel.awaitUp() = withTimeout(TIMEOUT_MS) { link.filterIsInstance<ControlChannel.Link.Up>().first() }

    @Test
    fun controlAndFeatures() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        ctl.start(running())
        val up = ctl.awaitUp()
        assertEquals(2, up.features?.get("terminal"))
        assertEquals("shell", withTimeout(TIMEOUT_MS) { ctl.config.filterNotNull().first() }.defaultProfile)
        assertTrue(ctl.request("ping"))
        ctl.stop()
    }

    private class Recorder : TerminalBackend.Sink {
        private val out = ByteArrayOutputStream()
        val done = CountDownLatch(1)

        override fun onOutput(data: ByteArray, offset: Int, count: Int): Boolean {
            synchronized(out) { out.write(data, offset, count) }
            return true
        }

        override fun onExit(status: Int?, reason: String?) = done.countDown()

        fun text() = synchronized(out) { out.toString(Charsets.UTF_8.name()) }
    }

    @Test
    fun aPtyEchoes() {
        val sink = Recorder()
        val pty = PtyBackend(running(), "shell", "test")
        pty.start(80, 24, 10, 20, sink)
        val line = "echo pty-\$((6*7))\r".toByteArray()
        pty.write(line, 0, line.size)
        // Not a line of its own: a prompt printed after the typed-ahead line's echo shares it (dash).
        await("the echo") { "pty-42" in sink.text() }
        pty.close()
        assertTrue(sink.done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    /** A half-close: the file's commit comes back after the app's end of input, and a forward carries EOF both ways. */
    @Test
    fun halfCloseKeepsTheReplyReadable() = runBlocking {
        val files = File(fixture.sshd.dir, "files").apply { mkdirs() }
        val echo = ServerSocket(0)
        val hostPort = ServerSocket(0).use { it.localPort }
        thread(isDaemon = true) {
            while (true) {
                val c = runCatching { echo.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { c.use { s -> s.getOutputStream().write("echo:".toByteArray() + s.getInputStream().readBytes()) } }
            }
        }
        RealAgent(
            """
            {"shell":"/bin/sh", "filesRoot":"${files.path}",
             "forwards":[{"name":"echo","guestPort":${echo.localPort},"hostPort":$hostPort}],
             "terminal":{"profiles":[{"name":"shell"}]}}
            """.trimIndent(),
            unix = true
        ).use { agent ->
            val dialer = running(fixture.record.copy(socketPath = agent.socket.path))
            GuestFiles(dialer, "test").write("notes.txt", 5).use { it.write("hello".toByteArray()) }
            assertEquals("hello", File(files, "notes.txt").readText())

            val ctl = ControlChannel(scope, "test")
            ctl.start(dialer)
            val cfg = withTimeout(TIMEOUT_MS) { ctl.config.filterNotNull().first() }
            val forwards = PortForwards("test")
            forwards.apply(cfg.forwards, dialer)
            try {
                Socket("127.0.0.1", cfg.forwards.single { it.name == "echo" }.hostPort).use { s ->
                    s.getOutputStream().write("ping".toByteArray())
                    s.shutdownOutput()
                    assertEquals("echo:ping", String(s.getInputStream().readBytes()))
                }
            } finally {
                forwards.apply(emptyList(), null)
                ctl.stop()
                echo.close()
            }
        }
    }

    /** B2, D19: a swapped host key connects to nothing until its exact fingerprint is pinned. */
    @Test
    fun aSwappedHostKeyIsRefusedUntilRePinned() {
        val pin = fixture.record.hostKey!!
        assertTrue(engine().started().state.value == VmState.Running)
        fixture.sshd.stop()
        fixture.sshd.newHostKey()
        fixture.sshd.start()
        val swapped = fixture.sshd.fingerprint()
        assertNotEquals(pin, swapped)

        val refused = engine().started()
        assertTrue(refused.state.value is VmState.Failed)
        assertNull(refused.dialer)
        assertEquals(HostKeyRefusal(fixture.record.id, fixture.record.host, fixture.record.port, pin, swapped), refused.refusedHostKey.value)
        assertFalse("nothing reached the login", fixture.sshd.log.readText().substringAfterLast("Server listening").contains("Accepted publickey"))

        val again = engine(fixture.record.copy(hostKey = swapped)).started()
        assertEquals(VmState.Running, again.state.value)
        assertNull(again.refusedHostKey.value)
    }

    /** D19's first use goes the same way: no pin connects nothing, and offers what `ssh-keygen -l` prints. */
    @Test
    fun aFirstConnectionOffersTheFingerprint() {
        val first = engine(fixture.record.copy(hostKey = null)).started()
        assertTrue(first.state.value is VmState.Failed)
        assertEquals(HostKeyRefusal(fixture.record.id, fixture.record.host, fixture.record.port, null, fixture.sshd.fingerprint()), first.refusedHostKey.value)
    }

    /** The app's way through it: the active guest offers the refusal, and pinning exactly that connects; a stale one pins nothing. */
    @Test
    fun aRefusalIsPinnedThroughTheActiveGuest() = VmRig(
        Files.createTempDirectory("ssh-guests").toFile(),
        { error("no local VM") },
        sshKeys = fixture.keys
    ).use { rig ->
        val stale = fixture.record.copy(hostKey = "SHA256:stale")
        rig.onMain { rig.vm.active.add(stale) }
        rig.onMain { rig.vm.active.activate(stale.id) }
        rig.await("the refusal") { rig.vm.active.refusedHostKey.value != null }
        val refusal = rig.vm.active.refusedHostKey.value!!
        assertEquals(HostKeyRefusal(stale.id, stale.host, stale.port, "SHA256:stale", fixture.record.hostKey!!), refusal)

        assertFalse("a pin that changed since confirms nothing", rig.onMain { rig.vm.active.pinHostKey(refusal.copy(pinned = "SHA256:other")) })
        assertEquals("SHA256:stale", (rig.vm.guests.value.single { it.id == stale.id } as GuestRecord.Remote).hostKey)

        assertTrue(rig.onMain { rig.vm.active.pinHostKey(refusal) })
        assertEquals(refusal.offered, (rig.vm.guests.value.single { it.id == stale.id } as GuestRecord.Remote).hostKey)
        rig.await("the link up") { rig.vm.control.link.value is ControlChannel.Link.Up }
        assertNull(rig.vm.active.refusedHostKey.value)
    }

    /** What a dial of a record with no socket path does on a machine whose exec is [forced] instead: hostile, or a login shell gone wrong. */
    private fun dialUnderForcedCommand(forced: String, timeoutMs: Int): Pair<IOException, VmState> {
        TestSshd().use { sshd ->
            sshd.authorize("command=\"$forced\" ${fixture.identity.publicLine}")
            sshd.start()
            val e = engine(fixture.record.copy(port = sshd.port, hostKey = sshd.fingerprint(), socketPath = ""), timeoutMs = timeoutMs).started()
            assertEquals(VmState.Running, e.state.value)
            val failure = assertThrows(IOException::class.java) { e.dialer!!.dial() }
            return failure to e.state.value
        }
    }

    @Test
    fun aFloodedSocketAnswerFailsAndNeverFillsTheHeap() {
        val (e, state) = dialUnderForcedCommand("yes /run/user/1000", TIMEOUT_MS.toInt())
        assertEquals(NoSocketAnswer::class.java, e.javaClass)
        assertTrue(state is VmState.Failed)
    }

    @Test
    fun aSilentSocketAnswerEndsAtTheDeadlineNotTwiceIt() {
        val began = System.currentTimeMillis()
        val (e, state) = dialUnderForcedCommand("sleep 30", FROZEN_MS.toInt())
        assertEquals(NoSocketAnswer::class.java, e.javaClass)
        assertTrue(state is VmState.Failed)
        assertTrue(System.currentTimeMillis() - began < FROZEN_MS * 2)
    }

    @Test
    fun aSocketAnswerThatIsNoPathIsRefused() {
        for (answer in listOf("bye now", "relative/dir")) {
            assertEquals(answer, NoSocketAnswer::class.java, dialUnderForcedCommand("echo $answer", TIMEOUT_MS.toInt()).first.javaClass)
        }
    }

    /** Nothing reads stderr, and it shares stdout's window, so a flood there ends as silence does. */
    @Test
    fun aStderrFloodEndsAtTheDeadline() {
        val (e, _) = dialUnderForcedCommand("yes >&2", SHORT_TIMEOUT_MS)
        assertEquals(NoSocketAnswer::class.java, e.javaClass)
    }

    /** Asking again would run the machine's shell again, and leave another stuck one: once per Connect. */
    @Test
    fun aQuestionThatFailsIsAskedOncePerConnect() {
        val runs = File(Files.createTempDirectory("socket-question").toFile(), "runs")
        TestSshd().use { sshd ->
            sshd.authorize("command=\"echo ran >> ${runs.path}; echo not a path\" ${fixture.identity.publicLine}")
            sshd.start()
            VmRig(Files.createTempDirectory("socket-once").toFile(), { error("no local VM") }, sshKeys = fixture.keys).use { rig ->
                val record = fixture.record.copy(port = sshd.port, hostKey = sshd.fingerprint(), socketPath = "")
                rig.onMain { rig.vm.active.add(record) }
                rig.onMain { rig.vm.active.activate(record.id) }
                rig.await("the failure") { rig.vm.active.engine.value.state.value is VmState.Failed }
                val message = (rig.vm.active.engine.value.state.value as VmState.Failed).message
                assertTrue(message, message.contains("agent"))
                assertEquals(1, runs.readLines().size)

                rig.onMain { rig.vm.active.start() }
                rig.await("the second run") { runs.readLines().size == 2 }
                rig.await("the second failure") { rig.vm.active.engine.value.state.value is VmState.Failed }
                assertEquals(2, runs.readLines().size)
            }
        }
    }

    /** Without a pty nothing signals a stuck exec when its session closes, so it would stay on the machine. */
    @Test
    fun aStuckQuestionDoesntOutliveItsDeadline() {
        val pidFile = File(Files.createTempDirectory("socket-stuck").toFile(), "pid")
        val question = "sh -c 'echo \$\$ > ${pidFile.path}; exec sleep 300'"
        val e = SshEngine(fixture.record.copy(socketPath = ""), fixture.keys, SocketFactory.getDefault(), SHORT_TIMEOUT_MS, question).also { engines += it }.started()
        assertThrows(NoSocketAnswer::class.java) { e.dialer!!.dial() }
        await("the question's pid") { pidFile.exists() && pidFile.readText().isNotBlank() }
        val pid = pidFile.readText().trim().toLong()
        await("process $pid to end") { !ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }
    }

    @Test
    fun aDialSaysWhyItFailedUntilOneSucceeds() {
        // No agent on this path.
        val e = engine(fixture.record.copy(socketPath = fixture.record.socketPath + ".absent")).started()
        assertThrows(IOException::class.java) { e.dialer!!.dial() }
        assertTrue("${e.dialFailure.value}", listOf("Desk", "agent").all { it in e.dialFailure.value!!.message })

        val fine = engine().started()
        fine.dialer!!.dial().close()
        assertNull(fine.dialFailure.value)
    }

    @Test
    fun aLostConnectionIsNamedAfterItsMachine() {
        TestSshd().use { sshd ->
            sshd.authorize("restrict,port-forwarding ${fixture.identity.publicLine}")
            sshd.start()
            val e = engine(fixture.record.copy(name = "Shed", port = sshd.port, hostKey = sshd.fingerprint())).started()
            sshd.stop()
            assertThrows(IOException::class.java) { e.dialer!!.dial() }
            assertEquals("Lost the connection to Shed; still trying.", e.dialFailure.value!!.message)
        }
    }

    @Test
    fun aKeyWithoutForwardingGetsNamedAmongTheCauses() {
        TestSshd().use { sshd ->
            sshd.authorize("restrict ${fixture.identity.publicLine}")
            sshd.start()
            val e = engine(fixture.record.copy(port = sshd.port, hostKey = sshd.fingerprint())).started()
            assertThrows(IOException::class.java) { e.dialer!!.dial() }
            assertTrue("${e.dialFailure.value}", "forwarding" in e.dialFailure.value!!.message)
        }
    }

    @Test
    fun aRefusedKeyIsToldApartFromAnUnreachableMachine() {
        TestSshd().use { sshd ->
            sshd.start()
            val e = engine(fixture.record.copy(port = sshd.port, hostKey = sshd.fingerprint())).started()
            assertTrue(e.state.value is VmState.Failed)
            assertTrue(e.keyRefused.value)
        }
        val port = ServerSocket(0).use { it.localPort }
        val gone = engine(fixture.record.copy(port = port)).started()
        assertTrue(gone.state.value is VmState.Failed)
        assertFalse(gone.keyRefused.value)
    }

    /** Before any host key check a peer can say anything in a plaintext DISCONNECT; none of it reaches a screen. */
    @Test
    fun aPeersTextStaysOutOfTheFailure() = assertPeersDisconnectIsTheFailure(SocketFactory.getDefault())

    /** sshj's reader reads the DISCONNECT while the connecting thread's KEXINIT is stuck in a write, holding the lock that delivering the error takes. */
    @Test
    fun aDisconnectReadWhileTheKexinitIsStuckIsStillTheFailure() = assertPeersDisconnectIsTheFailure(KexinitAfterTheSocketCloses())

    private fun assertPeersDisconnectIsTheFailure(factory: SocketFactory) {
        val evil = "\u001B]0;pwn\u0007Host key rotated.\nstate=Running forged line \u202Egnp.exe"
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { c ->
                        c.getOutputStream().write("SSH-2.0-fake\r\n".toByteArray())
                        c.getOutputStream().write(plaintextDisconnect(evil))
                        c.getOutputStream().flush()
                        // Open until the client goes, so that the packet is what ends it.
                        while (c.getInputStream().read() >= 0) Unit
                    }
                }
            }
            val e = engine(fixture.record.copy(port = server.localPort), factory = factory).started()
            val failed = e.state.value as VmState.Failed
            for (bad in listOf("\u001B", "\u0007", "\n", "\u202E", "forged", "rotated")) assertFalse("'$bad' in ${failed.message}", failed.message.contains(bad))
            assertTrue("the packet was read: ${failed.message}", failed.message.contains("protocol error"))
        }
    }

    /** Holds the client's second write, its KEXINIT after its banner, until the socket is closed. */
    private inner class KexinitAfterTheSocketCloses : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            private var writes = 0

            override fun getOutputStream(): OutputStream {
                val out = super.getOutputStream()
                return object : OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (++writes == 2) await("the reader to close the socket") { isClosed }
                        out.write(b, off, len)
                    }

                    override fun flush() = out.flush()
                }
            }
        }

        override fun createSocket(host: String, port: Int) = error("unused")
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) = error("unused")
        override fun createSocket(host: InetAddress, port: Int) = error("unused")
        override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int) = error("unused")
    }

    /** An SSH packet before keys are agreed: SSH_MSG_DISCONNECT with [text]. */
    private fun plaintextDisconnect(text: String): ByteArray {
        val payload = ByteArrayOutputStream()
        DataOutputStream(payload).run {
            writeByte(1)
            writeInt(2)
            val b = text.toByteArray()
            writeInt(b.size)
            write(b)
            writeInt(0)
        }
        val padding = 8 - (5 + payload.size()) % 8 + 8
        val out = ByteArrayOutputStream()
        DataOutputStream(out).run {
            writeInt(1 + payload.size() + padding)
            writeByte(padding)
            write(payload.toByteArray())
            write(ByteArray(padding))
        }
        return out.toByteArray()
    }

    @Test
    fun remotesAgentsAreLateSoonerThanABootsAre() {
        assertEquals(15_000L, remoteEngine(fixture.record, true, fixture.keys).agentLateMs)
        assertEquals(15_000L, remoteEngine(fixture.record.copy(transport = GuestRecord.Transport.TCP), true, fixture.keys).agentLateMs)
    }

    private fun debugRig(debug: Boolean = true) = GuestRig(Files.createTempDirectory("ssh-debug-add").toFile(), { error("no local VM") }, debug = debug, sshKeys = fixture.keys)

    /** DEBUG_ADD_REMOTE: adds the machine, activates it, and `trust` answers a first use's question. */
    @Test
    fun aScriptedAddWithTrustPinsTheFirstKeyAndConnects() = debugRig().use { rig ->
        val added = rig.onHost { rig.active.debugAddRemote(fixture.record.host, fixture.record.port, fixture.record.user, trust = true) }!!
        rig.await("the login") { rig.active.engine.value.state.value == VmState.Running }
        assertEquals(added.id, rig.store.active.value.id)
        assertEquals(fixture.sshd.fingerprint(), (rig.store.find(added.id) as GuestRecord.Remote).hostKey)
        rig.onHost { rig.active.stop() }
        rig.await("the disconnect") { rig.active.engine.value.state.value == VmState.Stopped }
    }

    @Test
    fun aScriptedAddWithoutTrustWaitsForTheUser() = debugRig().use { rig ->
        val added = rig.onHost { rig.active.debugAddRemote(fixture.record.host, fixture.record.port, fixture.record.user, trust = false) }!!
        rig.await("the refusal") { rig.active.refusedHostKey.value != null }
        assertNull((rig.store.find(added.id) as GuestRecord.Remote).hostKey)
    }

    /** B2: `trust` is about first use, and a known machine with another key stays refused. */
    @Test
    fun trustNeverAcceptsAChangedKey() = debugRig().use { rig ->
        val known = rig.store.ssh(fixture.record.host, fixture.record.port, fixture.record.user)!!.copy(hostKey = "SHA256:pinned")
        rig.store.put(known)
        rig.onHost { rig.active.debugAddRemote(known.host, known.port, known.user, trust = true) }
        rig.await("the refusal") { rig.active.refusedHostKey.value != null }
        assertEquals("SHA256:pinned", (rig.store.find(known.id) as GuestRecord.Remote).hostKey)
        assertTrue(rig.active.engine.value.state.value is VmState.Failed)
    }

    @Test
    fun aReleaseBuildHasNoScriptedAdd() = debugRig(debug = false).use { rig ->
        assertNull(rig.onHost { rig.active.debugAddRemote(fixture.record.host, fixture.record.port, fixture.record.user, trust = true) })
        assertEquals(1, rig.store.guests.value.size)
    }

    /** A running engine's next connection is checked too: a swap behind a drop ends it. */
    @Test
    fun aKeySwappedBehindADropEndsTheEngine() = runBlocking {
        val e = engine().started()
        val ctl = ControlChannel(scope, "test")
        ctl.start(e.dialer!!)
        ctl.awaitUp()
        fixture.sshd.stop()
        fixture.sshd.newHostKey()
        fixture.sshd.start()
        await("the refusal") { e.state.value is VmState.Failed }
        assertEquals(fixture.sshd.fingerprint(), e.refusedHostKey.value?.offered)
        ctl.stop()
    }

    @Test
    fun aDroppedConnectionTakesTheLinkDownAndComesBack() = runBlocking {
        val e = engine().started()
        val ctl = ControlChannel(scope, "test")
        ctl.start(e.dialer!!)
        val first = ctl.awaitUp()
        val (open, _) = e.dialer!!.open(Protocol.hello("control", "test"))

        val seen = mutableListOf<ControlChannel.Link>()
        val watching = CountDownLatch(1)
        thread(isDaemon = true) {
            runBlocking {
                ctl.link.first {
                    watching.countDown()
                    seen += it
                    it == ControlChannel.Link.Down
                }
            }
        }
        watching.await()
        fixture.sshd.dropConnections()

        val second = withTimeout(TIMEOUT_MS) { ctl.link.filterIsInstance<ControlChannel.Link.Up>().first { it.connection != first.connection } }
        assertNotEquals(first.connection, second.connection)
        await("the drop to show") { ControlChannel.Link.Down in seen }
        assertEquals("a drop isn't a stop", VmState.Running, e.state.value)
        // Its end, past what the agent had sent before the drop.
        runCatching { while (open.input.read() >= 0) Unit }
        assertTrue(ctl.request("ping"))
        ctl.stop()
    }

    /** Its first dial makes the connection, as it has no engine to. */
    @Test
    fun aWatchDialerReconnectsAfterADrop() {
        val dials = CopyOnWriteArrayList<LinkFailure?>()
        watchDialer(fixture.record, debug = false, fixture.keys, dials::add) { error("fatal: $it") }!!.use { d ->
            fun helloed() = runCatching { d.open(Protocol.hello(Wire.STREAM_WATCH, "test")).first }.getOrNull()
            val first = helloed()!!
            assertNull(dials.last())
            fixture.sshd.stop()
            runCatching { while (first.input.read() >= 0) Unit }
            assertNull("no machine there", helloed())
            assertNotNull("and it says so", dials.last())
            fixture.sshd.start()
            await("a dial that works again") { helloed() != null }
            assertNull(dials.last())
        }
    }

    @Test
    fun aWatchDialerNeverPinsAndEndsAtARefusedKey() {
        for (pin in listOf(null, "SHA256:other")) {
            val ended = CopyOnWriteArrayList<LinkFailure>()
            watchDialer(fixture.record.copy(hostKey = pin), debug = false, fixture.keys, {}, ended::add)!!.use { d ->
                repeat(2) { assertThrows(IOException::class.java) { d.dial() } }
                assertEquals("told once, as it dials no more: $ended", 1, ended.size)
            }
        }
        assertFalse("nothing reached the login", "Accepted publickey" in fixture.sshd.log.readText())
    }

    /** The fixture's key; [onLogin] runs as the first login is about to name it to the machine. */
    private fun keysWith(onLogin: () -> Unit): SshKeys {
        val first = AtomicBoolean(true)
        val real = fixture.keyPair.public
        val public = object : PublicKey by real {
            override fun getEncoded(): ByteArray {
                if (first.getAndSet(false)) onLogin()
                return real.encoded
            }
        }
        return SshKeys { SshIdentity(KeyPair(public, fixture.keyPair.private), "test") }
    }

    /** A network that went away mid-login, or a machine going to sleep, says nothing of the key. */
    @Test
    fun aLoginTheMachineNeverAnsweredIsNoRefusedKey() {
        val e = engine(keys = keysWith { fixture.sshd.freezeConnections(true) }, timeoutMs = SHORT_TIMEOUT_MS).started()
        assertTrue("${e.state.value}", e.state.value is VmState.Failed)
        assertFalse("${e.state.value}", e.keyRefused.value)
    }

    @Test
    fun aWatchDialerOutlivesALoginCutShort() {
        val ended = CopyOnWriteArrayList<LinkFailure>()
        val keys = keysWith {
            // Silent first, so that the request is out and its answer is what the drop takes.
            fixture.sshd.freezeConnections(true)
            thread(isDaemon = true) {
                Thread.sleep(SHORT_TIMEOUT_MS / 4L)
                fixture.sshd.dropConnections()
            }
        }
        watchDialer(fixture.record, debug = false, keys, {}, ended::add)!!.use { d ->
            assertThrows(IOException::class.java) { d.dial() }
            assertEquals(emptyList<LinkFailure>(), ended.toList())
            d.dial().close()
        }
    }

    @Test
    fun theEngineReportsNoLocalCapabilities() {
        assertEquals(EngineCapabilities.REMOTE, engine().capabilities)
        with(engine().capabilities) {
            assertFalse(power)
            assertFalse(bootMenu)
            assertFalse(localDisk)
            assertNull(guestRam)
            assertFalse(reclaim)
            assertFalse(gpu)
        }
    }

    /** What Android does to a network write on the main thread. */
    private class MainThreadForbids(val forbidden: () -> Thread?) : SocketFactory() {
        @Volatile var violations = 0

        override fun createSocket(): Socket = object : Socket() {
            override fun getOutputStream(): OutputStream {
                val out = super.getOutputStream()
                return object : OutputStream() {
                    private fun check() {
                        if (Thread.currentThread() === forbidden()) {
                            violations++
                            throw IOException("network on the main thread")
                        }
                    }

                    override fun write(b: Int) {
                        check()
                        out.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        check()
                        out.write(b, off, len)
                    }

                    override fun flush() = out.flush()
                }
            }
        }

        override fun createSocket(host: String, port: Int) = error("unused")
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) = error("unused")
        override fun createSocket(host: InetAddress, port: Int) = error("unused")
        override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int) = error("unused")
    }

    /** What the features' teardowns do on the main thread: no network from it, a reader woken, and the agent told after. */
    @Test
    fun closingAStreamAndStoppingSendNothingOnTheCallersThread() {
        lateinit var main: Thread
        val latch = CountDownLatch(1)
        val done = CountDownLatch(1)
        val factory = MainThreadForbids { if (latch.count == 0L) main else null }
        val e = engine(factory = factory).started()
        val (s, _) = e.dialer!!.open(Protocol.hello("control", "test"))
        val ended = CountDownLatch(1)
        thread(isDaemon = true) {
            runCatching { while (s.input.read() >= 0) Unit }
            ended.countDown()
        }
        main = thread {
            latch.countDown()
            s.close()
            e.forceStop()
            done.countDown()
        }
        assertTrue(done.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertTrue("the reader woke", ended.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertEquals(0, factory.violations)
    }

    /** D43: a remote's Stop disconnects, ending its streams. */
    @Test
    fun aStopEndsTheStreams() {
        val e = engine().started()
        val (s, _) = e.dialer!!.open(Protocol.hello("control", "test"))
        val ended = CountDownLatch(1)
        thread(isDaemon = true) {
            runCatching { while (s.input.read() >= 0) Unit }
            ended.countDown()
        }
        e.forceStop()
        assertTrue("the stream ended", ended.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertNull(e.dialer)
    }

    /** Stop on an engine mid-connect: Stopped at once, and the connect's late end changes nothing. */
    @Test
    fun aStopDuringAConnectStaysStopped() {
        fixture.sshd.freezeListener(true)
        try {
            val e = engine(timeoutMs = SHORT_TIMEOUT_MS)
            e.start(settings, ConsoleLog())
            assertEquals(VmState.Starting, e.state.value)
            e.forceStop()
            assertEquals(VmState.Stopped, e.state.value)
            fixture.sshd.freezeListener(false)
            Thread.sleep(2L * SHORT_TIMEOUT_MS)
            assertEquals(VmState.Stopped, e.state.value)
            assertNull(e.dialer)
        } finally {
            fixture.sshd.freezeListener(false)
        }
    }

    /** A hung machine: close returns and wakes its reader though the machine will never answer, and Stop still stops. */
    @Test
    fun closeDoesNotWaitOnAHungMachine() {
        val e = engine().started()
        val (s, _) = e.dialer!!.open(Protocol.hello("control", "test"))
        val ended = CountDownLatch(1)
        thread(isDaemon = true) {
            runCatching { while (s.input.read() >= 0) Unit }
            ended.countDown()
        }
        fixture.sshd.freezeConnections(true)
        try {
            val closer = CountDownLatch(1)
            thread(isDaemon = true) {
                s.close()
                closer.countDown()
            }
            assertTrue("close returned", closer.await(FROZEN_MS, TimeUnit.MILLISECONDS))
            assertTrue("the reader woke, the connection still up", ended.await(FROZEN_MS, TimeUnit.MILLISECONDS))
            val stopped = CountDownLatch(1)
            thread(isDaemon = true) {
                e.forceStop()
                stopped.countDown()
            }
            assertTrue("stop returned", stopped.await(FROZEN_MS, TimeUnit.MILLISECONDS))
            assertEquals(VmState.Stopped, e.state.value)
        } finally {
            fixture.sshd.freezeConnections(false)
        }
    }

    /**
     * Data still crossing a closed stream must not kill the connection, which sshj does
     * for data on a stream at EOF: the other streams, and new ones, carry on.
     */
    @Test
    fun closingAStreamMidTransferLeavesTheOthersAlone() = runBlocking {
        val files = File(fixture.sshd.dir, "big").apply { mkdirs() }
        File(files, "big.bin").writeBytes(ByteArray(BIG_FILE) { (it % 251).toByte() })
        RealAgent("""{"shell":"/bin/sh", "filesRoot":"${files.path}", "terminal":{"profiles":[{"name":"shell"}]}}""", unix = true).use { agent ->
            val dialer = running(fixture.record.copy(socketPath = agent.socket.path))
            val ctl = ControlChannel(scope, "test")
            ctl.start(dialer)
            val up = ctl.awaitUp()
            repeat(TRANSFERS) {
                val read = GuestFiles(dialer, "test").read("big.bin")
                read.read(ByteArray(1024))
                read.close()
            }
            assertTrue(ctl.request("ping"))
            assertEquals("the same connection", up.connection, (ctl.link.value as ControlChannel.Link.Up).connection)
            assertEquals(BIG_FILE, GuestFiles(dialer, "test").read("big.bin").use { it.readBytes().size })
            ctl.stop()
        }
    }

    /** D34's reason for sshj: a stream the app doesn't read waits on its own window, and the others carry on. */
    @Test
    fun anUnreadStreamStallsNothingElse() = runBlocking {
        val files = File(fixture.sshd.dir, "unread").apply { mkdirs() }
        File(files, "big.bin").writeBytes(ByteArray(BIG_FILE) { (it % 251).toByte() })
        RealAgent("""{"shell":"/bin/sh", "filesRoot":"${files.path}", "terminal":{"profiles":[{"name":"shell"}]}}""", unix = true).use { agent ->
            val dialer = running(fixture.record.copy(socketPath = agent.socket.path))
            val unread = GuestFiles(dialer, "test").read("big.bin")
            val ctl = ControlChannel(scope, "test")
            ctl.start(dialer)
            ctl.awaitUp()
            repeat(3) { assertTrue(ctl.request("ping")) }
            assertEquals(BIG_FILE, unread.use { it.readBytes().size })
            ctl.stop()
        }
    }

    /** A program that stops reading: its stream's writer just waits, past sshj's timeout, and nothing else does. */
    @Test
    fun aStalledWriterStallsNothingElseAndCloseFreesIt() = runBlocking {
        val sink = ServerSocket(0)
        val hostPort = ServerSocket(0).use { it.localPort }
        RealAgent(
            """
            {"shell":"/bin/sh", "forwards":[{"name":"sink","guestPort":${sink.localPort},"hostPort":$hostPort}],
             "terminal":{"profiles":[{"name":"shell"}]}}
            """.trimIndent(),
            unix = true
        ).use { agent ->
            val dialer = running(fixture.record.copy(socketPath = agent.socket.path), SHORT_TIMEOUT_MS)
            val ctl = ControlChannel(scope, "test")
            ctl.start(dialer)
            ctl.awaitUp()
            val hello = Protocol.hello("forward", "test").put("port", sink.localPort)
            val (s, _) = dialer.open(hello)
            val failed = CountDownLatch(1)
            val written = java.util.concurrent.atomic.AtomicLong()
            thread(isDaemon = true) {
                val chunk = ByteArray(1 shl 16)
                try {
                    while (true) {
                        s.output.write(chunk)
                        written.addAndGet(chunk.size.toLong())
                    }
                } catch (_: IOException) {
                    failed.countDown()
                }
            }
            // Nothing reads the sink, so the write stops once the buffers on the way are full.
            var last = -1L
            await("the writer to stall") {
                val now = written.get()
                val stalled = now == last && now > 0
                last = now
                Thread.sleep(STALL_MS)
                stalled
            }
            repeat(3) { assertTrue(ctl.request("ping")) }
            // Only a wait shows sshj's window timeout didn't fire.
            assertFalse("still waiting, not failed", failed.await(3L * SHORT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            s.close()
            assertTrue("close freed the writer", failed.await(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            assertTrue(ctl.request("ping"))
            ctl.stop()
            sink.close()
        }
    }

    /** A record with no socket path finds the agent in the user's runtime directory, as a real remote's does. */
    @Test
    fun aBlankSocketPathAsksTheMachine() = blankSocketPathAsks(fixture.identity.publicLine)

    /** The line the app has its user copy is all a machine needs: a login, the question and the socket forward. */
    @Test
    fun theCopiedLineIsEnoughOfALogin() {
        assertTrue(fixture.identity.authorizedLine, fixture.identity.authorizedLine.endsWith(fixture.identity.publicLine))
        blankSocketPathAsks(fixture.identity.authorizedLine)
    }

    private fun blankSocketPathAsks(authorized: String) = runBlocking {
        val runtime = Files.createTempDirectory("pn-run").toFile()
        val sshd = TestSshd()
        try {
            sshd.authorize(authorized)
            sshd.start(runtime)
            File(runtime, "pocketnix").mkdirs()
            val forwarded = ProcessBuilder(
                System.getenv("POCKETNIX_AGENT"),
                "--config",
                File(fixture.agent.dir, "agent.json").path,
                "--listen",
                "unix:${File(runtime, "pocketnix/agent.sock")}",
                "--no-power",
                "--guest-socket",
                File(runtime, "guest.sock").path
            ).redirectErrorStream(true).redirectOutput(File(runtime, "agent.log")).start()
            try {
                await("the agent's socket") { File(runtime, "pocketnix/agent.sock").exists() }
                val dialer = running(fixture.record.copy(port = sshd.port, hostKey = sshd.fingerprint(), socketPath = ""))
                val (s, hello) = dialer.open(Protocol.hello("control", "test"))
                s.close()
                assertEquals("hello", hello.getString("type"))
            } finally {
                forwarded.destroy()
                forwarded.waitFor(5, TimeUnit.SECONDS)
            }
        } finally {
            sshd.close()
            runtime.deleteRecursively()
        }
    }

    @Test
    fun anUnauthorizedKeyFailsAndSaysWhy() {
        val other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val e = engine(keys = SshKeys { SshIdentity(other, "test") }).started()
        assertTrue(e.state.value is VmState.Failed)
        assertTrue((e.state.value as VmState.Failed).message, (e.state.value as VmState.Failed).message.contains("authorized_keys"))
        assertNull(e.refusedHostKey.value)
    }

    /** The Keystore's fallback key type logs in the same way. */
    @Test
    fun anEcdsaKeyLogsIn() {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val identity = SshIdentity(pair, "test-ecdsa")
        assertTrue(identity.publicLine, identity.publicLine.startsWith("ecdsa-sha2-nistp256 "))
        fixture.sshd.authorize(identity.publicLine)
        assertEquals(VmState.Running, engine(keys = SshKeys { identity }).started().state.value)
    }

    /** B3: after a whole session, the private key is in no log and not in the dump. */
    @Test
    fun thePrivateKeyReachesNoLogAndNotTheDump() = runBlocking {
        val captured = ByteArrayOutputStream()
        val out = System.out
        val err = System.err
        val tee = PrintStream(captured, true)
        System.setOut(tee)
        System.setErr(tee)
        val dump: String
        try {
            val e = engine().started()
            val ctl = ControlChannel(scope, "test")
            ctl.start(e.dialer!!)
            ctl.awaitUp()
            ctl.stop()
            dump = sshKeyLine(fixture.keys) + "\n" + e.state.value + "\n" + e.refusedHostKey.value
            e.forceStop()
        } finally {
            System.setOut(out)
            System.setErr(err)
        }
        val logs = captured.toString() + dump + fixture.sshd.log.readText() + File(fixture.agent.dir, "agent.log").readText()
        val pkcs8 = fixture.keyPair.private.encoded
        val secrets = listOf(
            "PRIVATE KEY",
            Base64.getEncoder().encodeToString(pkcs8),
            // The seed alone: PKCS#8's last 32 bytes.
            Base64.getEncoder().encodeToString(pkcs8.copyOfRange(pkcs8.size - 32, pkcs8.size))
        )
        for (s in secrets) assertFalse("found '${s.take(12)}…'", logs.contains(s))
        assertTrue("the dump names the mechanism", dump.contains("key=test"))
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val POLL_MS = 20L
        const val FROZEN_MS = 5_000L
        const val STALL_MS = 500L
        const val SHORT_TIMEOUT_MS = 1_000
        const val BIG_FILE = 8 shl 20
        const val TRANSFERS = 5
    }
}
