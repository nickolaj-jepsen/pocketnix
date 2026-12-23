package dev.nickolaj.pocketnix

import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.gui.GuiWire
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.termux.TermuxModel
import dev.nickolaj.pocketnix.ui.shell.By
import dev.nickolaj.pocketnix.ui.shell.StripEvent
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The strip in the real [Vm], over the windows its own terminals and GUI list: a guest's agent and compositor are all that's fake. */
class ShellStripTest {
    private val root = Files.createTempDirectory("shell-strip").toFile()
    private val sessions = AtomicInteger()
    private val compositors = LinkedBlockingQueue<FakeConn>()

    /** Names its terminal sessions t-1, t-2 and so on, and keeps them over a lost stream. */
    private val agent = FakeAgent(
        answer = { hello -> if (hello.optString("stream") == Wire.STREAM_PTY) mapOf("tab" to hello.optString("tab").ifEmpty { "t-${sessions.incrementAndGet()}" }) else emptyMap() }
    ) { c ->
        when (c.hello.optString("stream")) {
            Wire.STREAM_CONTROL -> {
                c.send(JSONObject().put("type", Wire.TYPE_CONFIG).put("hostname", "phone").put("gui", JSONObject().put("enable", true)))
                while (true) {
                    val req = c.readJson() ?: break
                    c.send(JSONObject().put("type", req.optString("type")).put("id", req.optInt("id")))
                }
            }

            Wire.STREAM_GUI -> {
                compositors.put(c)
                while (Frames.read(c.input) != null) Unit
            }

            else -> while (Frames.read(c.input) != null) Unit
        }
    }
    private val rig = VmRig(root, agent.dialer)

    // Its notifications need a manager, which the JVM has none of.
    private val terminal: TerminalFeature = rig.vm.features.requireFeature<TerminalFeature>().also { it.tabs.alerts = null }
    private val store = rig.vm.strip
    private lateinit var compositor: FakeConn

    @After
    fun tearDown() {
        rig.close()
        agent.close()
        root.deleteRecursively()
    }

    private fun turn(on: Boolean) = rig.onMain { rig.vm.settings[KnobRegistry.shell] = on }

    /** Boots the guest, whose first terminal opens by itself, and waits for its compositor. */
    private fun boot() {
        rig.boot()
        compositor = checkNotNull(compositors.poll(10, TimeUnit.SECONDS)) { "no GUI stream" }
        guest("hello") { put("version", 2).put("compositor", "test").put("instance", "i-1") }
        guest("ready")
        rig.await("the first terminal") { ids() == listOf("t-1") }
    }

    /** The compositor says [type]. */
    private fun guest(type: String, fields: JSONObject.() -> Unit = {}) {
        compositor.output.write(Frames.encode(GuiWire.JSON, JSONObject().put("type", type).apply(fields).toString().toByteArray()))
        compositor.output.flush()
    }

    /** A guest program in the terminal session [from] opens window [id]. */
    private fun window(id: Int, title: String, from: String) = guest("toplevel") {
        put("id", id).put("window", id).put("parent", 0).put("title", title).put("appId", title).put("app", title).put("launch", "").put("tab", from)
        put("width", 0).put("height", 0).put("decoration", "client")
    }

    private fun newTerminal(): Tab = rig.onMain { checkNotNull(terminal.openTab()) { "no tab" } }

    private fun go(to: String) = rig.onMain { store.send(StripEvent.Go(stripTarget(store.strip.value, to), By.USER)) }

    /** The terminals' ids in the guest, before the shell is on too. */
    private fun ids() = terminal.tabs.all().map { it.agentId }.filter { it.isNotEmpty() }

    private fun focused() = store.strip.value.focusedPlace?.saved ?: "launcher"

    /** Waits until the strip has [places] from left to right, by their saved ids, with the focus on [focus]. */
    private fun awaitStrip(vararg places: String, focus: String) {
        fun now() = store.strip.value.columns.map { c -> c.windows.single().saved } to focused()
        runCatching { rig.await("the strip") { now() == places.toList() to focus } }
        assertEquals(places.toList() to focus, rig.onMain { now() })
    }

    /** The old main screen's tabs: id, title, and whether it's the selected one. */
    private fun oldTabs() = rig.onMain { rig.vm.ui.tabEntries.value.map { Triple(it.id, it.title, it.selected) } }

    private fun awaitOldTabs(vararg tabs: Triple<String, String, Boolean>) {
        runCatching { rig.await("the old tabs") { rig.vm.ui.tabEntries.value.map { Triple(it.id, it.title, it.selected) } == tabs.toList() } }
        assertEquals(tabs.toList(), oldTabs())
    }

    @Test
    fun aNewTerminalOpensRightOfTheOneInFrontWithTheFocus() {
        turn(on = true)
        boot()
        awaitStrip("t-1", focus = "t-1")
        newTerminal()
        awaitStrip("t-1", "t-2", focus = "t-2")
        go("1")
        newTerminal()
        awaitStrip("t-1", "t-3", "t-2", focus = "t-3")
        go("launcher")
        newTerminal()
        awaitStrip("t-1", "t-3", "t-2", "t-4", focus = "t-4")
    }

