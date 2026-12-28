package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.util.DisplayMetrics
import dev.nickolaj.pocketnix.agent.FakeAgent
import dev.nickolaj.pocketnix.agent.FakeConn
import dev.nickolaj.pocketnix.agent.Frames
import dev.nickolaj.pocketnix.core.GuestLifecycle
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.WindowKey
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue

/** A real [GuiSession] against a compositor on a fake agent, and a fake Android. */
abstract class SessionRig {
    private val files = Files.createTempDirectory("shell-windows").toFile()
    protected val main = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue())
    protected val tasks = FakeTasks()
    internal val monitors = FakeMonitors()
    internal val screen = FakeScreen()

    /** What waits before a monitor that refused is asked again, and for one that went. */
    internal val retries = ManualTimer()

    @Volatile protected var guest: GuestRecord = GuestRecord.Local("test", "avf")

    @Volatile protected var missing = emptyList<Requirement>()
    internal val stills = CountingStills()
    protected val session = GuiSession(Phone(), "test", { guest }, NoOverrides, MediaCodecDecoders, { JavaUnpacker }, monitors, tasks, stills::canvas, { screen }, retries) { main.execute(it) }

    protected val picked = LinkedBlockingQueue<WindowKey>()
    protected val pickedByGuest = LinkedBlockingQueue<WindowKey>()

    /** The launches the app told of, by id. */
    protected val launched = CopyOnWriteArrayList<String>()

    private val conns = LinkedBlockingQueue<FakeConn>()

    /** The app's JSON messages. */
    protected val heard = CopyOnWriteArrayList<JSONObject>()
    protected val agent = FakeAgent { c ->
        try {
            Frames.read(c.input)
            conns.put(c)
            while (true) {
                val f = Frames.read(c.input) ?: break
                if (f.type == GuiWire.JSON) heard += JSONObject(String(f.payload))
            }
        } catch (_: IOException) {
        }
    }
    protected lateinit var conn: FakeConn
    private var marks = 0

    init {
        session.requestFocus = { key, byGuest -> (if (byGuest) pickedByGuest else picked).put(key) }
        session.launched = { launched += it }
    }

    private inner class Phone :
        ContextWrapper(null),
        GuestLifecycle {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files

        @Suppress("DEPRECATION")
        override fun getResources(): Resources = object : Resources(null, null, null) {
            override fun getDisplayMetrics() = DisplayMetrics()
        }

        override fun startIfReady(): List<Requirement> = missing
        override val state: StateFlow<VmState> get() = error("not asked")
        override val status: StateFlow<GuestStatus> get() = error("not asked")
        override val guests: StateFlow<List<GuestRecord>> get() = error("not asked")
        override val hostNames: StateFlow<Map<String, String>> get() = error("not asked")
        override fun activate(id: String) = error("not asked")
        override fun switchBlocked() = error("not asked")
    }

    private object NoOverrides : OverrideStore {
        override fun load(): Map<String, AppOverride> = emptyMap()
        override fun save(app: String, o: AppOverride?) {}
    }

    protected class FakeTasks : WindowTasks {
        @Volatile override var visible = true

        @Volatile var mainScreens = 0
        val opened = CopyOnWriteArrayList<Int>()
        val removed = CopyOnWriteArrayList<Int>()

        /** The compositor of each window that has had a notification. */
        val notifiers = ConcurrentHashMap<Int, String>()

        /** The windows whose notification is up, and whether it leads to the main screen. */
        val notified = ConcurrentHashMap<Int, Boolean>()

        override fun open(instance: String, id: Int) {
            opened += id
        }

        override fun has(id: Int, taskId: Int) = false
        override fun toFront(taskId: Int) = false
        override fun remove(id: Int, taskId: Int) {
            removed += id
        }

        override fun notify(instance: String, id: Int, title: String, inApp: Boolean) {
            notified[id] = inApp
            notifiers[id] = instance
        }

        override fun unnotify(id: Int) {
            notified -= id
        }

        override fun showMainScreen() {
            mainScreens++
        }
    }

    protected class Host(override val windowId: Int) : WindowHost {
        @Volatile var dismissed = false

        @Volatile var cursor = ""

        /** What it was told, in order. */
        val fullscreen = CopyOnWriteArrayList<Boolean>()
        override val surface: WindowSurface? = null
        override fun dismiss() {
            dismissed = true
        }

        override fun toplevelChanged() {}
        override fun settingsChanged() {}
        override fun cursor(name: String) {
            cursor = name
        }

        override fun minimize() {}
        override fun fullscreen(on: Boolean) {
            fullscreen += on
        }
    }

    @After
    fun tearDown() {
        session.stop(closeWindows = true)
        session.close()
        agent.close()
        main.shutdownNow()
        files.deleteRecursively()
    }

    protected fun awaitTrue(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S)
        while (!done()) {
            assertTrue("timed out waiting for $what", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    /** Connects, with [replay] as what the guest already has. */
    protected fun connect(instance: String = "i-1", replay: CompositorFrames.() -> Unit = {}) {
        session.start(agent.dialer, hashes = false)
        accept(instance, replay)
    }

    protected fun accept(instance: String, replay: CompositorFrames.() -> Unit = {}) {
        begin(instance, replay)
        guest { ready() }
        awaitTrue("the replay") { session.windows.value.complete }
        settle {}
    }

    /** Takes a connection and sends [replay], which isn't over yet. */
    protected fun begin(instance: String, replay: CompositorFrames.() -> Unit) {
        conn = checkNotNull(conns.poll(TIMEOUT_S, TimeUnit.SECONDS)) { "no connection" }
        guest {
            hello(instance)
            replay()
        }
    }

    protected fun guest(build: CompositorFrames.() -> Unit) = conn.output.run {
        write(CompositorFrames().apply(build).bytes())
        flush()
    }

    /** Sends [build], then waits until the session and its main thread are done with it. */
    protected fun settle(build: CompositorFrames.() -> Unit) {
        val mark = "mark-${++marks}"
        guest {
            build()
            json(JSONObject().put("type", "apps").put("apps", JSONArray().put(JSONObject().put("id", mark).put("name", mark))))
        }
        awaitTrue("the session") { session.catalog.app(mark) != null }
        idle()
    }

    /** Has the guest list the app [id]. */
    protected fun list(id: String) {
        guest { json(JSONObject().put("type", "apps").put("apps", JSONArray().put(JSONObject().put("id", id).put("name", id)))) }
        awaitTrue("the app list") { session.catalog.app(id) != null }
    }

    /** Waits out the main thread's work, and what that posts in turn. */
    protected fun idle() {
        while (!main.submit(Callable { main.queue.isEmpty() }).get(TIMEOUT_S, TimeUnit.SECONDS)) Unit
    }

    protected fun next(q: LinkedBlockingQueue<WindowKey>): WindowKey = checkNotNull(q.poll(TIMEOUT_S, TimeUnit.SECONDS)) { "nothing was picked" }

    protected companion object {
        const val FOOT = 4
        const val TERM = 5
        const val WAITING = 6
        const val SURFACE = 40
        const val TIMEOUT_S = 10L
        internal val WIDE = Monitor(displayId = 2, width = 2560, height = 1440, refresh = 60000, product = "DEL 1 U2722")
    }
}
