package dev.nickolaj.pocketnix.files

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import dev.nickolaj.pocketnix.core.Helper
import dev.nickolaj.pocketnix.core.featureHost
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.core.requireFeature
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * The share sheet's way into the guest: text and files land in
 * `pocketnix.guest.share.directory` (the module's share command then runs on
 * each). Invisible; reports with a toast.
 */
class ShareActivity :
    Activity(),
    Helper {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A rotation recreates the activity: the share already ran.
        if (savedInstanceState != null) {
            finish()
            return
        }
        val files = requireFeature<FilesFeature>().files()
        if (files == null) {
            Toast.makeText(this, "Start the VM in pocketnix first", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val uris = streams(intent)
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
        if (uris.isEmpty() && text.isNullOrEmpty()) {
            finish()
            return
        }
        // Now: a switch while this runs doesn't change where it went.
        val to = featureHost.guest.value.name
        Thread({
            val result = runCatching {
                if (uris.isEmpty()) {
                    runBlocking { requireFeature<FilesFeature>().shareText(text!!) }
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
