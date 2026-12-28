package dev.nickolaj.pocketnix.engine.remote

import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import dev.nickolaj.pocketnix.core.LinkFailure
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import java.security.PublicKey
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.math.min
import net.schmizz.keepalive.KeepAliveRunner
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.Connection
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.connection.channel.ChannelInputStream
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.direct.AbstractDirectChannel
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.Signal
import net.schmizz.sshj.transport.DisconnectListener
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.keyprovider.KeyPairWrapper

/** The machine's host key isn't the one pinned, or none is yet: only the user can say it's right (D19). */
internal class HostKeyRefused(val refusal: HostKeyRefusal) : IOException("the host key isn't the pinned one")

/** The machine refused the app's key: retrying can't help until someone authorizes it. */
internal class KeyNotAuthorized(cause: Throwable) : IOException("the machine refused the app's key", cause)

/** The machine gave no usable answer to where its agent's socket is, and asking again would run its shell again: only the user can say try. */
class NoSocketAnswer(message: String) : IOException(message)

/** The app's own key can't be used. */
internal class NoClientKey(message: String, cause: Throwable) : IOException(message, cause)

/** How long a connect, or a wait on the machine's answer, may take. */
internal const val SSH_TIMEOUT_MS = 15_000

private const val KEEPALIVE_S = 15
private const val KEEPALIVE_MISSES = 3

// A path and what a login shell's startup files may say first, and no more.
private const val MAX_SOCKET_ANSWER = 4096

// Through sh: the user's login shell needn't speak POSIX. nix/remote-test.nix runs this same string against a real session.
const val SOCKET_QUESTION = "sh -c 'echo \"\${XDG_RUNTIME_DIR:-/run/user/\$(id -u)}\"'"

// A channel's close waits on the machine's answer, and a stuck machine mustn't hold up the next one's.
private val closing = Executors.newCachedThreadPool { r -> Thread(r, "ssh-close").apply { isDaemon = true } }
private val watchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ssh-watchdog").apply { isDaemon = true } }

/**
 * An OpenSSH `direct-streamlocal@openssh.com` channel (OpenSSH PROTOCOL 2.4) to the
 * unix socket at [path], whose ending never waits on the machine and whose writers
 * wait for its window outside anything sshj's reader thread needs.
 */
internal class DirectStreamLocalChannel(conn: Connection, private val path: String) : AbstractDirectChannel(conn, "direct-streamlocal@openssh.com") {
    private val receiving = Any()

    @Volatile private var abandoned = false

    @Volatile private var ended = false

    // The reserved originator string and port follow the socket path.
    override fun buildOpenReq(): SSHPacket = super.buildOpenReq().putString(path).putString("").putUInt32(0)

    // Data for a stream at EOF makes sshj kill the whole connection, and the machine's sends cross our close.
    override fun receiveInto(stream: ChannelInputStream, buf: SSHPacket) = synchronized(receiving) {
        if (!abandoned) super.receiveInto(stream, buf)
    }

    /** Ends [getInputStream] for its reader at once, sending nothing: only [close] tells the machine. */
    fun abandon() {
        synchronized(receiving) {
            abandoned = true
            (inputStream as ChannelInputStream).eof()
        }
        end()
    }

    override fun closeAllStreams() {
        end()
        super.closeAllStreams()
    }

    override fun notifyError(error: SSHException) {
        end()
        super.notifyError(error)
    }

    private fun end() {
        ended = true
        // Only growth wakes Window.Remote's waiter, which then finds [ended].
        rwin?.expand(1)
    }

    /**
     * Waits until the machine's window has room, and returns how much.
     *
     * sshj's own wait would hold the output stream's monitor, which its reader thread
     * takes when this channel ends, stalling every other channel; and it gives up
     * after the connection's timeout, which a slow program on the other side can outlast.
     */
    fun awaitRoom(): Long {
        while (true) {
            if (ended) throw IOException("the stream has ended")
            try {
                val room = rwin.awaitExpansion(0)
                if (ended) throw IOException("the stream has ended")
                return room
            } catch (e: ConnectionException) {
                if (Thread.currentThread().isInterrupted) throw e
            }
        }
    }
}

