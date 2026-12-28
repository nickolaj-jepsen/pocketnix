package dev.nickolaj.pocketnix.agent

import android.content.ContextWrapper
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.files.ClipSnapshot
import dev.nickolaj.pocketnix.files.GuestCopy
import dev.nickolaj.pocketnix.forward.PortForwards
import dev.nickolaj.pocketnix.forward.UdpForwarder
import dev.nickolaj.pocketnix.notify.GuestNotification
import dev.nickolaj.pocketnix.terminal.FontCache
import dev.nickolaj.pocketnix.terminal.PtyBackend
import dev.nickolaj.pocketnix.terminal.PtyEnd
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.TabSession
import dev.nickolaj.pocketnix.terminal.Tabs
import dev.nickolaj.pocketnix.terminal.TerminalBackend
import dev.nickolaj.pocketnix.terminal.TerminalEngine
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.TerminalModel
import dev.nickolaj.pocketnix.terminal.backend
import dev.nickolaj.pocketnix.terminal.termux.TermuxEngine
import dev.nickolaj.pocketnix.terminal.termux.TermuxModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The app's agent code against the real Go agent over TCP. Opt-in through
 * POCKETNIX_AGENT, the agent binary, which `nix run .#gradle` sets.
 */
class AgentIntegrationTest {
    private lateinit var agent: RealAgent
    private val dir get() = agent.dir
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dialer get() = agent.dialer

    private fun freePort() = ServerSocket(0).use { it.localPort }
    private fun freeUdpPort() = DatagramSocket(0).use { it.localPort }

    private lateinit var echo: ServerSocket
    private lateinit var udpEcho: DatagramSocket

    @Before
    fun startAgent() {
        echo = ServerSocket(0)
        Thread {
            while (true) {
                val c = runCatching { echo.accept() }.getOrNull() ?: break
                Thread { c.use { s -> s.getOutputStream().write("echo:".toByteArray() + s.getInputStream().readBytes()) } }.start()
            }
        }.apply { isDaemon = true }.start()
        udpEcho = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        Thread {
            val buf = ByteArray(65535)
            while (true) {
                val p = DatagramPacket(buf, buf.size)
                runCatching { udpEcho.receive(p) }.getOrNull() ?: break
                val reply = "echo:".toByteArray() + p.data.copyOfRange(0, p.length)
                runCatching { udpEcho.send(DatagramPacket(reply, reply.size, p.socketAddress)) }
            }
        }.apply { isDaemon = true }.start()
        agent = RealAgent { dir ->
            File(dir, "history").writeText("ls\nmake\n")
            """
            {"shell":"/bin/sh", "history":"${File(dir, "history").path}",
             "filesRoot":"${File(dir, "files").apply { mkdirs() }.path}", "share":{"directory":"${File(dir, "inbox").path}"},
             "forwards":[{"name":"echo","guestPort":${echo.localPort},"hostPort":${freePort()}},
               {"name":"uecho","guestPort":${udpEcho.localPort},"hostPort":${freeUdpPort()},"protocol":"udp"}],
             "terminal":{"profiles":[{"name":"shell"},
               {"name":"exit4","command":"echo hi; exit 4"},
               {"name":"size","command":"while read l; do stty size; done"}],
               "theme":{"colors":{"background":"#123456"}}},
             "jobs":[{"name":"backup","unit":"restic.service","conditions":["charging","unmetered"],"minInterval":"24h","maxRuntime":"90m"}]}
            """.trimIndent()
        }
    }

    @After
    fun stop() {
        scope.cancel()
        if (::agent.isInitialized) agent.close()
        if (::echo.isInitialized) echo.close()
        if (::udpEcho.isInitialized) udpEcho.close()
    }

