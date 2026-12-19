package dev.nickolaj.pocketnix.engine.remote

import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.agent.AgentStream
import dev.nickolaj.pocketnix.agent.TcpDialer
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** How long a watched machine may be quiet before it's asked after: long, as each ping wakes the phone's radio. */
const val WATCH_KEEPALIVE_MS = 60_000L

/** A dialer that keeps a connection of its own; [close] ends that for good, without I/O on the caller's thread. */
interface RemoteDialer :
    AgentDialer,
    Closeable

/**
 * What reaches [record]'s agent for a watch, which has no engine: it connects at the first dial, and again at one after
 * a drop. Null when this build can't reach [record]; plain TCP is for [debug] builds only.
 *
 * It goes by the record's pinned host key and asks nobody: an unpinned or changed one is fatal.
 *
 * [onDial] hears why the last dial failed, or null, and [onFatal] why retrying can't help, after which every dial fails.
 * Both are in the app's own words, and come on the dial's thread.
 */
fun watchDialer(record: GuestRecord.Remote, debug: Boolean, keys: SshKeys, onDial: (String?) -> Unit, onFatal: (String) -> Unit): RemoteDialer? = when (record.transport) {
    GuestRecord.Transport.TCP -> if (debug) TcpWatchDialer(record, onDial) else null

    GuestRecord.Transport.SSH -> {
        lateinit var d: SshDialer
        d = SshDialer(
            record,
            keys,
            SocketFactory.getDefault(),
            SSH_TIMEOUT_MS,
            onFatal = { e ->
                d.close()
                onFatal(watchEnd(record, e))
            },
            onDial = onDial,
            keepaliveS = TimeUnit.MILLISECONDS.toSeconds(WATCH_KEEPALIVE_MS).toInt()
        )
        d
    }
}

private fun watchEnd(record: GuestRecord.Remote, e: IOException): String = if (e is HostKeyRefused) {
    "${record.host}'s host key ${if (e.refusal.pinned == null) "isn't confirmed yet" else "changed"}. Switch to this machine once to check it."
} else {
    connectFailure(record, e, again = "Turning the watch off and on asks again.")
}

private class TcpWatchDialer(private val record: GuestRecord.Remote, private val onDial: (String?) -> Unit) : RemoteDialer {
    private val tcp = TcpDialer(record.host, record.port)

    override fun dial(): AgentStream = try {
        tcp.dial().also { onDial(null) }
    } catch (e: IOException) {
        onDial(connectFailure(record, e))
        throw e
    }

    // Each stream is a connection of its own.
    override fun close() = Unit
}
