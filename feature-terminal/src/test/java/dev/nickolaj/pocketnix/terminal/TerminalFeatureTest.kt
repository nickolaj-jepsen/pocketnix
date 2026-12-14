package dev.nickolaj.pocketnix.terminal

import android.content.ContextWrapper
import android.graphics.Typeface
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Refusal
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.engine.ConsoleLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** [TerminalFeature] opens tabs on their own pty streams and applies the module's theme. */
class TerminalFeatureTest {
    private val harness = FeatureHarness()
    private val agents = mutableListOf<FakeAgent>()
    private val cache = Files.createTempDirectory("terminal-feature").toFile()
    private val saved = LinkedBlockingQueue<Map<String, String>>()

    @After
    fun tearDown() {
        harness.close()
        agents.forEach { it.close() }
        cache.deleteRecursively()
    }

    /**
     * Counts its attaches and detaches; listed after the terminal, it attaches
     * after the terminal and detaches before it, and [configSeen] counts the
     * attaches whose collector saw a config, after the terminal's did.
     */
    private class Attaches : Feature {
        override val id = "attaches"
        val count = AtomicInteger()
        val detaches = AtomicInteger()
        val configSeen = AtomicInteger()
        override fun attach(host: FeatureHost, scope: CoroutineScope) {
            count.incrementAndGet()
            scope.launch {
                host.control.config.first { it != null }
                configSeen.incrementAndGet()
            }
        }

        override fun detach(closeWindows: Boolean) {
            detaches.incrementAndGet()
        }
    }

    /**
     * A guest whose control stream pushes [config] and stays until [dropControl]
     * ends it, whose pty streams are recorded in [ptys] and write [output], and
     * whose font stream sends [font].
     */
    private inner class Guest(
        private val config: JSONObject = JSONObject().put("type", Wire.TYPE_CONFIG),
        private val output: String = "",
        private val font: ByteArray = ByteArray(0),
        features: Map<String, Int>? = Protocol.FEATURES,
        refuse: (JSONObject) -> Refusal? = { null }
    ) {
        /** The tab ids its sessions request lists as live. */
        @Volatile var live: List<String> = emptyList()

        /** The sessions request's whole answer, instead of [live]'s. */
        @Volatile var listing: JSONArray? = null
        val ptys = LinkedBlockingQueue<JSONObject>()

        /** The tab ids of the sessions a stream told to close. */
        val closes = LinkedBlockingQueue<String>()
        val typed = ByteArrayOutputStream()

        @Volatile private var drop = CountDownLatch(1)

        val agent = FakeAgent(
            refuse = refuse,
            features = features,
            answer = { hello ->
                when (hello.optString("stream")) {
                    Wire.STREAM_PTY -> mapOf("tab" to hello.optString("tab").ifEmpty { "agent-tab" })
                    Wire.STREAM_FONT -> mapOf("size" to font.size)
                    else -> emptyMap()
                }
            }
        ) { c -> serve(c) }.also { agents += it }

        val dialer: AgentDialer get() = agent.dialer

        private fun serve(c: FakeConn) {
            when (c.hello.optString("stream")) {
                Wire.STREAM_CONTROL -> {
                    c.send(config)
                    Thread {
                        while (true) {
                            val req = c.readJson() ?: break
                            if (req.optString("type") != Wire.TYPE_SESSIONS) continue
                            val sessions = listing ?: JSONArray(live.map { JSONObject().put("tab", it).put("profile", "shell").put("end", 0) })
                            c.send(JSONObject().put("type", Wire.TYPE_SESSIONS).put("id", req.getInt("id")).put("sessions", sessions))
                        }
                    }.apply { isDaemon = true }.start()
                    drop.await()
                }

                Wire.STREAM_PTY -> {
                    ptys.put(c.hello)
                    if (output.isNotEmpty()) Frames.write(c.output, Frames.DATA, output.toByteArray())
                    while (true) {
                        val f = Frames.read(c.input) ?: break
                        if (f.type == Frames.DATA) synchronized(typed) { typed.write(f.payload) }
                        if (f.type == Frames.CLOSE) closes.put(c.hello.optString("tab"))
                    }
                }

                Wire.STREAM_FONT -> {
                    c.output.write(font)
                    c.output.flush()
                }
            }
        }

        /** Ends the control stream, as an agent restart does; the channel dials again. */
        fun dropControl() {
            val old = drop
            drop = CountDownLatch(1)
            old.countDown()
        }

        fun typed(): String = synchronized(typed) { typed.toString(Charsets.UTF_8.name()) }

        fun nextPty(): JSONObject = checkNotNull(ptys.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "no pty stream" }
    }