/** A channel as an agent stream: writes go out at once, as a socket's do, and [close] does no I/O on its caller's thread. */
private class ChannelStream(private val ch: DirectStreamLocalChannel) : AgentStream {
    private val closed = AtomicBoolean()

    override val input: InputStream = ch.inputStream

    override val output: OutputStream = object : OutputStream() {
        private val out = ch.outputStream

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            val end = off + len
            while (at < end) {
                // Up to the room there is, so sshj's write never waits for the window itself.
                val n = min(min((end - at).toLong(), ch.awaitRoom()), ch.remoteMaxPacketSize.toLong()).toInt()
                out.write(b, at, n)
                // sshj holds writes back until a flush, which some of the app's writers never do.
                out.flush()
                at += n
            }
        }

        override fun close() = shutdownOutput()
    }

    // ChannelOutputStream.close sends CHANNEL_EOF and leaves the channel readable.
    override fun shutdownOutput() = runCatching { ch.outputStream.close() }.let {}

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        ch.abandon()
        closing.execute { runCatching { ch.close() } }
    }
}

/** Accepts only a host key whose fingerprint is [pinned], and remembers the one it saw. */
private class PinnedHostKey(private val pinned: String?) : HostKeyVerifier {
    @Volatile var seen: String? = null

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        seen = sshFingerprint(key)
        return seen == pinned
    }

    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
}

/**
 * Why sshj's reader thread ended [ssh]'s transport. sshj starts its reader before the key
 * exchange, so the reader can end the transport (on a peer's DISCONNECT, say) while the
 * connecting thread starts the exchange, which then fails with what that thread met
 * instead: a closed socket, or "Not connected". [explain] gives such a failure the reader's
 * reason, so how a connect ends doesn't depend on which thread ran first.
 */
private class TransportEnd(private val ssh: SSHClient) : DisconnectListener {
    @Volatile private var reason: DisconnectReason? = null

    override fun notifyDisconnect(reason: DisconnectReason, message: String?) {
        // The app's own disconnect is no reason for a failure it interrupts.
        if (this.reason == null && reason != DisconnectReason.BY_APPLICATION) this.reason = reason
        // Before sshj delivers the error to the exchange: delivery takes the lock that a KEXINIT
        // stuck on a full socket holds, and an exchange starting after delivery clears the error
        // and waits out its timeout unless its write fails. No goodbye goes out.
        runCatching { ssh.socket?.close() }
    }

    /** [e], or the reader's reason if it ended the transport first; never the peer's text. */
    fun explain(e: Exception): Exception {
        val r = reason
        if (r == null || r == DisconnectReason.UNKNOWN) return e
        if (e is SSHException && e.disconnectReason != DisconnectReason.UNKNOWN) return e
        return TransportException(r, "the transport ended first", e)
    }
}

/**
 * One SSH connection to [record]'s machine, made when first needed and again after
 * it drops, every time checked against the record's pinned host key; each [dial] is
 * one channel on it to the agent's socket.
 *
 * A record with no socket path asks the machine for its user's runtime directory.
 */
