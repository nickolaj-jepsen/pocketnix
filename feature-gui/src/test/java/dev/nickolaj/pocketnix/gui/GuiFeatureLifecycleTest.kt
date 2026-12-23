package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.util.DisplayMetrics
import android.view.View
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.agent.GuiConfig
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHarness
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.coreui.PageHost
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A real [GuiSession] and link in [GuiFeature], against a guest whose gui
 * stream replays its windows: they live through an agent restart and end with
 * the guest or its GUI.
 */
class GuiFeatureLifecycleTest {
    private val harness = FeatureHarness()
    private val guests = mutableListOf<Guest>()
    private val files = Files.createTempDirectory("gui-feature").toFile()
    private val monitors = FakeMonitors()
    private val phone = PhoneContext(files)

    // Runs on the link's thread, at its first commit.
    @Volatile private var firstCommit: () -> Unit = {}
    private val session = GuiSession(
        phone,
        "test",
        { GuestRecord.Local("test", "avf") },
        NoOverrides,
        MediaCodecDecoders,
        {
            firstCommit()
            JavaUnpacker
        },
        monitors
    )

    // What the terminal heard: each list of windows in tabs, and the window to select.
    private val tabs = CopyOnWriteArrayList<List<Int>>()
    private val selected = LinkedBlockingQueue<Int>()

    /** What's left of a phone in JVM tests: system services are null there, and a Handler runs nothing. */
    private class PhoneContext(private val files: File) : ContextWrapper(null) {
        /** Runs once, the next time the screen's size is read, as the phone's `output` is made. */
        val onMeasure = AtomicReference<(() -> Unit)?>()

        override fun getFilesDir(): File = files

        @Suppress("DEPRECATION")
        override fun getResources(): Resources = object : Resources(null, null, null) {
            override fun getDisplayMetrics() = DisplayMetrics().apply {
                onMeasure.getAndSet(null)?.invoke()
                widthPixels = PHONE_WIDTH
                heightPixels = 2400
                densityDpi = 480
            }
        }
    }

    /** At most one [monitor], whose changes the test announces. */
    private class FakeMonitors : Monitors {
        @Volatile var monitor: Monitor? = null
        lateinit var changed: (Int) -> Unit
        lateinit var removed: (Int) -> Unit

        override fun first() = monitor
        override fun of(displayId: Int) = monitor?.takeIf { it.displayId == displayId }
        override fun listen(changed: (Int) -> Unit, removed: (Int) -> Unit): Closeable {
            this.changed = changed
            this.removed = removed
            return Closeable {}
        }
    }

    private object NoOverrides : OverrideStore {
        override fun load(): Map<String, AppOverride> = emptyMap()
        override fun save(app: String, o: AppOverride?) {}
    }

    /** Listed before the GUI, it attaches before it and has seen a detach only once the GUI has. */
    private class Attaches : Feature {
        override val id = "attaches"
        val count = AtomicInteger()
        val detaches = AtomicInteger()
        override fun attach(host: FeatureHost, scope: CoroutineScope) {
            count.incrementAndGet()
        }

        override fun detach(closeWindows: Boolean) {
            detaches.incrementAndGet()
        }
    }

