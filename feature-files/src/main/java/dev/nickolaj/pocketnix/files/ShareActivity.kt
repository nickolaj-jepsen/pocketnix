package dev.nickolaj.pocketnix.files

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Helper
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.featureOf
import dev.nickolaj.pocketnix.core.peerText
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * The share sheet's way into a connected guest: text and files land in
 * `pocketnix.guest.share.directory` (the module's share command then runs on
 * each). When more than one guest is connected, asks which host to send to.
 */
class ShareActivity :
    Activity(),
    Helper {
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A rotation recreates the activity: the share already ran.
        if (savedInstanceState != null) {
            finish()
            return
        }
        val uris = streams(intent)
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        if (uris.isEmpty() && text.isNullOrEmpty()) {
            finish()
            return
        }
        val targets = shareTargets()
        if (targets.isEmpty()) {
            Toast.makeText(this, "Start the VM in pocketnix first", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (targets.size == 1) {
            val (guest, feature) = targets[0]
            sendTo(guest, feature, uris, text)
            return
        }
        val focusedId = featureHost.guest.value.id
        val labels = targets.map { (g, _) -> if (g.id == focusedId) "${g.name} (active)" else g.name }.toTypedArray()
        dialog = AlertDialog.Builder(this)
            .setTitle("Share to")
            .setItems(labels) { _, which ->
                val (guest, feature) = targets[which]
                sendTo(guest, feature, uris, text)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        super.onDestroy()
    }

    private fun shareTargets(): List<Pair<GuestRecord, FilesFeature>> {
        val focusedId = featureHost.guest.value.id
        val live = featureHost.connectedGuests.mapNotNull { g ->
            val f = featureHost.featureOf<FilesFeature>(g.id)
            if (f?.files() != null) g to f else null
        }
        return live.sortedByDescending { (g, _) -> g.id == focusedId }
    }

    private fun sendTo(guest: GuestRecord, feature: FilesFeature, uris: List<Uri>, text: String?) {
        val files = feature.files()
        if (files == null) {
            Toast.makeText(this, "${guest.name} is no longer connected", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val to = guest.name
        Thread({
            val result = runCatching {
                if (uris.isEmpty()) {
                    runBlocking { feature.shareText(text!!) }
                } else {
                    uris.map { share(files, it) }.last()
                }
            }
            runOnUiThread {
                val msg = result.fold(
                    { reply -> peerText(reply).let { p -> if (uris.size > 1) "Shared ${uris.size} files to $to: ${File(p).parent}" else "Shared to $to: $p" } },
                    { e -> "Share failed: ${peerText(e.message.orEmpty())}" }
                )
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                finish()
            }
        }, "share").start()
    }

    private fun streams(intent: Intent): List<Uri> = when (intent.action) {
        Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> emptyList()
    }.filter(::shareable)

    private fun shareable(uri: Uri): Boolean {
        val ok = shareableContent(uri.scheme, uri.authority, packageName) { packageManager.resolveContentProvider(it, 0)?.packageName }
        if (!ok) Log.w("ShareActivity", "refusing to share $uri")
        return ok
    }

    private fun share(files: dev.nickolaj.pocketnix.agent.GuestFiles, uri: Uri): String = withSize(this, uri) { name, size, input -> files.share(name, size, input) }
}

/**
 * Whether a shared URI is other apps' content: a file: URI, or one of package
 * [self]'s own providers, would be read with this app's rights, so any app
 * could have it copy its private files into the guest.
 *
 * [ownerOf] names the package holding a provider's authority; null is fine, as
 * package visibility hides other apps' providers. It gets what ContentResolver
 * resolves: the authority without the `user@` prefix it strips.
 */
internal fun shareableContent(scheme: String?, authority: String?, self: String, ownerOf: (String) -> String?): Boolean = scheme == "content" && authority != null && ownerOf(authority.substringAfterLast('@')) != self