    private fun feature(guest: Guest?, savedColors: Map<String, String>? = null, loadTypeface: (File) -> Typeface? = { null }) = TerminalFeature(
        Tabs(ContextWrapper(null), ConsoleLog().backend(), "test"),
        FontCache(cache, "test"),
        harness.control,
        { guest?.dialer },
        "test",
        { savedColors },
        { saved.put(it) },
        loadTypeface = loadTypeface
    )

    private fun themed(colors: Map<String, String> = emptyMap(), font: String? = null, sha: String? = null): JSONObject {
        val theme = JSONObject().put("colors", JSONObject(colors))
        font?.let { theme.put("font", it).put("fontSha256", sha) }
        return JSONObject().put("type", Wire.TYPE_CONFIG).put("terminal", JSONObject().put("theme", theme))
    }

    private fun TerminalFeature.running() = tabs.all().filter { it.kind is Tab.Kind.Pty && it.model.running }

    @Test
    fun theStatsGiveEachTabsEngineAndCountersAndWhetherTheScreenShows() {
        val terminal = feature(null)
        assertFalse(terminal.debugStats().getBoolean("shown"))
        terminal.tabs.screenStarted()
        terminal.tabs.console.model.counters.appended(5, 100, 110)
        val stats = terminal.debugStats()
        assertTrue(stats.getBoolean("shown"))
        assertEquals(terminal.tabs.console.id, stats.getInt("selected"))
        val console = stats.getJSONObject("tabs").getJSONObject(terminal.tabs.console.id.toString())
        assertEquals("termux", console.getString("engine"))
        assertEquals(5L, console.getLong("bytesAppended"))
        assertEquals(10L, console.getLong("appendNs"))
        assertEquals(110L, console.getLong("lastAppendAtNs"))
    }

    @Test
    fun aBootLandsInAShellAndAReconnectKeepsIt() {
        val guest = Guest()
        val terminal = feature(guest)
        val attaches = Attaches()
        harness.start(guest.dialer, listOf(terminal, attaches))
        guest.nextPty()
        harness.awaitTrue("the first attach") { attaches.count.get() == 1 }
        assertEquals(1, harness.onHost { terminal.running().size })

        guest.dropControl()
        harness.awaitTrue("the reconnect") { attaches.count.get() == 2 }
        assertEquals(1, harness.onHost { terminal.running().size })
        assertNull("no second tab", guest.ptys.poll())
    }

    @Test
    fun aReconnectWithNoRunningTabOpensOne() {
        val guest = Guest()
        val terminal = feature(guest)
        harness.start(guest.dialer, listOf(terminal))
        guest.nextPty()
        harness.onHost { terminal.tabs.close(terminal.running().single().id) }
        guest.dropControl()
        guest.nextPty()
    }

    @Test
    fun aLegacyAgentGetsATab() {
        val guest = Guest(features = null)
        harness.start(guest.dialer, listOf(feature(guest)))
        guest.nextPty()
    }

    @Test
    fun anAgentWithoutTheTerminalFeatureGetsNoTabsAndNoTheme() {
        val guest = Guest(themed(mapOf("background" to "#1e1e2e")), features = Protocol.FEATURES - Wire.FEATURE_TERMINAL)
        val terminal = feature(guest)
        val attaches = Attaches()
        harness.start(guest.dialer, listOf(terminal, attaches))
        harness.awaitTrue("the config") { attaches.configSeen.get() == 1 }
        assertNull(harness.onHost { terminal.openTab() })
        assertEquals(listOf(Tab.Kind.Console), harness.onHost { terminal.tabs.all().map { it.kind } })
        assertEquals(1, guest.agent.connections.get())
        assertEquals("default", harness.onHost { terminal.themeLine() }.substringAfter("source="))
    }

