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
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where a real [GuiSession] shows its windows with the shell on and off, against a compositor on a fake agent and a fake Android. */
class ShellWindowsTest {
    private val files = Files.createTempDirectory("shell-windows").toFile()
    private val main = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue())
    private val tasks = FakeTasks()
    private val monitors = OneMonitor()

    @Volatile private var guest: GuestRecord = GuestRecord.Local("test", "avf")

    @Volatile private var missing = emptyList<Requirement>()
    private val session = GuiSession(Phone(), "test", { guest }, NoOverrides, MediaCodecDecoders, { JavaUnpacker }, monitors, tasks) { main.execute(it) }

    private val picked = LinkedBlockingQueue<Int>()
    private val pickedByGuest = LinkedBlockingQueue<Int>()

    private val conns = LinkedBlockingQueue<FakeConn>()

    /** The app's JSON messages. */
    private val heard = CopyOnWriteArrayList<JSONObject>()
    private val agent = FakeAgent { c ->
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
    private lateinit var conn: FakeConn
    private var marks = 0

    init {
        session.selectTab = { picked.put(it) }
        session.guestSelectTab = { pickedByGuest.put(it) }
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
        override fun activate(id: String) = error("not asked")
        override fun switchBlocked() = error("not asked")
    }

    private object NoOverrides : OverrideStore {
        override fun load(): Map<String, AppOverride> = emptyMap()
        override fun save(app: String, o: AppOverride?) {}
    }

    private class FakeTasks : WindowTasks {
        @Volatile override var visible = true
        val opened = CopyOnWriteArrayList<Int>()
        val removed = CopyOnWriteArrayList<Int>()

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
        }

        override fun unnotify(id: Int) {
            notified -= id
        }

        override fun showMainScreen() {}
    }

    private class OneMonitor : Monitors {
        override fun first() = Monitor(displayId = 2, width = 2560, height = 1440, refresh = 60000)
        override fun of(displayId: Int) = first()
        override fun listen(changed: (Int) -> Unit, removed: (Int) -> Unit) = Closeable {}
    }

    private class Host(override val windowId: Int) : WindowHost {
        @Volatile var dismissed = false
        override val surface: WindowSurface? = null
        override fun dismiss() {
            dismissed = true
        }

        override fun toplevelChanged() {}
        override fun settingsChanged() {}
        override fun cursor(name: String) {}
        override fun minimize() {}
        override fun fullscreen(on: Boolean) {}
    }

    @After
    fun tearDown() {
        session.stop(closeWindows = true)
        session.close()
        agent.close()
        main.shutdownNow()
        files.deleteRecursively()
    }

    private fun awaitTrue(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S)
        while (!done()) {
            assertTrue("timed out waiting for $what", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
    }

    /** Connects, with [replay] as what the guest already has. */
    private fun connect(instance: String = "i-1", replay: CompositorFrames.() -> Unit = {}) {
        session.start(agent.dialer, hashes = false)
        accept(instance, replay)
    }

    private fun accept(instance: String, replay: CompositorFrames.() -> Unit = {}) {
        conn = checkNotNull(conns.poll(TIMEOUT_S, TimeUnit.SECONDS)) { "no connection" }
        guest {
            hello(instance)
            replay()
            ready()
        }
        awaitTrue("the replay") { session.windows.value.complete }
        settle {}
    }

    private fun guest(build: CompositorFrames.() -> Unit) = conn.output.run {
        write(CompositorFrames().apply(build).bytes())
        flush()
    }

    /** Sends [build], then waits until the session and its main thread are done with it. */
    private fun settle(build: CompositorFrames.() -> Unit) {
        val mark = "mark-${++marks}"
        guest {
            build()
            json(JSONObject().put("type", "apps").put("apps", JSONArray().put(JSONObject().put("id", mark).put("name", mark))))
        }
        awaitTrue("the session") { session.catalog.app(mark) != null }
        idle()
    }

    /** Waits out the main thread's work, and what that posts in turn. */
    private fun idle() {
        while (!main.submit(Callable { main.queue.isEmpty() }).get(TIMEOUT_S, TimeUnit.SECONDS)) Unit
    }

    private fun next(q: LinkedBlockingQueue<Int>): Int = checkNotNull(q.poll(TIMEOUT_S, TimeUnit.SECONDS)) { "nothing was picked" }

    private fun inApp() = session.windows.value.inApp.map { it.id }

    private fun ownTask() = session.windows.value.ownTask.map { it.id }

    @Test
    fun aNewWindowOpensATaskWithTheShellOff() {
        connect()
        settle { toplevel(FOOT, "foot") }
        assertEquals(listOf(FOOT), tasks.opened)
        assertEquals(listOf(FOOT), ownTask())
        assertEquals(emptyList<WindowTab>(), session.tabWindows.value)
    }

    @Test
    fun aTerminalsNewWindowIsPickedWithTheShellOff() {
        connect()
        settle { toplevel(FOOT, "foot", tab = "aaaa") }
        assertEquals(FOOT, next(picked))
        assertEquals(listOf(FOOT), inApp())
    }

    @Test
    fun aNewWindowInTheShellOpensNoTaskAndIsNotPicked() {
        session.shell = true
        connect()
        settle { toplevel(FOOT, "foot").toplevel(TERM, "term", tab = "aaaa") }
        assertEquals(emptyList<Int>(), tasks.opened)
        assertNull(picked.poll())
        assertEquals(listOf(FOOT, TERM), inApp())
        assertEquals(emptyMap<Int, Boolean>(), tasks.notified)
    }

    @Test
    fun aNewShellWindowNotifiesWhilePocketnixIsHidden() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        tasks.visible = false
        settle { toplevel(TERM, "term") }
        assertEquals("only the new one, for the main screen", mapOf(TERM to true), tasks.notified)
    }

    @Test
    fun bindingAWindowTakesBackItsNotification() {
        session.shell = true
        connect()
        tasks.visible = false
        settle { toplevel(FOOT, "foot") }
        assertTrue(session.bindTab(Host(FOOT), FOOT))
        assertEquals(emptyMap<Int, Boolean>(), tasks.notified)
    }

    @Test
    fun aPoppedOutWindowGetsATaskAndNoMoveReachesTheGuest() {
        session.shell = true
        connect { toplevel(FOOT, "foot", tab = "aaaa").toplevel(TERM, "term") }
        session.move(FOOT, "")
        idle()
        assertEquals(listOf(FOOT), tasks.opened)
        assertEquals(listOf(TERM), inApp())
        assertEquals(listOf(FOOT), ownTask())
        assertFalse("the strip can't bind it", session.bindTab(Host(FOOT), FOOT))
        assertTrue(session.bind(Host(FOOT), 7, "i-1", FOOT))
        session.requestClose(TERM)
        awaitTrue("the close, sent after") { heard.any { it.optString("type") == "close" } }
        assertFalse(heard.any { it.optString("type") == "move" })
    }

    @Test
    fun aWindowMovedBackIsPickedAndItsTaskEnds() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        session.popOut(FOOT)
        idle()
        val activity = Host(FOOT)
        assertTrue(session.bind(activity, 7, "i-1", FOOT))
        session.move(FOOT, "aaaa")
        assertEquals(FOOT, next(picked))
        assertTrue(activity.dismissed)
        assertEquals(listOf(FOOT), inApp())
        assertTrue(session.bindTab(Host(FOOT), FOOT))
    }

    @Test
    fun aPoppedOutWindowStaysOutOverAReconnect() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        session.popOut(FOOT)
        conn.output.close()
        awaitTrue("the drop") { !session.windows.value.complete }
        assertEquals("kept, though it can't be told", listOf(FOOT), ownTask())
        accept("i-1") { toplevel(FOOT, "foot") }
        assertEquals(listOf(FOOT), ownTask())
    }

    @Test
    fun aNewCompositorsWindowOfAPoppedOutIdIsInTheShell() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        session.popOut(FOOT)
        conn.output.close()
        awaitTrue("the drop") { !session.windows.value.complete }
        accept("i-2") { toplevel(FOOT, "other") }
        assertEquals(listOf("other" to "i-2"), session.windows.value.inApp.map { it.title to it.instance })
        assertEquals(emptyList<Int>(), ownTask())
    }

    @Test
    fun turningTheShellOnTakesInWhatHasNoTask() {
        connect { toplevel(FOOT, "foot").toplevel(TERM, "term", tab = "aaaa").toplevel(WAITING, "waiting") }
        assertTrue(session.bind(Host(FOOT), 7, "i-1", FOOT))
        session.shell = true
        assertEquals(listOf(TERM, WAITING), inApp())
        assertEquals(listOf(FOOT), ownTask())
    }

    @Test
    fun turningTheShellOffGivesEachWindowItsOldPlace() {
        session.shell = true
        connect { toplevel(FOOT, "foot").toplevel(TERM, "term", tab = "aaaa") }
        session.popOut(TERM)
        idle()
        val activity = Host(TERM)
        assertTrue(session.bind(activity, 7, "i-1", TERM))
        tasks.opened.clear()
        session.shell = false
        idle()
        assertEquals(listOf(FOOT), tasks.opened)
        assertTrue("its terminal's tab has it", activity.dismissed)
        assertEquals(listOf(TERM), session.tabWindows.value.map { it.id })
    }

    @Test
    fun aGuestsActivationIsNotTheUsersPick() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        guest { json(JSONObject().put("type", "activate").put("window", FOOT)) }
        assertEquals(FOOT, next(pickedByGuest))
        assertNull(picked.poll())
    }

    @Test
    fun aDockedWindowPopsOutOfTheShell() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        session.showOnMonitor(FOOT)
        idle()
        assertEquals(listOf(FOOT), tasks.opened)
        assertEquals(2, session.monitorOf(FOOT)?.displayId)
        session.popIn(FOOT)
        assertNull(session.monitorOf(FOOT))
    }

    @Test
    fun aLateUnbindLeavesTheNewerHost() {
        session.shell = true
        connect { toplevel(FOOT, "foot") }
        val old = Host(FOOT)
        val new = Host(FOOT)
        assertTrue(session.bindTab(old, FOOT))
        assertTrue(session.bindTab(new, FOOT))
        assertTrue(old.dismissed)
        session.unbind(old, userClosed = false)
        session.unbind(old, userClosed = false)
        session.windowState(new, WindowState(FOOT, 640, 480, 1f, focused = true, visible = true, maximized = true))
        awaitTrue("the newer host's state") { heard.any { it.optString("type") == "window" && it.optInt("width") == 640 } }
        assertFalse(new.dismissed)
    }

    @Test
    fun aPageOfAnEarlierCompositorsWindowBindsNoOther() {
        session.shell = true
        connect(instance = "i-2") { toplevel(FOOT, "foot") }
        assertFalse(session.bindTab(Host(FOOT), FOOT, "i-1"))
        assertTrue(session.bindTab(Host(FOOT), FOOT, "i-2"))
    }

    @Test
    fun whoHearsOfReadyHoldsUpNoOneElse() {
        val asked = CountDownLatch(1)
        val free = CompletableFuture<Boolean>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        try {
            scope.launch {
                session.ready.first { it }
                // Another thread asks the session something meanwhile, as input does.
                thread {
                    session.windowTitles()
                    asked.countDown()
                }
                free.complete(asked.await(TIMEOUT_S / 2, TimeUnit.SECONDS))
            }
            connect()
            assertTrue(free.get(TIMEOUT_S, TimeUnit.SECONDS))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aWindowSaysWhatOpenedItAndWhere() {
        connect { toplevel(FOOT, "foot", app = "foot.desktop") }
        settle { toplevel(TERM, "term", app = "term.desktop", launch = "l-1", tab = "aaaa") }
        val local = GuestRecord.LOCAL_ID
        assertEquals(
            listOf(WindowTab(TERM, "aaaa", "term", app = "term.desktop", launch = "l-1", host = local, instance = "i-1", restored = false)),
            session.windows.value.inApp
        )
        assertEquals(
            listOf(WindowTab(FOOT, "", "foot", app = "foot.desktop", launch = "", host = local, instance = "i-1", restored = true)),
            session.windows.value.ownTask
        )
    }

    @Test
    fun aWindowKeepsTheGuestItWasMadeIn() {
        connect { toplevel(FOOT, "foot") }
        guest = GuestRecord.Remote("desk", "Desk", GuestRecord.Transport.TCP, "h", 1, "", "", null)
        settle { toplevel(FOOT, "renamed").toplevel(TERM, "term") }
        assertEquals(listOf("renamed" to GuestRecord.LOCAL_ID, "term" to GuestRecord.LOCAL_ID), session.windows.value.ownTask.map { it.title to it.host })
    }

    @Test
    fun aStillIsTheWindowsSizeAtItsScale() {
        connect { toplevel(FOOT, "foot", width = 8, height = 4) }
        assertNull("nothing drawn yet", session.stillOf(FOOT, 0.5f))
        settle { surface(SURFACE, FOOT).full(SURFACE, FOOT, 8, 4, ByteArray(8 * 4 * 4) { 9 }) }
        val still = checkNotNull(session.stillOf(FOOT, 0.5f))
        assertEquals(4 to 2, still.width to still.height)
        assertNull("no such window", session.stillOf(TERM, 0.5f))
    }

    @Test
    fun openingAnAppRaisesItsNewestWindow() {
        session.shell = true
        connect { toplevel(FOOT, "one", app = "foot").toplevel(TERM, "two", app = "foot").toplevel(WAITING, "other", app = "gtk") }
        assertEquals(AppOpening.Raised(TERM), session.openApp("foot"))
        assertEquals(TERM, next(picked))
    }

    @Test
    fun openingAnAppWithoutAWindowLaunchesIt() {
        connect()
        val opening = session.openApp("foot") as AppOpening.Launched
        assertEquals("foot", opening.launch.app)
        awaitTrue("the launch") { heard.any { it.optString("type") == "launch" && it.optString("id") == opening.launch.id } }
    }

    @Test
    fun aNewWindowOrAnActionLaunchesAnOpenApp() {
        connect { toplevel(FOOT, "one", app = "foot") }
        assertTrue(session.openApp("foot", newWindow = true) is AppOpening.Launched)
        assertEquals("private", (session.openApp("foot", action = "private") as AppOpening.Launched).launch.action)
    }

    @Test
    fun openingAnAppSaysWhatTheGuestStillNeeds() {
        missing = listOf(Requirement("avf.grant.manage", satisfied = false, fix = "grant it"))
        assertEquals(AppOpening.Missing(missing), session.openApp("foot"))
    }

    private companion object {
        const val FOOT = 4
        const val TERM = 5
        const val WAITING = 6
        const val SURFACE = 40
        const val TIMEOUT_S = 10L
    }
}