    @Test
    fun aGuestWindowOpensRightOfItsTerminalAndTakesTheFocusOnlyFromThere() {
        turn(on = true)
        boot()
        newTerminal()
        awaitStrip("t-1", "t-2", focus = "t-2")
        window(4, "cube", from = "t-1")
        awaitStrip("t-1", "i-1/4", "t-2", focus = "t-2")
        assertEquals("it asks to be looked at", setOf("i-1/4"), rig.onMain { store.strip.value.unseen.map { it.id }.toSet() })
        window(5, "clock", from = "t-2")
        awaitStrip("t-1", "i-1/4", "t-2", "i-1/5", focus = "i-1/5")
    }

    @Test
    fun aClosedWindowPassesTheFocusToItsLeft() {
        turn(on = true)
        boot()
        window(4, "cube", from = "t-1")
        awaitStrip("t-1", "i-1/4", focus = "i-1/4")
        val second = newTerminal()
        awaitStrip("t-1", "i-1/4", "t-2", focus = "t-2")
        rig.onMain { terminal.tabs.close(second.id) }
        awaitStrip("t-1", "i-1/4", focus = "i-1/4")
        guest("toplevel-removed") { put("id", 4) }
        awaitStrip("t-1", focus = "t-1")
        assertEquals("the old screen's selection follows", 1 to 0, rig.onMain { terminal.tabs.selected.value to terminal.tabs.selectedWindow.value })
    }

    @Test
    fun turningTheShellOffLeavesTheOldTabsAsTheyWere() {
        boot()
        newTerminal()
        rig.await("the second terminal") { ids() == listOf("t-1", "t-2") }
        window(4, "cube", from = "t-1")
        val console = Triple("terminal.tab:0", "console", false)
        val new = Triple("terminal.new-tab", "New tab", false)
        fun old(selected: String) = arrayOf(
            console,
            Triple("terminal.tab:1", "shell", selected == "terminal.tab:1"),
            Triple("gui.window:4", "cube", selected == "gui.window:4"),
            Triple("terminal.tab:2", "shell", selected == "terminal.tab:2"),
            new
        )
        awaitOldTabs(*old("terminal.tab:2"))

        turn(on = true)
        awaitStrip("t-1", "i-1/4", "t-2", focus = "t-2")
        go("previous")
        assertEquals("i-1/4", rig.onMain { focused() })
        turn(on = false)
        rig.await("the shell to go") { store.strip.value.host.isEmpty() }
        awaitOldTabs(*old("gui.window:4"))
    }

    /** Loses the stream of every terminal, and waits for the end the JVM's Handler never delivers. */
    private fun loseTerminals() {
        rig.onMain { terminal.tabs.disconnectAll() }
        rig.await("the terminals' end") {
            terminal.tabs.all().filter { it.kind is Tab.Kind.Pty }.onEach { (it.model as TermuxModel).drainOutput() }.all { it.ended }
        }
    }

    @Test
    fun aTabReopenedOverControlTakesTheStripToItsPlace() {
        turn(on = true)
        boot()
        newTerminal()
        awaitStrip("t-1", "t-2", focus = "t-2")
        loseTerminals()
        rig.onMain { reopen(terminal, store.strip.value, 1) }
        awaitStrip("t-1", "t-2", focus = "t-1")
    }

    @Test
    fun aTabReopenedOverControlLeavesTheOldScreensSelection() {
        boot()
        newTerminal()
        rig.await("the second terminal") { ids() == listOf("t-1", "t-2") }
        loseTerminals()
        val selected = rig.onMain {
            reopen(terminal, store.strip.value, 1)
            terminal.tabs.selected.value
        }
        assertEquals(2, selected)
    }

    /** `select` and `paste` over control show their tab this way. */
    @Test
    fun aSelectedTabTakesTheStripToItsPlace() {
        turn(on = true)
        boot()
        newTerminal()
        awaitStrip("t-1", "t-2", focus = "t-2")
        rig.onMain { terminal.tabs.select(1) }
        awaitStrip("t-1", "t-2", focus = "t-1")
    }

    @Test
    fun theDumpHasOneLineOnTheShellAfterWhatTheCliReadsFirst() {
        fun lines() = rig.onMain { rig.vm.debugDump(null, 1) }
        assertTrue(lines().toString(), "shell on=false" in lines())
        turn(on = true)
        boot()
        awaitStrip("t-1", focus = "t-1")
        val dump = lines()
        assertEquals(listOf("shell on=true host=local held=false columns=1 unseen=0 focus=1"), dump.filter { it.startsWith("shell ") })
        assertTrue(dump.indexOfFirst { it.startsWith("shell ") } > dump.indexOfFirst { it.startsWith("guest reboots=") })
    }
}