    /**
     * A guest pushing [config] on its control stream until [hangUp], and
     * replaying window "foot" and window "term", in tab "aaaa", on every gui
     * stream, as a compositor outliving the agent does. Its control Hello
     * waits while [hangUp] holds the agent down.
     */
    private inner class Guest(private val config: JSONObject = gui(enable = true), features: Map<String, Int>? = Protocol.FEATURES) {
        /** The app's hello on each gui stream. */
        val guiHellos = LinkedBlockingQueue<JSONObject>()

        /** The id of each launch sent on a gui stream. */
        val launches = LinkedBlockingQueue<String>()

        /** Each `output` and `move` sent on a gui stream. */
        val outputs = LinkedBlockingQueue<JSONObject>()
        val moves = LinkedBlockingQueue<JSONObject>()
        val guiOpen = AtomicInteger()

        @Volatile private var drop = CountDownLatch(1)

        @Volatile private var down = CountDownLatch(0)

        @Volatile private var control: FakeConn? = null

        @Volatile private var gui: FakeConn? = null

        val agent = FakeAgent(
            features = features,
            answer = { hello ->
                if (hello.optString("stream") == Wire.STREAM_CONTROL) down.await()
                emptyMap()
            }
        ) { c ->
            when (c.hello.optString("stream")) {
                Wire.STREAM_CONTROL -> {
                    control = c
                    c.send(config)
                    drop.await()
                }

                Wire.STREAM_GUI -> serveGui(c)
            }
        }

        init {
            guests += this
        }

        private fun serveGui(c: FakeConn) {
            guiOpen.incrementAndGet()
            try {
                guiHellos.put(JSONObject(String(checkNotNull(Frames.read(c.input)).payload)))
                c.output.write(CompositorFrames().hello("i-1").toplevel(FOOT, "foot").toplevel(TERM, "term", tab = "aaaa").ready().bytes())
                c.output.flush()
                gui = c
                // Until the app hangs up.
                while (true) {
                    val f = Frames.read(c.input) ?: break
                    if (f.type != GuiWire.JSON) continue
                    val msg = JSONObject(String(f.payload))
                    when (msg.optString("type")) {
                        "launch" -> launches.put(msg.getString("id"))
                        "output" -> outputs.put(msg)
                        "move" -> moves.put(msg)
                    }
                }
            } finally {
                guiOpen.decrementAndGet()
            }
        }

        /** Sends another config over the live control stream. */
        fun push(config: JSONObject) = checkNotNull(control).send(config)

        /** Sends what [build] writes over the live gui stream. */
        fun compositor(build: CompositorFrames.() -> Unit) = checkNotNull(gui).output.run {
            write(CompositorFrames().apply(build).bytes())
            flush()
        }

        fun nextOutput(): JSONObject = checkNotNull(outputs.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "no output" }

        /** The agent goes away and stays away until [back]. */
        fun hangUp() {
            down = CountDownLatch(1)
            val old = drop
            drop = CountDownLatch(1)
            old.countDown()
        }

        fun back() = down.countDown()

        fun nextGuiHello(): JSONObject = checkNotNull(guiHellos.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "no gui stream" }
    }

    private fun gui(enable: Boolean, size: String? = null): JSONObject {
        val g = JSONObject().put("enable", enable)
        size?.let { g.put("defaults", JSONObject().put("size", it)) }
        return JSONObject().put("type", Wire.TYPE_CONFIG).put("gui", g)
    }

    private fun feature(hashes: Knob<Boolean> = knob(default = false)) = GuiFeature(GuiBackends(session, video, harness.scope), hashes, backendKnob, videoKnob, harness.scope, { selected.put(it) }, { tabs.add(it) }, { emptyList() }, { false }, {}, NoManagedGuest)

    private val video = FakeVideo()
    private val backendKnob = Knob("gui.backend", KnobType.ENUM, GuiBackends.WAYLAND, Visibility.Always, KnobScope.LIVE, perGuest = true, values = GuiBackends.IDS)
    private val videoKnob = Knob("gui.videoEncoding", KnobType.BOOL, false, Visibility.DebugOnly, KnobScope.LIVE, perGuest = false)

    private fun knob(default: Boolean) = Knob("hashes", KnobType.BOOL, default, Visibility.DebugOnly, KnobScope.LIVE, perGuest = false)

    @Test
    fun aGuestWithVideoAloneStartsTheVideoBackendAndNoGuiStream() {
        val guest = Guest(features = mapOf(Wire.FEATURE_VIDEO to 1))
        val f = feature()
        harness.start(guest.agent.dialer, listOf(f))
        harness.awaitTrue("the video backend's start") { video.starts.get() == 1 }
        assertTrue(f.backend === f.backends.video)
        assertEquals(0, guest.guiOpen.get())
    }

