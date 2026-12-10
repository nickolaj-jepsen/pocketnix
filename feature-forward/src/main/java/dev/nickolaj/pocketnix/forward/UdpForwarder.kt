package dev.nickolaj.pocketnix.forward

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.Datagrams
import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.agent.Protocol
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.agent.open
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One UDP port forward: a socket on the phone, and one agent stream per client address, which `go/internal/agent` ends
 * at the guest's port.
 *
 * - One thread owns the socket and everything about who's a client. It reads datagrams and sleeps until the next client
 *   is due to idle out, so limits are kept to within a wake-up, and with no client it has no timeout at all.
 * - Each client has one more thread, which dials and then reads its stream. Its way up runs on a shared pool only while
 *   it has datagrams queued, so a slow dial or a stuck stream holds up no one else.
 * - A source past [maxFlows] is dropped, as a LAN host can forge any address. A client the guest hasn't answered yet may
 *   lose its slot to a new source after [PROBATION_MS], so a burst of forged sources can't lock real clients out.
 *
 * @param idleMs how long a client may be silent, both ways, before it ends
 * @param maxFlows how many clients at once
 * @throws java.net.BindException when the port can't be had, at once, for the forward list to record
 */
class UdpForwarder(
    private val forward: Forward,
    private val dialer: AgentDialer,
    private val appVersion: String,
    private val idleMs: Long = DEFAULT_IDLE_MS,
    private val maxFlows: Int = DEFAULT_MAX_FLOWS
) : Closeable {
    private val socket: DatagramSocket = bind(forward)
    private val closed = AtomicBoolean(false)

    private val lock = Any()
    private val flows = HashMap<SocketAddress, Flow>()
    private var dialing = 0

    private val uplinkPool = ThreadPoolExecutor(0, maxFlows, UPLINK_KEEPALIVE_MS, TimeUnit.MILLISECONDS, SynchronousQueue()) { r ->
        Thread(r, "udp-${forward.hostPort}-up").apply { isDaemon = true }
    }

    private val droppedQueue = AtomicLong()
    private val droppedCap = AtomicLong()

    @Volatile private var lastProblem: String? = null

    private val reader = Thread(::readLoop, "udp-${forward.hostPort}").apply {
        isDaemon = true
        start()
    }

    init {
        Log.i(TAG, "forward ${forward.name}: udp ${socket.localAddress.hostAddress}:${socket.localPort} → guest :${forward.guestPort}")
    }

    /** Why clients aren't getting through right now, for the forward list, or null. */
    val problem: String? get() = lastProblem

    /** How many clients there are now. */
    val flowCount: Int get() = synchronized(lock) { flows.size }

    /** Datagrams dropped so far: while a client's queue was full, and past the client cap. */
    val droppedQueued: Long get() = droppedQueue.get()
    val droppedPastCap: Long get() = droppedCap.get()

    /** The port bound. */
    val localPort: Int get() = socket.localPort

    private fun readLoop() {
        val buf = ByteArray(Datagrams.MAX_PAYLOAD)
        val packet = DatagramPacket(buf, buf.size)
        var failures = 0
        while (!closed.get()) {
            try {
                socket.soTimeout = reapExpired()
                packet.setLength(buf.size)
                socket.receive(packet)
                failures = 0
                onDatagram(packet)
            } catch (_: SocketTimeoutException) {
                failures = 0
            } catch (e: IOException) {
                if (closed.get() || socket.isClosed) return
                // An error that repeats mustn't spin this thread.
                failures++
                Log.w(TAG, "forward ${forward.name}: ${e.message}")
                sleepQuietly(minOf(ERROR_BACKOFF_MS shl minOf(failures, MAX_BACKOFF_SHIFT), MAX_ERROR_BACKOFF_MS))
            } catch (e: Throwable) {
                Log.e(TAG, "forward ${forward.name}: the socket thread caught", e)
                sleepQuietly(MAX_ERROR_BACKOFF_MS)
            }
        }
    }

    private fun sleepQuietly(ms: Long) {
        runCatching { Thread.sleep(ms) }
    }

    /** Ends clients past their limit, and says how long the socket may wait for the next: milliseconds, or 0 for no limit. */
    private fun reapExpired(): Int {
        val now = now()
        var next = Long.MAX_VALUE
        val expired = ArrayList<Flow>()
        synchronized(lock) {
            for (flow in flows.values) {
                val at = flow.lastActive + idleMs
                if (at <= now) expired += flow else next = minOf(next, at)
            }
            for (flow in expired) flows.remove(flow.source)
        }
        for (flow in expired) flow.end("idle")
        return if (next == Long.MAX_VALUE) 0 else (next - now).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun onDatagram(packet: DatagramPacket) {
        val source = packet.socketAddress
        val flow = synchronized(lock) { flows[source] } ?: newFlow(source) ?: return droppedCap.incrementAndGet().let { logDrop("the client cap") }
        flow.send(packet.data, packet.offset, packet.length)
    }

    private fun logDrop(why: String) {
        val total = droppedCap.get() + droppedQueue.get()
        // One line now and then: a flood would otherwise write one per datagram.
        if (total == 1L || total % DROP_LOG_EVERY == 0L) Log.w(TAG, "forward ${forward.name}: $total datagrams dropped so far, last by $why")
    }

    private fun newFlow(source: SocketAddress): Flow? {
        var evicted: Flow? = null
        val flow = synchronized(lock) {
            // A hung dial's thread outlives its client and can't be taken back, and a forged flood mustn't pile more up.
            if (dialing >= maxFlows) {
                lastProblem = "forward ${forward.name}: $dialing connections to the guest haven't returned"
                return null
            }
            if (flows.size >= maxFlows) {
                evicted = oldestOnProbation()?.also { flows.remove(it.source) } ?: return null
            }
            dialing++
            Flow(source).also { flows[source] = it }
        }
        evicted?.end("a new client needed its slot")
        flow.startDial()
        return flow
    }

    /** The client longest in with no answer from the guest, past its probation. */
    private fun oldestOnProbation(): Flow? {
        val before = now() - minOf(PROBATION_MS, idleMs)
        return flows.values.filter { !it.answered && it.createdAt <= before }.minByOrNull { it.createdAt }
    }

    private fun flowEnded(flow: Flow) {
        synchronized(lock) {
            if (flows[flow.source] === flow) flows.remove(flow.source)
        }
    }

    private fun dialFinished() {
        synchronized(lock) { dialing-- }
    }

    /** Stops listening and ends the clients; the port is free to bind again once this returns, unless the reader hangs past [READER_JOIN_MS]. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        socket.close()
        // The JDK defers a socket's close past a receive blocked on it: the port stays bound until the reader leaves.
        if (Thread.currentThread() !== reader) {
            reader.interrupt()
            runCatching { reader.join(READER_JOIN_MS) }
        }
        val all = synchronized(lock) { flows.values.toList().also { flows.clear() } }
        for (flow in all) flow.end("the forward closed")
        uplinkPool.shutdown()
        Log.i(TAG, "forward ${forward.name}: closed, ${droppedQueue.get()} datagrams dropped at a client's queue and ${droppedCap.get()} past the cap")
    }

    /** One client address. */
    private inner class Flow(val source: SocketAddress) {
        val createdAt = now()

        @Volatile var lastActive = createdAt

        /** The guest has answered this client, so it isn't a forged address's. */
        @Volatile var answered = false

        @Volatile private var stream: AgentStream? = null
        private val ended = AtomicBoolean(false)

        private val queue = ArrayDeque<ByteArray>()
        private var queuedBytes = 0
        private var uplinkRunning = false

        fun startDial() {
            Thread(::run, "udp-${forward.hostPort}-flow").apply { isDaemon = true }.start()
        }

        /** Takes a datagram from the socket thread, which never waits here. */
        fun send(data: ByteArray, offset: Int, count: Int) {
            lastActive = now()
            val encoded = Datagrams.encode(data, offset, count)
            synchronized(this) {
                if (queue.size >= MAX_QUEUED_DATAGRAMS || queuedBytes + encoded.size > MAX_QUEUED_BYTES) {
                    droppedQueue.incrementAndGet()
                    logDrop("a client's full queue")
                    return
                }
                queue.add(encoded)
                queuedBytes += encoded.size
            }
            scheduleUplink()
        }

        private fun scheduleUplink() {
            val start = synchronized(this) {
                if (uplinkRunning || stream == null || queue.isEmpty()) {
                    false
                } else {
                    uplinkRunning = true
                    true
                }
            }
            if (!start) return
            try {
                uplinkPool.execute(::drainUplink)
            } catch (e: Throwable) {
                // Closed, or every thread busy with stuck streams: this client's lost, not the forward.
                synchronized(this) { uplinkRunning = false }
                end("no thread for it: ${e.message}")
            }
        }

        private fun drainUplink() {
            try {
                while (!ended.get()) {
                    val next = synchronized(this) {
                        queue.poll()?.also { queuedBytes -= it.size } ?: run {
                            uplinkRunning = false
                            null
                        }
                    } ?: return
                    val out = stream?.output ?: return
                    // One write, so that writers can't interleave; the output isn't buffered, but flush says so for any that is.
                    out.write(next)
                    out.flush()
                }
            } catch (e: Throwable) {
                end("the stream broke: ${e.message}")
            }
        }

        private fun run() {
            val dialed = try {
                dialer.open(Protocol.hello(Wire.STREAM_UDP, appVersion) { put("port", forward.guestPort) }).first
            } catch (e: AgentException) {
                val why = if (e.code == Wire.CODE_UNKNOWN_STREAM) "the guest's agent is too old for UDP forwards" else "the guest's agent refused it: ${e.message}"
                if (lastProblem == null) Log.w(TAG, "forward ${forward.name}: $why")
                lastProblem = "forward ${forward.name}: $why"
                end("refused")
                return
            } catch (e: Throwable) {
                Log.w(TAG, "forward ${forward.name}: couldn't reach the guest: ${e.message}")
                end("the dial failed")
                return
            } finally {
                dialFinished()
            }
            // The forward or this client may have gone while that dialed.
            stream = dialed
            if (ended.get()) {
                runCatching { dialed.close() }
                return
            }
            lastProblem = null
            scheduleUplink()
            readDown(dialed)
        }

        private fun readDown(from: AgentStream) {
            // Grows only for what the guest sends: at the cap, most clients' datagrams are small.
            var buffer = ByteArray(INITIAL_DOWN_BUFFER)
            val input: InputStream = from.input
            val packet = DatagramPacket(buffer, 0, source)
            try {
                while (!ended.get()) {
                    val n = Datagrams.readLength(input)
                    if (n < 0) break
                    if (n > buffer.size) buffer = ByteArray(minOf(maxOf(n, buffer.size * 2), Datagrams.MAX_PAYLOAD))
                    Datagrams.readPayload(input, buffer, n)
                    lastActive = now()
                    answered = true
                    packet.setData(buffer, 0, n)
                    try {
                        socket.send(packet)
                    } catch (e: IOException) {
                        // That address can't be reached now. Its stream isn't to blame.
                        if (closed.get()) break
                        Log.w(TAG, "forward ${forward.name}: reply: ${e.message}")
                    }
                }
                end("the guest ended it")
            } catch (e: Throwable) {
                end("the stream broke: ${e.message}")
            }
        }

        /** Ends the client: closes its stream, which wakes its reader. Later datagrams from its source start a new one. */
        fun end(why: String) {
            if (!ended.compareAndSet(false, true)) return
            flowEnded(this)
            synchronized(this) {
                queue.clear()
                queuedBytes = 0
            }
            runCatching { stream?.close() }
            Log.d(TAG, "forward ${forward.name}: client ended: $why")
        }
    }

    companion object {
        /** The user docs' figure. */
        const val DEFAULT_IDLE_MS = 120_000L
        const val DEFAULT_MAX_FLOWS = 32

        /** What a client without a guest's answer has before a new source may take its slot at the cap. */
        const val PROBATION_MS = 2_000L

        /** What waits per client, while its stream opens and when it's behind. */
        const val MAX_QUEUED_DATAGRAMS = 64
        const val MAX_QUEUED_BYTES = 512 * 1024

        private const val TAG = "UdpForwarder"
        private const val READER_JOIN_MS = 2_000L
        private const val INITIAL_DOWN_BUFFER = 2048
        private const val UPLINK_KEEPALIVE_MS = 5_000L
        private const val ERROR_BACKOFF_MS = 50L
        private const val MAX_BACKOFF_SHIFT = 6
        private const val MAX_ERROR_BACKOFF_MS = 5_000L
        private const val DROP_LOG_EVERY = 1024L

        private fun now(): Long = System.nanoTime() / 1_000_000

        /** SO_REUSEADDR stays off, as on UDP it'd let another app bind the same port, and the user has to hear about a clash. */
        private fun bind(forward: Forward): DatagramSocket {
            val socket = DatagramSocket(null as SocketAddress?)
            try {
                socket.reuseAddress = false
                socket.bind(InetSocketAddress(bindAddress(forward.lan), forward.hostPort))
                return socket
            } catch (e: Exception) {
                socket.close()
                throw e
            }
        }
    }
}
