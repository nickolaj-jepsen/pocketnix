package dev.nickolaj.pocketnix.engine.remote

import android.util.Log
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.LinkFailure
import dev.nickolaj.pocketnix.core.peerText
import java.io.IOException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import net.schmizz.sshj.common.SSHException

private const val TAG = "ConnectFailure"

/** Why [record]'s machine couldn't be connected to; [again] says what asks it once more where its agent is. */
internal fun connectFailure(record: GuestRecord.Remote, e: IOException, again: String = "Try again asks it once more."): LinkFailure = when (e) {
    is HostKeyRefused -> if (e.refusal.pinned == null) {
        LinkFailure("${record.name}'s host key needs confirming: ${e.refusal.offered}", KEY_UNCONFIRMED)
    } else {
        LinkFailure("${record.name}'s host key changed, from ${e.refusal.pinned} to ${e.refusal.offered}: refusing to connect.", KEY_CHANGED)
    }

    is KeyNotAuthorized -> LinkFailure("${record.name} refused the app's SSH key for user ${record.user}: add its public key to that user's authorized_keys.", "it refused the app's SSH key")

    is NoSocketAnswer -> LinkFailure("${record.name} didn't say where its agent is: ${e.message}. A login shell that prints or hangs does this. $again", "it didn't say where its agent is")

    is NoClientKey -> LinkFailure("This phone's SSH key can't be used right now.", "this phone's SSH key can't be used", systemWords(e))

    else -> reason(e).let { LinkFailure("Can't reach ${nameAndAddress(record)}: $it", it, systemWords(e).takeIf { words -> words != it }) }
}

private fun nameAndAddress(record: GuestRecord.Remote): String = "${record.host}:${record.port}".let { if (record.name == it || record.name == record.host) it else "${record.name} at $it" }

/** Why a watch, which asks nobody about a host key, ends at a refusal of [record]'s. */
internal fun watchRefusal(record: GuestRecord.Remote, e: HostKeyRefused): LinkFailure {
    val new = e.refusal.pinned == null
    return LinkFailure("${record.name}'s host key ${if (new) "isn't confirmed yet" else "changed"}. Connect to it once to check it.", if (new) KEY_UNCONFIRMED else KEY_CHANGED)
}

private const val KEY_UNCONFIRMED = "host key not confirmed"
private const val KEY_CHANGED = "host key changed"

/** Android's words have the cause at their end, behind two addresses. */
private const val SYSTEM_WORDS_MAX = 400

/**
 * What the system said of [e]; null for a name it doesn't know, of which it says no more than that name, and for an ssh
 * failure, whose text can be the peer's, sent before any host key check.
 */
internal fun systemWords(e: IOException): String? = if (e is SSHException || e is UnknownHostException) null else peerText(e.message ?: e.javaClass.simpleName, SYSTEM_WORDS_MAX)

private fun reason(e: IOException): String {
    if (e is SSHException) {
        val reason = e.disconnectReason
        Log.w(TAG, "ssh failure: ${e.javaClass.simpleName} $reason; caused by ${e.cause?.javaClass?.simpleName}")
        return "the ssh connection failed (${reason.name.lowercase().replace('_', ' ')})"
    }
    val said = systemWords(e) ?: return "name not found"

    // By the words, as one error comes in more than one exception.
    fun has(vararg words: String) = words.any { said.contains(it, ignoreCase = true) }
    return when {
        e is SocketTimeoutException || has("ETIMEDOUT", "timed out") -> "no answer"
        has("ECONNREFUSED", "connection refused") -> "connection refused"
        has("ENETUNREACH", "network is unreachable") -> "network unreachable"
        e is NoRouteToHostException || has("EHOSTUNREACH", "no route to host") -> "host unreachable"
        else -> said
    }
}