    @Test
    fun aGuestWithBothStartsWaylandByDefault() {
        val guest = Guest(features = mapOf(Wire.FEATURE_GUI to 2, Wire.FEATURE_VIDEO to 1))
        val f = feature()
        harness.start(guest.agent.dialer, listOf(f))
        guest.nextGuiHello()
        assertEquals(0, video.starts.get())
        assertTrue(f.backend === f.backends.wayland)
    }

    /** Hosts the feature on [guest] until its windows have arrived. */
    private fun showWindows(guest: Guest): Attaches {
        val attaches = Attaches()
        harness.start(guest.agent.dialer, listOf(attaches, feature()))
        awaitWindows()
        return attaches
    }

    private fun awaitWindows() {
        harness.awaitTrue("the replay") { session.ready.value }
        assertEquals(setOf("foot", "term"), session.windowTitles().toSet())
    }

    private fun awaitDetach(attaches: Attaches, before: Int) = harness.awaitTrue("the detach") { attaches.detaches.get() > before }

    /** The agent left: the feature has let its stream go, and it won't redial until [Guest.back]. */
    private fun restartAgent(guest: Guest, attaches: Attaches) {
        val before = attaches.detaches.get()
        guest.hangUp()
        awaitDetach(attaches, before)
        harness.awaitTrue("the gui stream's end") { guest.guiOpen.get() == 0 }
    }

    private fun tabWindowEverWentAway() = tabs.dropWhile { it.isEmpty() }.any { it.isEmpty() }

    @After
    fun tearDown() {
        harness.onHost {
            session.stop(closeWindows = true)
            session.close()
        }
        harness.close()
        // A dial still held by [Guest.hangUp] mustn't keep its thread to the end of the run.
        for (g in guests) {
            g.back()
            g.agent.close()
        }
        files.deleteRecursively()
    }

    @Test
    fun anAgentRestartKeepsTheWindows() {
        val guest = Guest()
        val attaches = showWindows(guest)
        harness.awaitTrue("the tab") { tabs.lastOrNull() == listOf(TERM) }

        restartAgent(guest, attaches)
        assertFalse("nothing to show until the replay", session.ready.value)
        assertEquals(setOf("foot", "term"), session.windowTitles().toSet())

        guest.back()
        harness.awaitTrue("the next attach") { attaches.count.get() == 2 }
        harness.awaitTrue("the replay") { session.ready.value }
        assertEquals(setOf("foot", "term"), session.windowTitles().toSet())
        assertFalse(tabWindowEverWentAway())
    }

    @Test
    fun aStoppedGuestClosesTheWindows() {
        val guest = Guest()
        showWindows(guest)
        harness.awaitTrue("the tab") { tabs.lastOrNull() == listOf(TERM) }

        harness.running.value = false
        harness.awaitTrue("the windows' end") { session.windowTitles().isEmpty() }
        harness.awaitTrue("the tab's end") { tabs.last().isEmpty() }
        harness.awaitTrue("the gui stream's end") { guest.guiOpen.get() == 0 }
    }

    @Test
    fun aGuestStoppingAfterALinkDropClosesTheWindows() {
        val guest = Guest()
        val attaches = showWindows(guest)
        restartAgent(guest, attaches)
        assertEquals(setOf("foot", "term"), session.windowTitles().toSet())

        harness.running.value = false
        harness.awaitTrue("the windows' end") { session.windowTitles().isEmpty() }
        harness.awaitTrue("the tab's end") { tabs.last().isEmpty() }
        assertFalse(session.ready.value)
    }

    @Test
    fun aLaunchWaitingOnOneGuestEndsWithItsSwitchAndNeverReachesTheNext() {
        val old = Guest()
        val next = Guest()
        var current = old
        val attaches = Attaches()
        val dialer = AgentDialer { current.agent.dialer.dial() }
        val host = harness.start(dialer, listOf(attaches, feature()))
        awaitWindows()
        restartAgent(old, attaches)
        val waiting = session.launches.start("firefox")

        harness.onHost {
            host.switchGuest {
                harness.control.stop()
                current = next
                GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "h", 1, "", "", null)
            }
        }

