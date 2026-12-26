package dev.nickolaj.pocketnix.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.HostKeyRefusal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * The state behind asking about a refused host key (D19), a plain holder
 * outliving the activity: on first use, and when a key is no longer the pinned
 * one, which editing a machine's address can also lead to, as a pin outlives an
 * edit: the other machine then shows as a changed key, and confirming re-pins.
 *
 * Only [confirm] ever pins, and only the refusal on screen. Calls run on [scope]'s dispatcher.
 */
class HostKeyPrompt(
    scope: CoroutineScope,
    private val refused: StateFlow<HostKeyRefusal?>,
    private val pin: (HostKeyRefusal) -> Boolean
) {
    private val declined = MutableStateFlow<HostKeyRefusal?>(null)

    /** The refusal waiting for the user's word, asked about or not. */
    val pending: StateFlow<HostKeyRefusal?> get() = refused

    /** The refusal to ask about now: [pending], less one the user [decline]d. */
    val asking: StateFlow<HostKeyRefusal?> = combine(refused, declined) { r, d -> r.takeIf { it != d } }
        .stateIn(scope, SharingStarted.Eagerly, refused.value)

    init {
        // A new connection's refusal is a new question, even of the same key.
        scope.launch { refused.collect { if (it == null) declined.value = null } }
    }

    /**
     * The user trusts [shown], what the question on screen says: pins it and
     * connects. One that isn't refused now pins nothing, and one that can't be
     * pinned any more closes the question.
     */
    fun confirm(shown: HostKeyRefusal) {
        if (refused.value != shown) return
        if (!pin(shown)) declined.value = shown
    }

    /** Not now, of [shown]: the key stays refused, and [pending] keeps saying so. */
    fun decline(shown: HostKeyRefusal) {
        declined.value = shown
    }

    /** Asks about [pending] again. */
    fun review() {
        declined.value = null
    }
}

/** The address [refusal] was made at, with [guest]'s user. */
internal fun hostKeyAddress(guest: GuestRecord?, refusal: HostKeyRefusal): String = "${(guest as? GuestRecord.Remote)?.user?.let { "$it@" }.orEmpty()}${refusal.host}:${refusal.port}"

/** The question for [refusal], about the machine at [address]. */
@Composable
internal fun HostKeyDialog(refusal: HostKeyRefusal, address: String, onConfirm: () -> Unit, onDecline: () -> Unit) {
    val pinned = refusal.pinned
    val changed = pinned != null
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDecline,
        title = { Text(if (!changed) "Trust this machine?" else "This machine's key changed", color = if (changed) colors.error else colors.onSurface) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!changed) {
                    Text(
                        "This is the first connection to $address. Compare this fingerprint with the machine's own host key, which ssh-keygen -lf prints for a file such as /etc/ssh/ssh_host_ed25519_key.pub:",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Fingerprint(refusal.offered)
                } else {
                    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = colors.errorContainer) {
                        Text(
                            "$address shows another host key than the one you confirmed. A reinstalled machine, or a guest edited to point at another machine, does that. So does someone intercepting the connection.",
                            Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onErrorContainer
                        )
                    }
                    Text("Confirmed before:", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Fingerprint(pinned)
                    Text("Shown now:", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Fingerprint(refusal.offered)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = if (changed) ButtonDefaults.textButtonColors(contentColor = colors.error) else ButtonDefaults.textButtonColors()
            ) { Text(if (!changed) "Trust and connect" else "Use the new key") }
        },
        dismissButton = { TextButton(onClick = onDecline) { Text(if (!changed) "Not now" else "Keep refusing") } }
    )
}

@Composable
private fun Fingerprint(text: String) {
    SelectionContainer {
        Text(
            text,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(10.dp)).padding(10.dp)
        )
    }
}
