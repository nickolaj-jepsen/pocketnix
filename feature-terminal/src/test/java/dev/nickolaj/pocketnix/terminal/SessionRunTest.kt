package dev.nickolaj.pocketnix.terminal

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What [SessionRun] promises whatever the engine, on one that only records. */
class SessionRunTest {
    private val log = mutableListOf<String>()

    private inner class Engine(override val sliceBytes: Int = 8, override val messageNs: Long = 0) : RunEngine {
        val taken = StringBuilder()
        var causes: (String) -> Unit = {}
        var next = RunEngine.Frame.SHOWN

        override fun take(bytes: ByteArray, count: Int) {
            val text = String(bytes, 0, count)
            log += "take:$text"
            causes(text)
            taken.append(text)
        }

        override fun frame() = next

        override fun endHold() {
            log += "endHold"
        }

        override fun abortSequence() {
            log += "abort"
        }

        override fun toTextEnd() = "<below>"
    }

    /** The main thread's queue, run by hand. */
    private class Turns : RunScheduler {
        val posted = ArrayDeque<Runnable>()
        val delayed = mutableListOf<Pair<Runnable, Long>>()

        override fun post(message: Runnable) {
            posted += message
        }

        override fun postDelayed(message: Runnable, ms: Long) {
            delayed += message to ms
        }

        override fun cancel(message: Runnable) {
            delayed.removeAll { it.first === message }
        }

        fun runAll() {
            while (posted.isNotEmpty()) posted.removeFirst().run()
        }

        fun fireTimeout() = delayed.removeAt(0).first.run()
    }

    private open class Backend : TerminalBackend {
        lateinit var sink: TerminalBackend.Sink
        val started = mutableListOf<List<Int>>()
        val resizes = mutableListOf<List<Int>>()
        var closes = 0
        var disconnects = 0

        /** Set, a write waits on it, after telling [writing]. */
        @Volatile var hold: CountDownLatch? = null
        val writing = CountDownLatch(1)
        private val typed = ByteArrayOutputStream()

        override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) {
            started += listOf(columns, rows, cellWidthPixels, cellHeightPixels)
            this.sink = sink
        }

        override fun write(data: ByteArray, offset: Int, count: Int) {
            hold?.let {
                writing.countDown()
                it.await()
            }
            synchronized(typed) { typed.write(data, offset, count) }
        }