        harness.control.start(dialer)
        harness.awaitTrue("the next guest's replay") { session.ready.value }
        // Frames keep their order: a resend of the old launch would come before this one's.
        val own = session.launches.start("foot")
        assertEquals(own.id, next.launches.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertEquals(LaunchState.Failed(LaunchState.SWITCHED, ""), waiting.state.value)
    }

    @Test
    fun aConfigTurningGuiOffClosesTheWindows() {
        val guest = Guest()
        showWindows(guest)
        guest.push(gui(enable = false))
        harness.awaitTrue("the windows' end") { session.windowTitles().isEmpty() }
        harness.awaitTrue("the gui stream's end") { guest.guiOpen.get() == 0 }
    }

    @Test
    fun aConfigTurningGuiOnOpensTheStream() {
        val guest = Guest(gui(enable = false))
        val attaches = Attaches()
        harness.start(guest.agent.dialer, listOf(attaches, feature()))
        harness.awaitTrue("the off config") { harness.control.config.value != null }
        harness.awaitTrue("the attach") { attaches.count.get() == 1 }
        assertNull("no stream while it's off", guest.guiHellos.poll(NO_DIAL_MS, TimeUnit.MILLISECONDS))

        guest.push(gui(enable = true))
        assertNotNull(guest.nextGuiHello())
        awaitWindows()
    }

