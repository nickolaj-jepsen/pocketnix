package dev.nickolaj.pocketnix.files

import android.content.Context
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestFiles
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestScoped
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Where [FilesFeature] meets Android's documents UI: [AndroidFiles] on the phone. */
interface FilesPhone {
    /** The guest's documents root came or went: pickers list it again. */
    fun rootsChanged()

    /** Uploads the saves [PendingUploads] kept while [guest] was away. Blocks. */
    fun retryUploads(guest: GuestRecord, files: GuestFiles)
}

/**
 * The guest's files on the phone: the file provider's streams ([files]),
 * shares into the guest ([shareText]), and the guest's opens, shares, picks
 * and saves, started through [opens].
 *
 * Its streams last while attached; a stopped guest's that are still open
 * (a document an app holds) are closed, a link drop leaves them be.
 */
class FilesFeature(val opens: Opens, private val appVersion: String, private val phone: FilesPhone) :
    Feature,
    GuestScoped {
    override val id = Wire.FEATURE_FILES

    private class Live(val control: ControlChannel, val files: GuestFiles?)

    @Volatile private var live: Live? = null

    // Outlive a link drop and the attach after it: only the guest's stop ends them.
    private val streams = OpenStreams()

    override val events: Map<String, (JSONObject) -> Unit> = mapOf(
        Wire.TYPE_OPEN to opens::open,
        Wire.TYPE_SHARE to opens::share,
        Wire.TYPE_PICK to opens::pickOrSave,
        Wire.TYPE_SAVE to opens::pickOrSave
    )

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val up = host.link.value as? ControlChannel.Link.Up ?: return
        val dialer = host.dialer ?: return
        val files = GuestFiles(streams.over(dialer), appVersion).takeIf { up.serves(Wire.FEATURE_FILES) }
        live = Live(host.control, files)
        // The Files app lists the root either way, but says when it can't be opened.
        phone.rootsChanged()
        // Saves that missed the guest go in now.
        val guest = host.guest.value
        if (files != null) scope.launch(Dispatchers.IO) { phone.retryUploads(guest, files) }
    }

    override fun detach(closeWindows: Boolean) {
        // Even if already detached: a guest's stop after a link drop.
        if (closeWindows) streams.closeAll()
        live ?: return
        live = null
        phone.rootsChanged()
    }

    override fun guestChanged(guest: GuestRecord) = phone.rootsChanged()

    override fun dump(): List<String> = listOf("files ${if (live?.files != null) "up" else "down"}")

    /** The guest's files (the file provider and shares), or null while the agent can't serve them. */
    fun files(): GuestFiles? = live?.files

    /** The guest's control channel while attached, or null. */
    fun control(): ControlChannel? = live?.control

    /** The guest's reported hostname while attached, or null. */
    fun hostname(): String? = live?.control?.config?.value?.hostname

    /** Shares [text] into the guest as the share sheet does; returns where it landed, or throws. */
    suspend fun shareText(text: String): String {
        val control = live?.control ?: throw IOException("the VM isn't running")
        return control.call(JSONObject().put("type", Wire.TYPE_SHARE_TEXT).put("text", text)).optString("path")
    }
}

/** [FilesPhone] on the app's [context]. */
class AndroidFiles(private val context: Context) : FilesPhone {
    override fun rootsChanged() = GuestDocumentsProvider.rootsChanged(context)

    override fun retryUploads(guest: GuestRecord, files: GuestFiles) {
        PendingUploads.retry(context, guest, files)
    }
}