        override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
            resizes += listOf(columns, rows, cellWidthPixels, cellHeightPixels)
        }

        override fun close() {
            closes++
        }

        override fun disconnect() {
            disconnects++
        }

        fun out(text: String) = text.toByteArray().let { sink.onOutput(it, 0, it.size) }

        fun replay(text: String) = text.toByteArray().let { sink.onReplay(it, 0, it.size) }

        fun typed() = synchronized(typed) { typed.toString(Charsets.UTF_8.name()) }

        fun typedBytes() = synchronized(typed) { typed.size() }
    }

    private inner class Events : TerminalModel.Listener {
        var throwing = false

        private fun told(what: String) {
            log += what
            check(!throwing) { what }
        }

        override fun screenChanged() = told("screen")
        override fun titleChanged() = told("title")
        override fun finished() = told("finished")
        override fun bell() = told("bell")
        override fun notify(title: String?, body: String) = told("notify:$title:$body")
        override fun copy(text: String) = told("copy:$text")
        override fun colorsChanged() = told("colors")
    }

    private val turns = Turns()
    private val events = Events()
    private val counters = TerminalCounters()

    private fun run(engine: Engine, backend: TerminalBackend) = SessionRun(engine, backend, counters, turns) { events }.also { it.resize(80, 24, 10, 20) }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(5)
        }
    }

    @Test
    fun theFirstSizeStartsTheBackendAndOnlyAChangeIsTold() {
        val backend = Backend()
        val run = run(Engine(), backend)
        assertEquals(listOf(listOf(80, 24, 10, 20)), backend.started)
        run.resize(80, 24, 10, 20)
        assertEquals(emptyList<List<Int>>(), backend.resizes)
        run.resize(80, 24, 11, 22)
        assertEquals(listOf(listOf(80, 24, 11, 22)), backend.resizes)
    }

    @Test
    fun aBurstOfOutputAsksForOneMessageUntilItsTaken() {
        val backend = Backend()
        run(Engine(), backend)
        repeat(5) { backend.out("a") }
        assertEquals(1, turns.posted.size)
        turns.runAll()
        backend.out("a")
        assertEquals(1, turns.posted.size)
    }

    @Test
    fun aMessageTakesOneSliceAndAsksForTheNext() {
        val backend = Backend()
        val engine = Engine(sliceBytes = 4)
        run(engine, backend)
        backend.out("abcdefghij")
        turns.posted.removeFirst().run()
        assertEquals("abcd", engine.taken.toString())
        assertEquals(1, turns.posted.size)
        turns.runAll()
        assertEquals("abcdefghij", engine.taken.toString())
    }

    @Test
    fun aMessageWithTimeTakesSlicesUntilNothingIsLeft() {
        val backend = Backend()
        val engine = Engine(sliceBytes = 4, messageNs = TimeUnit.MINUTES.toNanos(1))
        run(engine, backend)
        backend.out("abcdefghij")
        turns.posted.removeFirst().run()
        assertEquals("abcdefghij", engine.taken.toString())
        assertEquals(10L, counters.bytesAppended)
        assertEquals(1L, counters.appends)
    }

    @Test
    fun aMessageMakesOneCopyAndOneNotificationTheLastOfEach() {
        val backend = Backend()
        val engine = Engine(sliceBytes = 1, messageNs = TimeUnit.MINUTES.toNanos(1))
        val run = run(engine, backend)
        engine.causes = {
            run.copy(it)
            run.notify(null, it)
        }
        backend.out("abc")
        turns.runAll()
        assertEquals(listOf("copy:c", "notify:null:c"), log.filter { it.startsWith("copy") || it.startsWith("notify") })
    }

    @Test
    fun aReplayIsShownButAnswersRingsNotifiesAndCopiesNothing() {
        val backend = Backend()
        val engine = Engine()
        val run = run(engine, backend)
        engine.causes = {
            run.reply("answer to $it;".toByteArray())
            run.bell()
            run.notify(null, it)
            run.copy(it)
            run.titleChanged()
            run.colorsChanged()
        }
        backend.replay("old")
        backend.out("new")
        turns.runAll()
        await("the live answer") { backend.typed() == "answer to new;" }
        assertEquals(
            listOf("take:old", "title", "colors", "screen", "take:new", "bell", "title", "colors", "copy:new", "notify:null:new", "screen"),
            log
        )
    }

    @Test
    fun aHeldFrameTellsNothingAndItsTimeoutIsSetOnce() {
        val backend = Backend()
        val engine = Engine().apply { next = RunEngine.Frame.HELD }
        run(engine, backend)
        backend.out("a")
        turns.runAll()
        backend.out("b")
        turns.runAll()
        assertFalse("screen" in log)
        assertEquals(listOf(1000L), turns.delayed.map { it.second })

        turns.fireTimeout()
        assertEquals(listOf("endHold", "screen"), log.takeLast(2))
    }

    @Test
    fun aReleasedFrameIsShownAndItsTimeoutGoes() {
        val backend = Backend()
        val engine = Engine().apply { next = RunEngine.Frame.HELD }
        run(engine, backend)
        backend.out("a")
        turns.runAll()
        engine.next = RunEngine.Frame.SHOWN
        backend.out("b")
        turns.runAll()
        assertEquals(1, log.count { it == "screen" })
        assertEquals(0, turns.delayed.size)
    }

    @Test
    fun aFrameReleasedAndHeldAgainIsShownAndTheNewHoldHasItsOwnTime() {
        val backend = Backend()
        val engine = Engine().apply { next = RunEngine.Frame.HELD }
        run(engine, backend)
        backend.out("a")
        turns.runAll()
        val first = turns.delayed.single()
        engine.next = RunEngine.Frame.HELD_AGAIN
        backend.out("b")
        turns.runAll()
        assertEquals(1, log.count { it == "screen" })
        assertFalse("the first hold's timeout is gone", turns.delayed.single() === first)
    }

    @Test
    fun theEndComesAfterTheOutputBeforeItInMessagesOfTheSameBound() {
        val backend = Backend()
        val engine = Engine(sliceBytes = 4)
        val run = run(engine, backend)
        backend.out("abcdefgh")
        backend.sink.onExit(3, null)
        turns.posted.removeFirst().run()
        assertTrue(run.running)
        turns.runAll()
        assertFalse(run.running)
        assertEquals(
            listOf("take:abcd", "screen", "take:efgh", "screen", "abort", "endHold", "take:<below>", "take:\r\n[Process completed (code 3) - press Enter to close]", "screen", "finished"),
            log
        )
    }

    @Test
    fun theEndWordsNameTheReasonElseTheStatus() {
        fun words(status: Int?, reason: String?): String {
            log.clear()
            val backend = Backend()
            run(Engine(), backend)
            backend.sink.onExit(status, reason)
            turns.runAll()
            return log.single { it.startsWith("take:\r\n") }.substringAfter('[').substringBefore(']')
        }
        assertEquals("Process completed - press Enter to close", words(0, null))
        assertEquals("Process completed - press Enter to close", words(null, null))
        assertEquals("Process completed (code 3) - press Enter to close", words(3, null))
        assertEquals("Process completed (signal 9) - press Enter to close", words(-9, null))
        assertEquals("the reason says itself what Enter does", "why\r\nenter", words(3, "why\nenter"))
    }

    @Test
    fun onlyTheFirstEndCountsAndOutputAfterItIsRefused() {
        val backend = Backend()
        val engine = Engine()
        run(engine, backend)
        backend.sink.onExit(null, "first")
        backend.sink.onExit(null, "second")
        assertFalse(backend.out("late"))
        turns.runAll()
        assertTrue("first" in engine.taken && "second" !in engine.taken && "late" !in engine.taken)
        assertEquals(1, log.count { it == "finished" })
    }

    @Test
    fun anEndDuringAHoldDropsItsTimeout() {
        val backend = Backend()
        val engine = Engine().apply { next = RunEngine.Frame.HELD }
        run(engine, backend)
        backend.out("a")
        backend.sink.onExit(0, null)
        turns.runAll()
        assertEquals(0, turns.delayed.size)
        assertEquals(listOf("screen", "finished"), log.takeLast(2))
    }

    @Test
    fun outputTheEngineThrowsOnIsLostAlone() {
        val backend = Backend()
        val engine = Engine()
        val run = run(engine, backend)
        engine.causes = { check(it != "bad") }
        backend.out("bad")
        turns.runAll()
        assertEquals(listOf("take:bad", "abort", "screen"), log)
        backend.out("good")
        turns.runAll()
        assertEquals("good", engine.taken.toString())
        assertTrue(run.running)
    }

    @Test
    fun aListenerThatThrowsMissesNoLaterOutputNorTheEnd() {
        val backend = Backend()
        val engine = Engine(sliceBytes = 4)
        val run = run(engine, backend)
        engine.causes = { run.bell() }
        events.throwing = true
        backend.out("abcdefgh")
        backend.sink.onExit(0, null)
        turns.runAll()
        assertTrue(engine.taken.startsWith("abcdefgh"))
        assertFalse(run.running)
        assertEquals("finished", log.last())
    }

    @Test
    fun aBackendThatThrowsOnStartEndsTheSessionWithTheReason() {
        val engine = Engine()
        val run = run(
            engine,
            object : Backend() {
                override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) = error("no such thing")
            }
        )
        turns.runAll()
        assertFalse(run.running)
        assertTrue("no such thing" in engine.taken)
    }

    @Test
    fun aBackendThatThrowsOnResizeDisconnectOrCloseStaysInside() {
        val backend = object : Backend() {
            override fun resize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) = error("resize")
            override fun disconnect() = error("disconnect")
            override fun close() = error("close")
        }
        val run = run(Engine(), backend)
        run.resize(100, 24, 10, 20)
        run.disconnect()
        run.finish()
        assertTrue("it runs until the backend reports", run.running)
        backend.sink.onExit(0, null)
        turns.runAll()
        assertEquals("finished", log.last())
    }

    @Test
    fun aFailedWriteDisconnectsRatherThanLeavingATabThatTakesNoKeys() {
        val writes = mutableListOf<String>()
        val dropped = CountDownLatch(1)
        val backend = object : Backend() {
            override fun write(data: ByteArray, offset: Int, count: Int) {
                synchronized(writes) { writes += String(data, offset, count) }
                throw IllegalStateException("not an IOException")
            }

            override fun disconnect() {
                dropped.countDown()
                sink.onExit(null, "lost")
            }
        }
        val run = run(Engine(), backend)
        run.send("first".toByteArray())
        assertTrue(dropped.await(5, TimeUnit.SECONDS))
        run.send("second".toByteArray())
        await("the end") { turns.posted.isNotEmpty() }
        turns.runAll()
        assertFalse(run.running)
        assertEquals("nothing may follow what was cut", listOf("first"), synchronized(writes) { writes.toList() })
    }

    @Test
    fun aWriteThatFailsAsTheProgramEndsLeavesTheEndAsItWas() {
        val writer = AtomicReference<Thread>()
        val backend = object : Backend() {
            override fun write(data: ByteArray, offset: Int, count: Int) {
                writer.set(Thread.currentThread())
                sink.onExit(3, null)
                throw IOException("broken pipe")
            }
        }
        val engine = Engine()
        val run = run(engine, backend)
        run.send("late".toByteArray())
        await("the end") { turns.posted.isNotEmpty() }
        turns.runAll()
        writer.get().join(5_000)
        assertFalse(writer.get().isAlive)
        assertEquals(0, backend.disconnects)
        assertTrue("code 3" in engine.taken)
    }

    @Test
    fun nothingOfTheEndedBackendReachesTheResumedSession() {
        val old = Backend()
        val engine = Engine()
        val run = run(engine, old)
        assertFalse("a running session doesn't resume", run.resume(Backend()))
        old.sink.onExit(null, "lost")
        turns.runAll()
        run.send("press".toByteArray())

        val next = Backend()
        assertTrue(run.resume(next))
        assertEquals(listOf(listOf(80, 24, 10, 20)), next.started)
        engine.taken.clear()
        assertFalse(old.out("late"))
        old.sink.onExit(0, null)
        next.out("fresh")
        turns.runAll()
        assertEquals("fresh", engine.taken.toString())
        assertTrue(run.running)
        run.send("typed".toByteArray())
        await("the input") { next.typed() == "typed" }
    }

    @Test
    fun aSessionResumedOnABackendThatEndsInItsStartHasEndedAtOnce() {
        val old = Backend()
        val engine = Engine()
        val run = run(engine, old)
        old.sink.onExit(null, "lost")
        turns.runAll()
        engine.taken.clear()

        val ended = object : TerminalBackend by QuietBackend() {
            override fun start(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int, sink: TerminalBackend.Sink) = sink.onExit(null, "gone")
        }
        assertTrue(run.resume(ended))
        assertFalse(run.running)
        turns.runAll()
        assertEquals("the end is told once", 1, Regex("gone").findAll(engine.taken).count())
    }

    @Test
    fun inputTheEndedBackendLeftUnsentDoesntReachTheNext() {
        val old = Backend()
        val release = CountDownLatch(1)
        old.hold = release
        val run = run(Engine(), old)
        run.send("first".toByteArray())
        assertTrue("the writer's in the first write", old.writing.await(5, TimeUnit.SECONDS))
        run.send("queued".toByteArray())
        old.sink.onExit(null, "lost")
        turns.runAll()

        val next = Backend()
        assertTrue(run.resume(next))
        release.countDown()
        await("the old writer's last write") { old.typed() == "first" }
        run.send("typed".toByteArray())
        await("the new input") { next.typed() == "typed" }
    }

    @Test
    fun inputPastTheBoundIsDroppedAndLaterInputArrives() {
        val backend = Backend()
        val release = CountDownLatch(1)
        backend.hold = release
        val run = run(Engine(), backend)
        run.send("x".toByteArray())
        assertTrue("the writer's in the first write", backend.writing.await(5, TimeUnit.SECONDS))
        val room = 8 * 1024 * 1024
        run.send(ByteArray(room))
        run.send("dropped".toByteArray())
        release.countDown()
        await("what fits") { backend.typedBytes() == 1 + room }
        run.send("later".toByteArray())
        await("the later input") { backend.typedBytes() == 1 + room + "later".length }
        assertTrue(backend.typed().endsWith("later"))
    }

    @Test
    fun aReplayAndLiveOutputInOneMessageStayApart() {
        val backend = Backend()
        val engine = Engine(sliceBytes = 64, messageNs = TimeUnit.MINUTES.toNanos(1))
        val run = run(engine, backend)
        engine.causes = { run.copy(it) }
        backend.out("live")
        backend.replay("old")
        turns.runAll()
        assertEquals(listOf("take:live", "take:old", "copy:live", "screen"), log)
    }

    @Test
    fun aBackendAheadOfTheMainThreadBlocksAndTheEndWakesIt() {
        val backend = Backend()
        run(Engine(), backend)
        val returned = CountDownLatch(1)
        val writer = Thread {
            backend.sink.onOutput(ByteArray(1 shl 20), 0, 1 shl 20)
            returned.countDown()
        }
        writer.start()
        await("the writer to block") { writer.state == Thread.State.WAITING }
        backend.sink.onExit(null, "gone")
        turns.posted.removeFirst().run()
        assertTrue("still blocked after the end", returned.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun finishAndDisconnectAskTheBackendWhileTheSessionRuns() {
        val backend = Backend()
        val run = run(Engine(), backend)
        run.disconnect()
        assertEquals(0 to 1, backend.closes to backend.disconnects)
        run.finish()
        assertEquals(1 to 1, backend.closes to backend.disconnects)
        assertTrue(run.running)
        backend.sink.onExit(0, null)
        turns.runAll()
        assertFalse(run.running)
        val closes = backend.closes
        run.finish()
        run.disconnect()
        assertEquals(closes to 1, backend.closes to backend.disconnects)
    }

    @Test
    fun aSessionThatNeverStartedDoesntResume() {
        assertFalse(SessionRun(Engine(), Backend(), counters, turns) { events }.resume(Backend()))
    }
}