    @Test
    fun aTabOpensWhileTheLinkIsDown() {
        val guest = Guest(refuse = { h -> if (h.optString("stream") == Wire.STREAM_CONTROL) Refusal("no", Wire.CODE_DISABLED) else null })
        val terminal = feature(guest)
        harness.start(guest.dialer, listOf(terminal))

        val tab = harness.onHost { terminal.openTab("work", "/bin/top") }
        assertNotNull(tab)
        val hello = guest.nextPty()
        assertEquals("work", hello.getString("profile"))
        assertEquals("/bin/top", hello.getString("command"))
        assertEquals(Tab.Kind.Pty("work", "/bin/top"), tab!!.kind)
        harness.awaitTrue("the agent's id for the session") { tab.agentId == "agent-tab" }
    }

    @Test
    fun noTabOpensWithoutAnAgent() {
        val terminal = feature(null)
        assertNull(harness.onHost { terminal.openTab() })
    }

    @Test
    fun anEndedTabReopensInPlace() {
        val guest = Guest()
        val terminal = feature(guest)
        harness.start(guest.dialer, listOf(terminal))
        guest.nextPty()
        val tab = harness.onHost { terminal.openTab("work", "/bin/top") }!!
        guest.nextPty()
        assertNull("a running tab doesn't reopen", harness.onHost { terminal.reopenTab(tab.id) })

        harness.onHost { tab.model.finish() }
        harness.awaitTrue("the tab's end") {
            tab.drainOutput()
            tab.ended
        }
        val again = harness.onHost { terminal.reopenTab(tab.id) }!!
        assertEquals(tab.id, again.id)
        assertEquals("work", guest.nextPty().getString("profile"))
        assertSame(again, harness.onHost { terminal.tabs.all().first { it.id == tab.id } })
    }

    /** Lets [terminal] open its first tab on [guest], loses the tab's stream and returns the tab reopened. */
    private fun dropAndReopen(guest: Guest, terminal: TerminalFeature): Tab {
        harness.start(guest.dialer, listOf(terminal))
        guest.nextPty()
        val tab = harness.onHost { terminal.running().single() }
        harness.onHost { tab.model.disconnect() }
        harness.awaitTrue("the tab's end") {
            tab.drainOutput()
            tab.ended
        }
        return harness.onHost { terminal.reopenTab(tab.id) }!!
    }

    @Test
    fun aDroppedTabReattachesItsSession() {
        val guest = Guest()
        dropAndReopen(guest, feature(guest))
        val hello = guest.nextPty()
        assertEquals("agent-tab", hello.getString("tab"))
        assertEquals(0L, hello.getLong("offset"))
    }

    @Test
    fun aDroppedTabReattachesWhenTheLinkReturnsAndEndsWhenItsSessionIsGone() {
        val guest = Guest()
        val terminal = feature(guest)
        val attaches = Attaches()
        harness.start(guest.dialer, listOf(terminal, attaches))
        guest.nextPty()
        val tab = harness.onHost { terminal.running().single() }
        harness.onHost { tab.model.disconnect() }
        harness.awaitTrue("the tab's end") {
            tab.drainOutput()
            tab.ended
        }

        guest.live = listOf("agent-tab")
        guest.dropControl()
        val hello = guest.nextPty()
        assertEquals("agent-tab", hello.getString("tab"))
        assertEquals(0L, hello.getLong("offset"))
        assertSame("the tab itself continues", tab, harness.onHost { terminal.running().single() })

        harness.onHost { tab.model.disconnect() }
        harness.awaitTrue("the second end") {
            tab.drainOutput()
            tab.ended
        }
        guest.live = emptyList()
        guest.dropControl()
        harness.awaitTrue("the reconnect") { attaches.count.get() == 3 }
        harness.awaitTrue("the end with the reason") {
            tab.drainOutput()
            tab.ended && tab.model.transcript(TerminalModel.Screen.ACTIVE).contains(PtyBackend.SESSION_GONE)
        }
    }

