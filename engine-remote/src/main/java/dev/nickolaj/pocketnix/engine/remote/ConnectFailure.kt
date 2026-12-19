package dev.nickolaj.pocketnix.engine.remote

import android.util.Log
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.peerText
import java.io.IOException
import net.schmizz.sshj.common.SSHException

private const val TAG = "ConnectFailure"

/** Why [record]'s machine couldn't be connected to, for the user; [again] says what asks it once more where its agent is. */
internal fun connectFailure(record: GuestRecord.Remote, e: IOException, again: String = "Connect asks again."): String = when (e) {
    is HostKeyRefused -> if (e.refusal.pinned == null) {
        "${record.host}'s host key needs confirming: ${e.refusal.offered}"
    } else {
        "${record.host}'s host key changed, from ${e.refusal.pinned} to ${e.refusal.offered}: refusing to connect."
    }

    is KeyNotAuthorized -> "${record.user}@${record.host} refused the app's SSH key: add its public key to that user's authorized_keys."

    is NoSocketAnswer -> "${record.host} didn't say where its agent is: ${e.message}. A login shell that prints or hangs does this. $again"

    else -> "Can't reach ${record.host}:${record.port}: ${reason(e)}"
}

// Nothing of an ssh failure's text: it can be the peer's, sent before any host key check.
private fun reason(e: IOException): String = if (e is SSHException) {
    Log.w(TAG, "ssh failure: ${e.javaClass.simpleName} ${e.disconnectReason}; caused by ${e.cause?.javaClass?.simpleName}")
    "the ssh connection failed (${e.disconnectReason.name.lowercase().replace('_', ' ')})"
} else {
    peerText(e.message ?: e.javaClass.simpleName)
}