internal class SshDialer(
    private val record: GuestRecord.Remote,
    private val keys: SshKeys,
    private val socketFactory: SocketFactory,
    private val timeoutMs: Int,
    /** A connection failed in a way retrying can't fix: a [HostKeyRefused], [KeyNotAuthorized] or [NoSocketAnswer]. */
    private val onFatal: (IOException) -> Unit,
    /** How the last dial went: why it failed, or null. */
    private val onDial: (LinkFailure?) -> Unit = {},
    /** What a record with no socket path asks the machine. */
    private val socketQuestion: String = SOCKET_QUESTION,
    /** How long the connection may be quiet before ssh asks after the machine. */
    private val keepaliveS: Int = KEEPALIVE_S
) : RemoteDialer {
    private val lock = Any()
    private var connected: SSHClient? = null
    private var socketPath: String? = record.socketPath.ifBlank { null }

    // Outside [lock], which a connect in progress holds: [close] has to reach that one's socket.
    @Volatile private var latest: SSHClient? = null

    @Volatile private var closed = false

    // There was a connection once, so a failure to make one is a loss.
    @Volatile private var reached = false

    /** The connection, made now if there is none. @throws IOException when it can't be */
    fun connect() {
        synchronized(lock) { client() }
    }

    override fun dial(): AgentStream = try {
        val (ssh, socket) = synchronized(lock) { client().let { it to socketOn(it) } }
        val ch = DirectStreamLocalChannel(ssh.connection, socket)
        // sshj's own timeout doesn't cover a write stuck on a dead network's full socket.
        val stuck = watchdog.schedule({ runCatching { ssh.socket?.close() } }, 2L * timeoutMs, TimeUnit.MILLISECONDS)
        try {
            ch.open()
        } catch (e: IOException) {
            ssh.connection.forget(ch)
            throw e
        } finally {
            stuck.cancel(false)
        }
        ChannelStream(ch).also { onDial(null) }
    } catch (e: IOException) {
        onDial(dialFailure(e))
        throw e
    } catch (e: RuntimeException) {
        // sshj's for a state it didn't expect; dialers fail with IOException.
        val failure = IOException("dialing: $e", e)
        onDial(dialFailure(failure))
        throw failure
    }

    // Our words alone: a channel failure's message is the machine's.
    private fun dialFailure(e: IOException): LinkFailure = when {
        // sshd sends the same reason for a socket no one serves and for forwarding it won't do.
        e is OpenFailException -> LinkFailure(
            "The ssh server on ${record.name} won't connect to the agent. Is the agent running there, and is socket forwarding allowed (AllowTcpForwarding, DisableForwarding, this key's options)?",
            "its ssh server won't connect to the agent"
        )

        e is NoClientKey -> LinkFailure("This phone's SSH key can't be used right now.", "this phone's SSH key can't be used")

        reached -> LinkFailure("Lost the connection to ${record.name}; still trying.", "lost the connection", systemWords(e))

        else -> connectFailure(record, e)
    }

    /** Ends the connection and every stream on it, sending nothing on the caller's thread; it can't be used again. */
    override fun close() {
        closed = true
        latest?.let(::disconnect)
    }

    private fun disconnect(ssh: SSHClient) {
        closing.execute {
            // The socket first, so no goodbye: it could wait on whatever is stuck.
            runCatching { ssh.socket?.close() }
            runCatching { ssh.disconnect() }
        }
    }

    private fun client(): SSHClient {
        if (closed) throw IOException("disconnected")
        connected?.let { ssh ->
            if (ssh.isConnected && ssh.isAuthenticated) return ssh
            disconnect(ssh)
            connected = null
        }
        return try {
            open().also {
                connected = it
                reached = true
            }
        } catch (e: HostKeyRefused) {
            onFatal(e)
            throw e
        } catch (e: KeyNotAuthorized) {
            onFatal(e)
            throw e
        }
    }

    private fun open(): SSHClient {
        SshCrypto.install()
        val verifier = PinnedHostKey(record.hostKey)
        val ssh = SSHClient(SshConfig())
        ssh.socketFactory = socketFactory
        ssh.connectTimeout = timeoutMs
        ssh.transport.timeoutMs = timeoutMs
        ssh.connection.timeoutMs = timeoutMs
        ssh.connection.keepAlive.keepAliveInterval = keepaliveS
        (ssh.connection.keepAlive as? KeepAliveRunner)?.maxAliveCount = KEEPALIVE_MISSES
        ssh.addHostKeyVerifier(verifier)
        val end = TransportEnd(ssh)
        ssh.transport.disconnectListener = end
        latest = ssh
        try {
            val identity = keys.identity()
            val late = AtomicBoolean()
            // sshj waits for ever for a machine that takes the connection and says nothing.
            val stuck = watchdog.schedule({
                late.set(true)
                runCatching { ssh.socket?.close() }
            }, 2L * timeoutMs, TimeUnit.MILLISECONDS)
            try {
                ssh.connect(record.host, record.port)
            } catch (e: Exception) {
                throw if (late.get()) SocketTimeoutException("no ssh server answered on the connection") else end.explain(e)
            } finally {
                stuck.cancel(false)
            }
            ssh.socket?.tcpNoDelay = true
            ssh.authPublickey(record.user, KeyPairWrapper(identity.keyPair))
            if (closed) throw IOException("disconnected")
            return ssh
        } catch (e: TransportException) {
            disconnect(ssh)
            val offered = verifier.seen
            // A peer can send the reason itself, after the pinned key passed: that is no changed key.
            if (e.disconnectReason == DisconnectReason.HOST_KEY_NOT_VERIFIABLE && offered != null && offered != record.hostKey) {
                throw HostKeyRefused(HostKeyRefusal(record.id, record.host, record.port, record.hostKey, offered))
            }
            throw e
        } catch (e: UserAuthException) {
            disconnect(ssh)
            // sshj's also for a login that a lost connection or a missing answer cut short, but those are its cause.
            throw if (e.cause == null) KeyNotAuthorized(e) else end.explain(e)
        } catch (e: IOException) {
            disconnect(ssh)
            throw e
        } catch (e: GeneralSecurityException) {
            disconnect(ssh)
            throw NoClientKey("the app's SSH key: ${e.message}", e)
        } catch (e: RuntimeException) {
            // sshj's for a missing algorithm.
            disconnect(ssh)
            throw IOException("connecting: $e", e)
        }
    }

    private fun socketOn(ssh: SSHClient): String = socketPath ?: try {
        askSocket(ssh).also { socketPath = it }
    } catch (e: NoSocketAnswer) {
        onFatal(e)
        throw e
    }

    /**
     * Holds [lock], so the machine gets a bounded time and a bounded answer: a shell's startup
     * files can hang or flood this, and a question left running stays on the machine, as nothing
     * else signals it without a pty. sshd refuses signals to a forced command.
     */
    private fun askSocket(ssh: SSHClient): String {
        val late = AtomicBoolean()
        // For what can stick before there is a read to end: a write on a dead network's full socket.
        val stuck = watchdog.schedule({
            late.set(true)
            runCatching { ssh.socket?.close() }
        }, 2L * timeoutMs, TimeUnit.MILLISECONDS)
        var session: Session? = null
        var command: Session.Command? = null
        var answered = false
        try {
            session = ssh.startSession()
            val asking = session.exec(socketQuestion)
            command = asking
            val input = asking.inputStream
            val ask = watchdog.schedule({
                late.set(true)
                (input as ChannelInputStream).eof()
            }, timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            val out = try {
                readAnswer(input)
            } finally {
                ask.cancel(false)
            }
            if (late.get()) throw NoSocketAnswer("it didn't answer in time")
            return "${runtimeDir(out)}/${Wire.REMOTE_AGENT_SOCKET}".also { answered = true }
        } catch (e: NoSocketAnswer) {
            throw e
        } catch (e: IOException) {
            if (late.get()) throw NoSocketAnswer("it didn't answer in time")
            throw e
        } finally {
            // Here, under the watchdog: a failed question's connection closes as soon as this returns.
            if (!answered) runCatching { command?.signal(Signal.KILL) }
            stuck.cancel(false)
            val ending = session
            closing.execute { runCatching { ending?.close() } }
        }
    }

    private fun readAnswer(input: InputStream): String {
        val answer = ByteArrayOutputStream()
        val buf = ByteArray(MAX_SOCKET_ANSWER)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return answer.toString(Charsets.UTF_8.name())
            answer.write(buf, 0, n)
            if (answer.size() > MAX_SOCKET_ANSWER) throw NoSocketAnswer("its answer is too long")
        }
    }

    // The last line: a login shell's startup files may have spoken first.
    private fun runtimeDir(answer: String): String {
        val dir = answer.lineSequence().map(String::trim).lastOrNull(String::isNotEmpty) ?: throw NoSocketAnswer("it named no runtime directory")
        if (!dir.startsWith("/") || dir.any(Char::isISOControl)) throw NoSocketAnswer("its answer isn't a path")
        return dir
    }
}