    @Test
    fun controlChannelDeliversTheConfig() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        ctl.start(dialer)
        val cfg = withTimeout(10_000) { ctl.config.filterNotNull().first() }
        assertEquals("#123456", cfg.theme.colors["background"])
        assertEquals("shell", cfg.defaultProfile)
        assertEquals("echo hi; exit 4", cfg.profiles.single { it.name == "exit4" }.command)
        assertEquals(listOf(GuestJob("backup", charging = true, unmetered = true, intervalMs = 86_400_000, limitMs = 5_400_000)), cfg.jobs)
        assertTrue(ctl.request("ping"))
        // The agent runs with --no-power: poweroff is refused, and request says so.
        assertEquals(false, ctl.request("poweroff"))
        ctl.stop()
    }

    @Test
    fun updateStateAndHistory() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        ctl.start(dialer)
        val u = withTimeout(10_000) { ctl.updates.filterNotNull().first() }
        assertEquals("idle", u.state)
        assertEquals(emptyList<String>(), u.sources)
        // No source configured: refused as disabled.
        val refused = runCatching { ctl.call(JSONObject().put("type", "update-check")) }.exceptionOrNull()
        assertEquals("$refused", Wire.CODE_DISABLED, (refused as? AgentException)?.code)
        val h = ctl.call(JSONObject().put("type", "history"))
        assertEquals(listOf("make", "ls"), (0 until h.getJSONArray("entries").length()).map { h.getJSONArray("entries").getString(it) })
        // An updates refresh answers outside the requests, so the next request still pairs with its reply.
        ctl.refreshUpdates()
        assertTrue(ctl.request("ping"))
        ctl.stop()
    }

    @Test
    fun fileProviderAndShares() {
        val files = GuestFiles(dialer, "test")
        files.write("notes.txt", 5).use { it.write("hello".toByteArray()) }
        assertEquals("hello", files.read("notes.txt").use { it.readBytes().decodeToString() })
        assertEquals("hello", File(dir, "files/notes.txt").readText())
        val made = files.create("", "notes.txt", isDir = false)
        assertEquals("notes (1).txt", made.name)
        val dir2 = files.create("", "sub", isDir = true)
        assertTrue(dir2.dir)
        assertEquals("moved.txt", files.rename("notes (1).txt", "moved.txt").path)
        assertEquals(listOf("moved.txt", "notes.txt", "sub"), files.list("").map { it.name }.sorted())
        files.delete("sub")
        assertEquals(listOf("moved.txt", "notes.txt"), files.list("").map { it.name }.sorted())
        assertTrue(runCatching { files.read("../agent.json") }.exceptionOrNull() is AgentException)

        val landed = files.share("photo.jpg", 4, "JPEG".byteInputStream())
        assertEquals(File(dir, "inbox/photo.jpg").path, landed)
        assertEquals("JPEG", File(landed).readText())
    }

    @Test
    fun rangedFileAccess() {
        val files = GuestFiles(dialer, "test")
        val big = ByteArray(700_000) { (it % 251).toByte() }
        File(dir, "files/big.bin").writeBytes(big)

        // Page-sized reads, as a proxy fd asks, across the read-ahead's edges.
        files.openRanged("big.bin", "r")!!.use { f ->
            assertEquals(big.size.toLong(), f.size)
            val out = ByteArrayOutputStream()
            val page = ByteArray(4096)
            var at = 0L
            while (true) {
                val n = f.read(at, page, 0, page.size)
                if (n == 0) break
                out.write(page, 0, n)
                at += n
            }
            assertTrue(out.toByteArray().contentEquals(big))
            assertEquals(0, f.read(big.size + 10L, page, 0, page.size))
        }

        // "rw" edits in place; others see the old file until the commit.
        File(dir, "files/notes.txt").writeText("hello world")
        val rw = files.openRanged("notes.txt", "rw")!!
        rw.write(6, "WORLD".toByteArray(), 0, 5)
        val back = ByteArray(32)
        assertEquals("hello WORLD", String(back, 0, rw.read(0, back, 0, back.size)))
        rw.sync()
        assertEquals("hello world", File(dir, "files/notes.txt").readText())
        rw.commit()
        assertEquals("hello WORLD", File(dir, "files/notes.txt").readText())

        // An open that's closed without a commit changes nothing.
        files.openRanged("notes.txt", "w")!!.apply { write(0, "gone".toByteArray(), 0, 4) }.close()
        assertEquals("hello WORLD", File(dir, "files/notes.txt").readText())

        // "wa" appends whatever offset the writer is at.
        files.openRanged("notes.txt", "wa")!!.apply { write(0, "!".toByteArray(), 0, 1) }.commit()
        assertEquals("hello WORLD!", File(dir, "files/notes.txt").readText())

        // Refusals are AgentException; an agent without ranged access says so in a way open() recognizes.
        assertTrue(runCatching { files.openRanged("../agent.json", "r") }.exceptionOrNull() is AgentException)
        val unknown = runCatching { dialer.open(Protocol.hello("file", "test") { put("op", "bogus") }) }.exceptionOrNull()
        assertEquals("$unknown", Wire.CODE_UNKNOWN_OP, (unknown as? AgentException)?.code)
    }

    @Test
    fun guestEventsReachTheApp() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        ctl.start(dialer)
        withTimeout(10_000) { ctl.updates.filterNotNull().first() }
        val event = scope.async(start = CoroutineStart.UNDISPATCHED) { withTimeout(10_000) { ctl.events.first { it.getString("type") == Wire.TYPE_NOTIFY } } }
        val reply = guest("""{"type":"notify","title":"make","body":"done"}""")
        assertTrue(reply, JSONObject(reply).optInt("id") > 0)
        val ev = event.await()
        assertEquals(listOf("notify", "make", "done"), listOf(ev.getString("type"), ev.getString("title"), ev.getString("body")))
        // Android's clipboard reaches a guest paste.
        ctl.call(JSONObject().put("type", "set-clipboard").put("text", "from android"))
        assertEquals("from android", JSONObject(guest("""{"type":"paste"}""")).getString("text"))
        ctl.stop()
    }

    @Test
    fun aSensitiveGuestCopyReachesTheAppMarked() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        ctl.start(dialer)
        withTimeout(10_000) { ctl.updates.filterNotNull().first() }
        val events = scope.async(start = CoroutineStart.UNDISPATCHED) { withTimeout(10_000) { ctl.events.filter { it.getString("type") == Wire.TYPE_GUEST_CLIPBOARD }.take(2).toList() } }
        guest("""{"type":"copy","text":"plain"}""")
        guest("""{"type":"copy","text":"hunter2","sensitive":true}""")
        assertEquals(listOf(GuestCopy("plain", false), GuestCopy("hunter2", true)), events.await().map(GuestCopy::parse))
        ctl.stop()
    }

    @Test
    fun aSensitiveAndroidClipReachesTheGuestMarked() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        ctl.start(dialer)
        withTimeout(10_000) { ctl.updates.filterNotNull().first() }
        ctl.call(ClipSnapshot("hunter2", listOf("text/plain"), 1, sensitive = true).request())
        val (_, ev) = guestLines("""{"type":"subscribe-clipboard"}""", 2).map(::JSONObject)
        assertEquals("hunter2", ev.getString("text"))
        assertTrue("$ev", ev.optBoolean("sensitive") && ev.optBoolean("android"))
        ctl.stop()
    }

    @Test
    fun aGuestPickGetsTheAppsFiles() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        ctl.start(dialer)
        withTimeout(10_000) { ctl.updates.filterNotNull().first() }
        val event = scope.async(start = CoroutineStart.UNDISPATCHED) { withTimeout(10_000) { ctl.events.first { it.getString("type") == Wire.TYPE_PICK } } }
        val reply = scope.async { guest("""{"type":"pick","types":["image/*"]}""") }
        val ev = event.await()
        assertEquals("pick", ev.getString("type"))
        val ref = ev.getString("ref")
        val landed = GuestFiles(dialer, "test").share("cat.jpg", 4, "JPEG".byteInputStream(), ref)
        ctl.call(JSONObject().put("type", "guest-done").put("ref", ref))
        val paths = JSONObject(reply.await()).getJSONArray("paths")
        assertEquals(landed, paths.getString(0))
        assertEquals("JPEG", File(landed).readText())
        // Android's clipboard types reach the guest; its bytes stay put until a paste asks.
        ctl.call(JSONObject().put("type", "set-clipboard").put("text", "").put("types", JSONArray(listOf("image/png"))))
        assertEquals("image/png", JSONObject(guest("""{"type":"clipboard-types"}""")).getJSONArray("types").getString(0))
        ctl.stop()
    }

    @Test
    fun aQuestionIsAnsweredThroughTheRealAgent() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        // Subscribed first: the open questions come on connect too.
        val open = Channel<List<GuestNotification>>(Channel.UNLIMITED)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ctl.events.filter { it.getString("type") == Wire.TYPE_ASKS }.collect { ev ->
                val asks = ev.getJSONArray("asks")
                open.send((0 until asks.length()).map { GuestNotification.parse(asks.getJSONObject(it))!! })
            }
        }
        ctl.start(dialer)
        withTimeout(10_000) {
            assertEquals("none open on connect", emptyList<GuestNotification>(), open.receive())
            val reply = scope.async { guest("""{"type":"ask","title":"Deploy?","body":"to prod","actions":[{"key":"yes","label":"Yes","auth":true},{"key":"no","label":"No"}]}""") }
            val q = open.receive().single()
            assertEquals(listOf("Deploy?", "to prod", "critical"), listOf(q.title, q.body, q.urgency))
            assertEquals(listOf("yes" to "Yes", "no" to "No"), q.buttons)
            assertEquals(setOf("yes"), q.auth)
            ctl.call(JSONObject().put("type", Wire.TYPE_NOTIFY_ACTION).put("notification", q.id).put("key", "yes"))
            assertEquals("yes", JSONObject(reply.await()).getString("text"))
            assertEquals("the answered one is withdrawn", emptyList<GuestNotification>(), open.receive())
        }
        ctl.stop()
    }

    /** A phone on another guest: the machine's notifications reach it, and it's no app to open anything with. */
    @Test
    fun aWatchCarriesTheRealAgentsNotifications() = runBlocking {
        val watch = ControlChannel(scope, "test", stream = Wire.STREAM_WATCH)
        val pushed = Channel<JSONObject>(Channel.UNLIMITED)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { watch.events.collect(pushed::send) }
        watch.start(dialer)
        withTimeout(10_000) {
            assertEquals("the open questions, on connect", Wire.TYPE_ASKS, pushed.receive().getString("type"))
            val up = watch.link.value as ControlChannel.Link.Up
            assertTrue(up.serves(Wire.FEATURE_WATCH))

            val notified = scope.async { guest("""{"type":"notify","title":"make","body":"done","actions":[{"key":"ok","label":"OK"}]}""") }
            val n = GuestNotification.parse(pushed.receive())!!
            assertEquals(listOf("make", "done"), listOf(n.title, n.body))
            assertEquals(n.id, JSONObject(notified.await()).getLong("id"))
            // An answer the agent takes, and the sessions it lists.
            watch.call(JSONObject().put("type", Wire.TYPE_NOTIFY_ACTION).put("notification", n.id).put("key", "ok"))
            assertEquals(0, watch.call(JSONObject().put("type", Wire.TYPE_SESSIONS)).getJSONArray("sessions").length())
            assertEquals("unavailable", JSONObject(guest("""{"type":"open","url":"https://example.org"}""")).getString("code"))
        }
        watch.stop()
    }

    /** One request on the agent's guest socket, as pocketnix-guest sends it. */
    private fun guest(line: String): String = guestLines(line, 1).single()

    /** The first [count] lines the agent sends for a guest request [line]. */
    private fun guestLines(line: String, count: Int): List<String> {
        SocketChannel.open(UnixDomainSocketAddress.of(File(dir, "guest.sock").path)).use { ch ->
            ch.write(ByteBuffer.wrap("$line\n".toByteArray()))
            val buf = ByteBuffer.allocate(4096)
            val out = StringBuilder()
            while (out.count { it == '\n' } < count) {
                buf.clear()
                if (ch.read(buf) < 0) break
                out.append(String(buf.array(), 0, buf.position()))
            }
            return out.lines().filter { it.isNotBlank() }.take(count)
        }
    }

    private class Recorder : TerminalBackend.Sink {
        val out = ByteArrayOutputStream()
        val done = CountDownLatch(1)

        @Volatile var status: Int? = null

        @Volatile var reason: String? = null

        override fun onOutput(data: ByteArray, offset: Int, count: Int): Boolean {
            synchronized(out) { out.write(data, offset, count) }
            return true
        }

        override fun onExit(status: Int?, reason: String?) {
            this.status = status
            this.reason = reason
            done.countDown()
        }

        fun text() = synchronized(out) { out.toString(Charsets.UTF_8.name()) }

        fun awaitText(want: String) {
            val deadline = System.currentTimeMillis() + 10_000
            while (!text().contains(want)) {
                check(System.currentTimeMillis() < deadline) { "no '$want' in '${text()}'" }
                Thread.sleep(20)
            }
        }
    }

    @Test
    fun ptySessionReportsItsExitStatus() {
        val sink = Recorder()
        PtyBackend(dialer, "exit4", "test").start(80, 24, 10, 20, sink)
        assertTrue(sink.done.await(10, TimeUnit.SECONDS))
        assertEquals(4, sink.status)
        assertTrue(sink.text(), sink.text().contains("hi"))
    }

    @Test
    fun ptySessionFollowsResizes() {
        val sink = Recorder()
        val pty = PtyBackend(dialer, "size", "test")
        pty.start(80, 24, 10, 20, sink)
        pty.write("\r".toByteArray(), 0, 1)
        sink.awaitText("24 80")
        pty.resize(132, 50, 10, 20)
        // The resize goes out on its own thread; the next line must come after it.
        val deadline = System.currentTimeMillis() + 10_000
        while (!sink.text().contains("50 132")) {
            check(System.currentTimeMillis() < deadline) { "no '50 132' in '${sink.text()}'" }
            pty.write("\r".toByteArray(), 0, 1)
            Thread.sleep(50)
        }
        pty.close()
        assertTrue(sink.done.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun aDroppedPtySessionReattachesWithWhatItMissed() {
        val goOn = File(dir, "go")
        val printed = File(dir, "printed")
        val first = Recorder()
        var end: PtyEnd? = null
        val dropped = PtyBackend(dialer, "shell", "test", "echo started; until [ -e $goOn ]; do sleep 0.05; done; echo missed-output; touch $printed; exec cat") { end = it }
        dropped.start(80, 24, 10, 20, first)
        first.awaitText("started")
        dropped.disconnect()
        assertTrue(first.done.await(10, TimeUnit.SECONDS))
        assertEquals(PtyEnd.Lost(kept = true), end)
        goOn.createNewFile()
        val deadline = System.currentTimeMillis() + 10_000
        while (!printed.exists()) {
            check(System.currentTimeMillis() < deadline) { "the detached session printed nothing" }
            Thread.sleep(20)
        }

        val sink = Recorder()
        val pty = PtyBackend(dialer, "shell", "test", reattach = dropped.agentTab, offset = dropped.received)
        pty.start(80, 24, 10, 20, sink)
        pty.write("live-input\r".toByteArray(), 0, "live-input\r".length)
        sink.awaitText("live-input")
        val text = sink.text()
        assertEquals(text, 1, Regex("missed-output").findAll(text).count())
        assertTrue(text, "started" !in text)
        pty.close()
        assertTrue(sink.done.await(10, TimeUnit.SECONDS))
    }

    /**
     * The line of the lost link stands on a full-screen program's screen and below a shell's prompt, and only they can draw
     * again. Most do so, as this one, only for a size other than the one they had.
     */
    @Test
    fun aProgramDrawsAnewAfterEveryReattach() {
        val first = Recorder()
        val program = "old=$(stty size); trap 's=$(stty size); [ \"\$s\" = \"\$old\" ] || echo drawn \$s; old=\$s' WINCH; echo started; while :; do sleep 1 & wait $!; done"
        var pty = PtyBackend(dialer, "shell", "test", program)
        pty.start(80, 24, 10, 20, first)
        first.awaitText("started")
        repeat(3) {
            pty.disconnect()
            pty = PtyBackend(dialer, "shell", "test", reattach = pty.agentTab, offset = pty.received)
            val sink = Recorder()
            pty.start(80, 24, 10, 20, sink)
            sink.awaitText("drawn 24 80")
        }
        pty.close()
    }

    @Test
    fun unknownProfileIsReported() {
        val sink = Recorder()
        PtyBackend(dialer, "nope", "test").start(80, 24, 10, 20, sink)
        assertTrue(sink.done.await(10, TimeUnit.SECONDS))
        assertTrue(sink.reason.orEmpty(), sink.reason.orEmpty().contains("unknown profile"))
    }

    @Test
    fun portForwardReachesTheGuestPort() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        ctl.start(dialer)
        val cfg = withTimeout(10_000) { ctl.config.filterNotNull().first() }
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
        }
    }

    /** Sends [msg] from [client] to the phone-side [port] and returns the reply, or null if none came. */
    private fun roundTrip(client: DatagramSocket, port: Int, msg: String): String? {
        val out = msg.toByteArray()
        client.send(DatagramPacket(out, out.size, InetAddress.getByName("127.0.0.1"), port))
        val p = DatagramPacket(ByteArray(65535), 65535)
        return try {
            client.receive(p)
            String(p.data, 0, p.length)
        } catch (_: SocketTimeoutException) {
            null
        }
    }

    private fun udpClient() = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }

    @Test
    fun udpForwardRelaysEachClientsDatagrams() = runBlocking {
        val ctl = ControlChannel(scope, "test")
        ctl.start(dialer)
        val cfg = withTimeout(10_000) { ctl.config.filterNotNull().first() }
        val f = cfg.forwards.single { it.name == "uecho" }
        val forwards = PortForwards("test")
        assertEquals(emptyList<String>(), forwards.apply(cfg.forwards, dialer))
        try {
            udpClient().use { a ->
                udpClient().use { b ->
                    // Two client addresses are two flows; each reply goes back to its sender.
                    assertEquals("echo:from-a", roundTrip(a, f.hostPort, "from-a"))
                    assertEquals("echo:from-b", roundTrip(b, f.hostPort, "from-b"))
                    val big = "x".repeat(60_000)
                    assertEquals("echo:$big", roundTrip(a, f.hostPort, big))
                    assertEquals("echo:", roundTrip(b, f.hostPort, ""))
                }
            }
        } finally {
            forwards.apply(emptyList(), null)
            ctl.stop()
        }
    }

    @Test
    fun udpFlowsAreCappedAndReaped() {
        val f = Forward("uecho", udpEcho.localPort, freeUdpPort(), lan = false, udp = true)
        val fw = UdpForwarder(f, dialer, "test", idleMs = 400, maxFlows = 1)
        try {
            udpClient().use { a ->
                udpClient().use { b ->
                    assertEquals("echo:1", roundTrip(a, f.hostPort, "1"))
                    // A second address past the cap is dropped, not queued.
                    b.soTimeout = 1_000
                    assertEquals(null, roundTrip(b, f.hostPort, "2"))
                    // Once a's flow idles out, b gets the slot.
                    val deadline = System.currentTimeMillis() + 10_000
                    while (fw.flowCount > 0) {
                        check(System.currentTimeMillis() < deadline) { "a's flow never idled out" }
                        Thread.sleep(10)
                    }
                    b.soTimeout = 5_000
                    assertEquals("echo:3", roundTrip(b, f.hostPort, "3"))
                }
            }
        } finally {
            fw.close()
        }
    }

    /** What one tab's model was told, in order: "out:<text>" and "exit:<reason>". */
    private class Events(val list: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())) {
        /** Takes in what the model's backend delivered, which the stub main looper never does; set once the model exists. */
        @Volatile var drain: () -> Unit = {}

        fun text() = synchronized(list) { list.filter { it.startsWith("out:") }.joinToString("") { it.removePrefix("out:") } }
        fun has(event: String) = synchronized(list) { event in list }
        fun exits() = synchronized(list) { list.filter { it.startsWith("exit:") } }
    }

    /** Termux's engine, with each model's [Events]. */
    private class Recording(private val models: MutableList<Events>) : TerminalEngine by TermuxEngine {
        override fun model(backend: TerminalBackend, scrollbackRows: Int, version: String): TerminalModel {
            val events = Events().also { synchronized(models) { models += it } }
            val inner = TermuxEngine.model(tapped(backend, events), scrollbackRows, version)
            events.drain = { (inner as TermuxModel).drainOutput() }
            return object : TerminalModel by inner {
                override fun resume(backend: TerminalBackend) = inner.resume(tapped(backend, events))
            }
        }

        private fun tapped(backend: TerminalBackend, events: Events) = object : TerminalBackend by backend {
            override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) = backend.start(
                columns,
                rows,
                cellWidthPixels,
                cellHeightPixels,
                object : TerminalBackend.Sink {
                    override fun onOutput(data: ByteArray, offset: Int, count: Int): Boolean {
                        events.list += "out:" + String(data, offset, count)
                        return sink.onOutput(data, offset, count)
                    }

                    override fun onReplay(data: ByteArray, offset: Int, count: Int): Boolean {
                        events.list += "out:" + String(data, offset, count)
                        return sink.onReplay(data, offset, count)
                    }

                    override fun onExit(status: Int?, reason: String?) {
                        events.list += "exit:$reason"
                        sink.onExit(status, reason)
                    }
                }
            )
        }
    }

    /** An app on [agent]: its terminal feature on its own control link, and what each of its tabs' models was told. */
    private inner class App : AutoCloseable {
        val harness = FeatureHarness()
        val models = mutableListOf<Events>()
        val terminal = TerminalFeature(
            Tabs(ContextWrapper(null), ConsoleLog().backend(), "test", tabEngine = { Recording(models) }),
            FontCache(File(dir, "fonts").apply { mkdirs() }, "test"),
            harness.control,
            { dialer.takeIf { harness.running.value } },
            "test",
            { null },
            {}
        )

        @Volatile private var closed = false

        fun start() {
            harness.start(dialer, listOf(terminal))
            // What the main looper does for a model.
            Thread {
                while (!closed) {
                    runCatching { harness.onHost { synchronized(models) { models.toList() }.forEach { it.drain() } } }
                    Thread.sleep(10)
                }
            }.apply { isDaemon = true }.start()
        }

        fun ptyTabs(): List<Tab> = harness.onHost { terminal.tabs.all().filter { it.kind is Tab.Kind.Pty } }

        override fun close() {
            closed = true
            harness.close()
        }
    }

    private fun await(what: String, detail: () -> String = { "" }, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what: ${detail()}" }
            Thread.sleep(20)
        }
    }

    @Test
    fun aDroppedTabReattachesByItselfWhenTheLinkReturns() {
        val goOn = File(dir, "go")
        App().use { app ->
            app.start()
            await("the first tab") { app.ptyTabs().isNotEmpty() }
            val tab = app.ptyTabs().single()
            val events = app.models.single()
            app.harness.onHost { app.terminal.debugType(tab.id, "echo before-$((1+1)); until [ -e $goOn ]; do sleep 0.05; done; echo missed-$((3+4))", true) }
            await("the output before the drop") { "before-2" in events.text() }

            app.harness.stopGuest()
            await("the tab's end") { events.exits().isNotEmpty() && app.harness.onHost { !tab.model.running } }
            assertEquals(listOf("exit:" + PtyEnd.Lost(kept = true).text(TabSession.SOME_HOST)), events.exits())
            goOn.createNewFile()
            app.harness.running.value = true

            await("the missed output") { "missed-7" in events.text() }
            val text = events.text()
            assertEquals(text, 1, Regex("missed-7").findAll(text).count())
            assertEquals(text, 1, Regex("before-2").findAll(text).count())
            assertEquals("the same tab, not a new one", listOf(tab.id), app.ptyTabs().map { it.id })
            assertTrue(app.harness.onHost { tab.model.running })
            assertEquals("no new model", 1, app.models.size)
        }
    }

    @Test
    fun anAppWithNoTabsOpensOneForEachLiveSession() {
        val oldApp = App()
        val marker: String
        val session: String
        // What the session reads after a device-attributes query in its output: the old app's answer, then what's typed.
        val read = File(dir, "read")
        val readText = { runCatching { read.readText() }.getOrDefault("") }
        val answer = "\u001b[?64;1;2;4;6;9;15;18;21;22c"
        oldApp.use { app ->
            app.start()
            await("the first tab") { app.ptyTabs().isNotEmpty() }
            val tab = app.ptyTabs().single()
            app.harness.onHost { app.terminal.debugType(tab.id, "stty raw -echo; printf '\\033[c'; echo late-$((20+1)); exec cat > $read", true) }
            await("the marker") { "late-21" in app.models.single().text() }
            marker = "late-21"
            session = tab.agentId
            // Sent on the input thread: dropped before it reaches cat, it would be missing from what the session read.
            await("the old app's answer", readText) { readText() == answer }
            app.harness.onHost { app.terminal.tabs.disconnectAll() }
            await("the drop") { app.models.single().exits().isNotEmpty() }
        }

        App().use { app ->
            app.start()
            await("a tab for the session") { app.ptyTabs().isNotEmpty() && app.models.isNotEmpty() && marker in app.models.first().text() }
            val tab = app.ptyTabs().single()
            assertEquals(session, tab.agentId)
            assertEquals(1, Regex(marker).findAll(app.models.single().text()).count())
            app.harness.onHost { app.terminal.debugType(tab.id, "typed", false) }
            await("the typed input", readText) { readText().endsWith("typed") }
            assertEquals("the replayed query is not answered again", "${answer}typed", readText())
        }
    }

    @Test
    fun aSessionTheAgentNoLongerHasEndsWithTheReasonAndANewOneTakesItsTab() {
        App().use { app ->
            app.start()
            await("the first tab") { app.ptyTabs().isNotEmpty() }
            val tab = app.ptyTabs().single()
            val events = app.models.single()
            app.harness.onHost { app.terminal.debugType(tab.id, "echo ready-$((5+5))", true) }
            await("the shell") { "ready-10" in events.text() }
            val session = tab.agentId

            app.harness.stopGuest()
            await("the tab's end") { events.exits().isNotEmpty() && app.harness.onHost { !tab.model.running } }
            assertTrue(PtyBackend.closeKept(dialer, "test", session, 0))
            val ctl = app.harness.control
            await("the session's end in the agent") {
                runBlocking { ctl.call(JSONObject().put("type", Wire.TYPE_SESSIONS)) }.getJSONArray("sessions").let { a -> (0 until a.length()).none { a.getJSONObject(it).getString("tab") == session } }
            }
            app.harness.running.value = true

            await("the reason") { "exit:${PtyEnd.Gone.text(TabSession.SOME_HOST)}" in events.exits() }
            await("the new session") { tab.agentId !in listOf("", session) }
            assertEquals(listOf(tab), app.ptyTabs())
            app.harness.onHost { app.terminal.debugType(tab.id, "echo again-$((5+6))", true) }
            await("the new shell") { "again-11" in events.text() }
        }
    }
}