    @Test
    fun anAgentWithoutTheGuiFeatureGetsNoStream() {
        val guest = Guest(features = Protocol.FEATURES - Wire.FEATURE_GUI)
        val attaches = Attaches()
        harness.start(guest.agent.dialer, listOf(attaches, feature()))
        harness.awaitTrue("the config") { harness.control.config.value != null }
        harness.awaitTrue("the attach") { attaches.count.get() == 1 }
        assertNull(guest.guiHellos.poll(NO_DIAL_MS, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aLegacyAgentGetsTheStream() {
        val guest = Guest(features = null)
        showWindows(guest)
    }

    @Test
    fun theHashesKnobReachesTheCompositor() {
        val guest = Guest()
        harness.start(guest.agent.dialer, listOf(feature(knob(default = true))))
        assertTrue(guest.nextGuiHello().getBoolean("hashes"))
    }

    @Test
    fun theModulesSettingsReachTheSession() {
        val guest = Guest(gui(enable = true, size = "desktop"))
        harness.start(guest.agent.dialer, listOf(feature()))
        harness.awaitTrue("the module's default size") { session.appSettings.of("foot").size == SizePreset.DESKTOP }
    }

    /** The guest's next `output` is for a display [width] pixels wide. */
    private fun assertNextOutput(guest: Guest, width: Int) = assertEquals(width, guest.nextOutput().getInt("width"))

    /** Shows the windows and puts [window] on [monitor]. */
    private fun dock(guest: Guest, window: Int, monitor: Monitor = WIDE): Attaches {
        val attaches = showWindows(guest)
        assertNextOutput(guest, PHONE_WIDTH)
        monitors.monitor = monitor
        session.showOnMonitor(window)
        return attaches
    }

    @Test
    fun withoutAMonitorNothingShowsOnOne() {
        val guest = Guest()
        showWindows(guest)
        assertNextOutput(guest, PHONE_WIDTH)
        assertFalse(session.canShowOnMonitor)
        session.showOnMonitor(FOOT)
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun aDockedWindowsOutputIsTheMonitors() {
        val guest = Guest()
        dock(guest, FOOT)
        val o = guest.nextOutput()
        assertEquals(listOf(2560, 1440, 74970), listOf(o.getInt("width"), o.getInt("height"), o.getInt("refresh")))
        assertEquals(1.0, o.getDouble("scale"), 0.0)
    }

    @Test
    fun unpluggingTheMonitorSendsThePhonesOutputAgain() {
        val guest = Guest()
        dock(guest, FOOT)
        assertNextOutput(guest, 2560)
        monitors.monitor = null
        monitors.removed(WIDE.displayId)
        assertNextOutput(guest, PHONE_WIDTH)
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun anotherDisplayGoingLeavesTheWindowOnItsMonitor() {
        dock(Guest(), FOOT)
        monitors.removed(WIDE.displayId + 1)
        assertEquals(WIDE, session.monitorOf(FOOT))
    }

    @Test
    fun aMonitorsModeChangeSendsItsOutput() {
        val guest = Guest()
        dock(guest, FOOT)
        assertNextOutput(guest, 2560)
        monitors.monitor = WIDE.copy(width = 3840, height = 2160)
        monitors.changed(WIDE.displayId)
        val o = guest.nextOutput()
        assertEquals(3840, o.getInt("width"))
        assertEquals(2.0, o.getDouble("scale"), 0.0)
    }

    @Test
    fun aMonitorThatChangesPastWhatTheCompositorTakesUndocks() {
        val guest = Guest()
        dock(guest, FOOT)
        assertNextOutput(guest, 2560)
        monitors.monitor = null
        monitors.changed(WIDE.displayId)
        assertNextOutput(guest, PHONE_WIDTH)
    }

    @Test
    fun aReconnectWhileDockedSendsTheMonitorsOutput() {
        val guest = Guest()
        val attaches = dock(guest, FOOT)
        assertNextOutput(guest, 2560)
        restartAgent(guest, attaches)
        guest.back()
        assertNextOutput(guest, 2560)
    }

    @Test
    fun dockingATabsWindowMovesItOutOfItsTab() {
        val guest = Guest()
        dock(guest, TERM)
        val move = checkNotNull(guest.moves.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "no move" }
        assertEquals(TERM, move.getInt("id"))
        assertEquals("", move.getString("tab"))
        assertEquals("docks as its activity binds", WIDE, session.monitorOf(TERM))
    }

    @Test
    fun aTabsWindowWhoseMoveWasLostStaysOffTheMonitor() {
        val guest = Guest()
        val attaches = dock(guest, TERM)
        assertNextOutput(guest, 2560)
        restartAgent(guest, attaches)
        guest.back()
        assertNextOutput(guest, PHONE_WIDTH)
    }

    @Test
    fun aDockedWindowThatMovesIntoATabUndocks() {
        val guest = Guest()
        dock(guest, FOOT)
        assertNextOutput(guest, 2560)
        guest.compositor { toplevel(FOOT, "foot", tab = "aaaa") }
        assertNextOutput(guest, PHONE_WIDTH)
    }

    @Test
    fun aSecondWindowTakesTheMonitorFromTheFirst() {
        val guest = Guest()
        dock(guest, FOOT)
        session.showOnMonitor(TERM)
        assertNull(session.monitorOf(FOOT))
        assertEquals(WIDE, session.monitorOf(TERM))
    }

    @Test
    fun aDockedWindowThatClosesUndocks() {
        val guest = Guest()
        dock(guest, FOOT)
        assertNextOutput(guest, 2560)
        guest.compositor { json(JSONObject().put("type", "toplevel-removed").put("id", FOOT)) }
        assertNextOutput(guest, PHONE_WIDTH)
    }

    @Test
    fun aGuestThatStopsUndocks() {
        val guest = Guest()
        dock(guest, FOOT)
        assertNextOutput(guest, 2560)
        harness.running.value = false
        harness.awaitTrue("the windows' end") { session.windowTitles().isEmpty() }
        harness.awaitTrue("the undocking") { session.monitorOf(FOOT) == null }
    }

    /** The compositor must hear the monitor's size last, whichever thread made its `output` first. */
    @Test
    fun aWindowDockedWhileAnotherClosesKeepsTheMonitorsOutput() {
        val guest = Guest()
        dock(guest, FOOT)
        assertNextOutput(guest, 2560)
        lateinit var docking: Thread
        phone.onMeasure.set {
            docking = thread { session.showOnMonitor(FOOT) }
            // Done, or waiting for this one.
            harness.awaitTrue("the docking's output") { docking.state == Thread.State.TERMINATED || docking.state == Thread.State.BLOCKED }
        }
        session.undocked(FOOT)
        docking.join()
        assertNextOutput(guest, PHONE_WIDTH)
        assertNextOutput(guest, 2560)
    }

    @Test
    fun aWindowDockedAsTheGuestStopsIsForgotten() {
        val guest = Guest()
        dock(guest, FOOT)
        assertNextOutput(guest, 2560)
        // The link's thread is busy with a commit, so the stopping session still has a link to send on.
        val link = LinkedBlockingQueue<Thread>()
        val go = CountDownLatch(1)
        firstCommit = {
            link.put(Thread.currentThread())
            // The stop interrupts it.
            while (runCatching { go.await() }.isFailure) Thread.yield()
        }
        guest.compositor { surface(SURFACE, FOOT).full(SURFACE, FOOT, 1, 1, ByteArray(4)) }
        val linkThread = checkNotNull(link.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "no commit" }
        // The first window's close measures the phone for its `output`, before the session drops the rest.
        phone.onMeasure.set { session.showOnMonitor(FOOT) }
        harness.stopGuest()
        harness.awaitTrue("the windows' end") { session.windowTitles().isEmpty() }
        assertEquals("docked again as its guest stopped", WIDE, session.monitorOf(FOOT))
        go.countDown()
        linkThread.join()
        harness.awaitTrue("the gui stream's end") { guest.guiOpen.get() == 0 }
        guest.outputs.clear()

        harness.running.value = true
        assertNextOutput(guest, PHONE_WIDTH)
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun aWindowsTabIsSelectedInTheTerminal() {
        feature()
        session.selectTab(TERM)
        assertEquals(TERM, selected.poll(FeatureHarness.TIMEOUT_MS, TimeUnit.MILLISECONDS))
    }

    private companion object {
        const val FOOT = 4
        const val TERM = 5
        const val SURFACE = 40
        const val PHONE_WIDTH = 1080
        val WIDE = Monitor(displayId = 2, width = 2560, height = 1440, refresh = 74970)

        // A dial stays on this machine: one the feature wrongly started shows well within this.
        const val NO_DIAL_MS = 500L
    }
}

/** A `video` backend that counts its starts and stops, and has the windows and the text input it's given. */
internal class FakeVideo : GuiBackend {
    val starts = AtomicInteger()
    val closes = AtomicInteger()
    override val tabWindows = MutableStateFlow<List<WindowTab>>(emptyList())
    override val ready: StateFlow<Boolean> = MutableStateFlow(false)
    override val launcher: GuiLauncher? = null
    override val canMoveOut = false
    override val closeEndsDesktop = true
    override val appSettings get() = error("not picked")
    override var selectTab: (Int) -> Unit = {}
    override fun config(c: GuiConfig?) {}
    override fun start(dialer: AgentDialer, hashes: Boolean) {
        starts.incrementAndGet()
    }
    override fun guestChanged() {}
    override fun stop(closeWindows: Boolean) {
        if (closeWindows) closes.incrementAndGet()
    }

    override fun tabView(context: Context, id: Int) = error("not picked")
    override fun pageView(context: Context, page: PageHost, window: WindowTab) = error("not picked")
    override fun release(view: View) {
        released++
    }

    /** The window with the text input. */
    var typingIn = 0
    var released = 0
    val fullscreen = HashSet<Int>()
    override fun typing(id: Int) = id == typingIn
    override fun fullscreen(id: Int) = id in fullscreen
    override fun setFullscreen(id: Int, on: Boolean) {
        if (on) fullscreen += id else fullscreen -= id
    }

    override fun surfaceOf(id: Int): WindowSurface? = null
    override fun move(id: Int, tab: String) {}
    override fun requestClose(id: Int) {}
    override fun windowTitles() = emptyList<String>()
    override fun appKey(id: Int) = ""
    override fun hasTouch(id: Int) = false
    override fun stats() = JSONObject()
    override fun dump() = emptyList<String>()
}

private object NoManagedGuest : ManagedGuest {
    override val hasSelections = false
    override val guiSwitch = ""
    override val kept = emptySet<String>()
    override suspend fun packages() = error("not a managed guest")
    override suspend fun run(attr: String, allowBuilds: Boolean) = error("not a managed guest")
    override suspend fun keep(attr: String, allowBuilds: Boolean) = error("not a managed guest")
}