    @Test
    fun aCloseTheAgentCouldNotTakeIsDeliveredWhenTheLinkReturns() {
        val down = java.util.concurrent.atomic.AtomicBoolean(true)
        val guest = Guest(refuse = { h -> if (down.get() && h.has("tab")) Refusal("unreachable", Wire.CODE_DISABLED) else null })
        val terminal = feature(guest)
        val attaches = Attaches()
        harness.start(guest.dialer, listOf(terminal, attaches))
        guest.nextPty()
        val tab = harness.onHost { terminal.running().single() }
        harness.onHost { tab.model.disconnect() }
        harness.awaitTrue("the tab's end") {
            tab.drainOutput()
            tab.ended
        }
        harness.onHost { terminal.tabs.close(tab.id) }
        // The close's dial is refused: nothing reaches the session.
        harness.awaitTrue("the refused close") { guest.agent.connections.get() >= 3 }
        assertNull(guest.closes.poll())

        down.set(false)
        guest.dropControl()
        assertEquals("agent-tab", guest.closes.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aReattachWhoseDialFailedAsksForTheSameOffsetAgain() {
        val busy = java.util.concurrent.atomic.AtomicBoolean(true)
        val guest = Guest(output = "hello", refuse = { h -> Refusal("busy", Wire.CODE_BUSY).takeIf { h.has("tab") && busy.getAndSet(false) } })
        val terminal = feature(guest)
        harness.start(guest.dialer, listOf(terminal))
        guest.nextPty()
        val tab = harness.onHost { terminal.running().single() }
        harness.awaitTrue("the output") {
            tab.drainOutput()
            "hello" in tab.model.transcript(TerminalModel.Screen.ACTIVE)
        }
        harness.onHost { tab.model.disconnect() }
        harness.awaitTrue("the tab's end") {
            tab.drainOutput()
            tab.ended
        }
        val refused = harness.onHost { terminal.reopenTab(tab.id) }!!
        harness.awaitTrue("the refused reattach") {
            refused.drainOutput()
            refused.ended
        }
        harness.onHost { terminal.reopenTab(tab.id) }!!
        assertEquals("hello".length.toLong(), guest.nextPty().getLong("offset"))
    }

    /** The tabs [listing] gets an app that has none, by their session ids. */
    private fun restoredTabs(listing: JSONArray): List<String> {
        val guest = Guest().apply { this.listing = listing }
        val terminal = feature(guest)
        harness.start(guest.dialer, listOf(terminal))
        harness.awaitTrue("the restore") { terminal.tabs.all().any { it.kind is Tab.Kind.Pty } }
        return harness.onHost { terminal.tabs.all().filter { it.kind is Tab.Kind.Pty }.map { it.agentId } }
    }

    private fun listed(tab: String, profile: String = "shell", command: String = "") = JSONObject().put("tab", tab).put("profile", profile).put("command", command)

    @Test
    fun aSessionsAnswerGetsATabForEachWellFormedSessionOnce() {
        val listing = JSONArray()
            .put(listed("twice"))
            .put(listed("twice"))
            .put(listed(""))
            .put("not a session")
            .put(listed("long-profile", profile = "p".repeat(TerminalFeature.MAX_PROFILE_CHARS + 1)))
            .put(listed("long-command", command = "c".repeat(TerminalFeature.MAX_COMMAND_CHARS + 1)))
            .put(listed("t".repeat(TerminalFeature.MAX_TAB_ID_CHARS + 1)))
            .put(listed("kept"))
        assertEquals(listOf("twice", "kept"), restoredTabs(listing))
    }

    @Test
    fun aSessionsAnswerGetsNoMoreThanTheCapOfTabs() {
        val ids = (0..TerminalFeature.MAX_RESTORED_TABS).map { "s$it" }
        val listing = JSONArray(ids.map { listed(it) })
        assertEquals(ids.dropLast(1), restoredTabs(listing))
    }

    @Test
    fun aDroppedTabOfAnOlderAgentStartsANewSession() {
        val guest = Guest(features = Protocol.FEATURES + (Wire.FEATURE_TERMINAL to Wire.TERMINAL_REATTACH_VERSION - 1))
        dropAndReopen(guest, feature(guest))
        assertFalse(guest.nextPty().has("tab"))
    }

    @Test
    fun closingADroppedTabReattachesItsSessionToEndIt() {
        val guest = Guest()
        val terminal = feature(guest)
        harness.start(guest.dialer, listOf(terminal))
        guest.nextPty()
        val tab = harness.onHost { terminal.running().single() }
        harness.onHost { tab.model.disconnect() }
        harness.awaitTrue("the tab's end") {
            tab.drainOutput()
            tab.ended
        }
        harness.onHost { terminal.tabs.close(tab.id) }
        assertEquals("agent-tab", guest.nextPty().getString("tab"))
    }

    @Test
    fun aSessionTheAgentNoLongerHasEndsItsTabAndTheNextReopenStartsAgain() {
        val guest = Guest(refuse = { hello -> Refusal("no session", Wire.CODE_NOT_FOUND).takeIf { hello.has("tab") } })
        val terminal = feature(guest)
        val gone = dropAndReopen(guest, terminal)
        harness.awaitTrue("the reattach's refusal") {
            gone.drainOutput()
            gone.ended
        }
        assertTrue(harness.onHost { gone.model.transcript(TerminalModel.Screen.ACTIVE) }.contains(PtyBackend.SESSION_GONE))
        harness.onHost { terminal.reopenTab(gone.id) }!!
        assertFalse(guest.nextPty().has("tab"))
    }

    @Test
    fun typingReachesTheTabsStream() {
        val guest = Guest()
        val terminal = feature(guest)
        harness.start(guest.dialer, listOf(terminal))
        guest.nextPty()
        val id = harness.onHost { terminal.running().single().id }
        harness.onHost { terminal.debugType(id, "ls", enter = true) }
        harness.awaitTrue("the typed line") { guest.typed() == "ls\r" }
        assertThrows(IllegalStateException::class.java) { harness.onHost { terminal.debugType(99, "ls", enter = false) } }
    }

    @Test
    fun aDebugTabOpensOnceTheAgentIsUpAndGetsItsInput() {
        val guest = Guest()
        val terminal = feature(guest)
        val pending = harness.scope.async { terminal.debugOpenTab("", "ls", enter = true) }
        assertFalse("waits for the agent", pending.isCompleted)

        harness.start(guest.dialer, listOf(terminal))
        val id = runBlocking { withTimeout(FeatureHarness.TIMEOUT_MS) { pending.await() } }
        assertTrue(harness.onHost { terminal.tabs.all().any { it.id == id && it.kind is Tab.Kind.Pty } })
        harness.awaitTrue("the typed line") { guest.typed() == "ls\r" }
    }

    @Test
    fun theShellHistoryComesFromTheAgent() {
        val asked = LinkedBlockingQueue<JSONObject>()
        val agent = FakeAgent { c ->
            if (c.hello.optString("stream") == Wire.STREAM_CONTROL) {
                c.send(JSONObject().put("type", Wire.TYPE_CONFIG))
                while (true) {
                    val req = c.readJson() ?: break
                    if (req.optString("type") != Wire.TYPE_HISTORY) continue
                    asked.put(req)
                    c.send(JSONObject().put("type", Wire.TYPE_HISTORY).put("id", req.getInt("id")).put("entries", JSONArray(listOf("newest", "oldest"))))
                }
            }
        }.also { agents += it }
        val terminal = TerminalFeature(Tabs(ContextWrapper(null), ConsoleLog().backend(), "test"), FontCache(cache, "test"), harness.control, { agent.dialer }, "test", { null }, {})
        harness.start(agent.dialer, listOf(terminal))
        harness.awaitUp()

        assertEquals(listOf("newest", "oldest"), harness.onHost { terminal.history() })
        assertTrue(asked.single().getInt("limit") > 0)
    }

    @Test
    fun noHistoryWithoutAnAgent() {
        assertEquals(emptyList<String>(), harness.onHost { feature(null).history() })
    }

    @Test
    fun tabLinesKeepTheFormThatControlWaitParses() {
        val guest = Guest(output = "hello\r\nworld\r\n")
        val terminal = feature(guest)
        harness.start(guest.dialer, listOf(terminal))
        guest.nextPty()
        val id = harness.onHost { terminal.running().single().id }

        harness.awaitTrue("the output in the transcript") {
            terminal.running().single().drainOutput()
            "|$id| world" in terminal.tabLines(id, LINES)
        }
        val one = harness.onHost { terminal.tabLines(id, LINES) }
        assertTrue(one.first(), one.first().startsWith("tab $id "))
        assertTrue("|$id| hello" in one)

        val all = harness.onHost { terminal.tabLines(null, 1) }
        assertTrue(all.any { it.startsWith("tab ${terminal.tabs.console.id} ") })
        assertTrue(all.any { it.startsWith("tab $id ") })
        assertThrows(IllegalStateException::class.java) { harness.onHost { terminal.tabLines(99, 1) } }
    }

    @Test
    fun savedColorsApplyBeforeTheAgentAnswers() {
        val terminal = feature(null, savedColors = mapOf("background" to "#102030"))
        assertEquals("theme background=#102030 source=saved", terminal.themeLine())
    }

    @Test
    fun aNewTabTakesTheThemeInForce() {
        val guest = Guest(themed(mapOf("background" to "#102030")), output = "\u001b]11;?\u0007")
        val terminal = feature(guest)
        harness.start(guest.dialer, listOf(terminal))
        harness.awaitTrue("the theme") { terminal.themeRevision.value == 1 }
        val tab = harness.onHost { terminal.openTab() }!!
        harness.awaitTrue("the tab's answer") {
            tab.drainOutput()
            "rgb:1010/2020/3030" in guest.typed()
        }
    }

    @Test
    fun theModulesThemeAppliesAndIsSaved() {
        val colors = mapOf("background" to "#1e1e2e")
        val guest = Guest(themed(colors))
        val terminal = feature(guest)
        assertEquals("default", terminal.themeLine().substringAfter("source="))
        harness.start(guest.dialer, listOf(terminal))
        assertEquals(colors, saved.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        harness.awaitTrue("the colours") { terminal.themeLine() == "theme background=#1e1e2e source=module" }
        assertEquals(1, terminal.themeRevision.value)
    }

    @Test
    fun anAgentRestartKeepsTheThemeAndAGuestStopForgetsIt() {
        val guest = Guest(themed(mapOf("background" to "#1e1e2e")))
        val terminal = feature(guest)
        val attaches = Attaches()
        harness.start(guest.dialer, listOf(terminal, attaches))
        harness.awaitTrue("the theme") { terminal.themeRevision.value == 1 }

        guest.dropControl()
        harness.awaitTrue("the reconnect's config") { attaches.configSeen.get() == 2 }
        assertEquals(1, terminal.themeRevision.value)

        val before = attaches.detaches.get()
        harness.running.value = false
        harness.awaitTrue("the guest's stop") { attaches.detaches.get() > before }
        harness.running.value = true
        harness.awaitTrue("the theme again") { terminal.themeRevision.value == 2 }
    }

    @Test
    fun aThemesFontArrivesOverAFontStream() {
        val font = "not really a font".toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(font).joinToString("") { "%02x".format(it) }
        val loaded = LinkedBlockingQueue<File>()
        val guest = Guest(themed(font = "/etc/font.ttf", sha = sha), font = font)
        harness.start(
            guest.dialer,
            listOf(
                feature(guest) {
                    loaded.put(it)
                    null
                }
            )
        )
        val file = checkNotNull(loaded.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "no font fetched" }
        assertArrayEquals(font, file.readBytes())
    }

    private companion object {
        const val LINES = 40
    }
}
