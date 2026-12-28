package dev.nickolaj.pocketnix.hostfs

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import dev.nickolaj.pocketnix.core.GuestRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** An Android folder shared with the guest, mounted at `<mount point>/<name>`; [uri] is its SAF tree. */
data class SharedFolder(val name: String, val uri: String, val writable: Boolean)

/** The folders the user shares with the guest: [SharedFolders] on the phone. */
interface FolderStore {
    val folders: StateFlow<List<SharedFolder>>

    /** Why [name] can't name a new folder, or null. */
    fun problem(name: String, except: String? = null): String?

    /**
     * Shares the tree [uri] picked with ACTION_OPEN_DOCUMENT_TREE, keeping
     * its permission across reboots; read-only when only reading was
     * granted. Throws SecurityException when nothing was.
     */
    fun add(uri: Uri, name: String)

    fun update(folder: SharedFolder, name: String = folder.name, writable: Boolean = folder.writable)

    /** Whether Android gave [folder] for reading alone, so that it can't be made writable. */
    fun readOnly(folder: SharedFolder): Boolean

    fun remove(folder: SharedFolder)

    /** Reads the folders again, for the guest that's active now. */
    fun reload()
}

/** The app's persisted permissions on SAF trees: there is one for a URI, whichever guests share it. */
interface UriGrants {
    fun release(uri: String)

    /** Whether there is a permission for [uri], and none to write. */
    fun readOnly(uri: String): Boolean
}

/** [UriGrants] in Android's persisted permissions. */
class AndroidGrants(private val context: Context) : UriGrants {
    override fun release(uri: String) {
        val resolver = context.contentResolver
        val parsed = uri.toUri()
        // A read-only tree holds only a read grant, which asking for both doesn't release.
        runCatching { resolver.releasePersistableUriPermission(parsed, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            .recoverCatching { resolver.releasePersistableUriPermission(parsed, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            .onFailure { Log.w("SharedFolders", "releasing $uri: ${it.message}") }
    }

    override fun readOnly(uri: String): Boolean = runCatching {
        context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri.toUri() }?.isWritePermission == false
    }.getOrDefault(false)
}

/**
 * The folders the user shares with the active guest: device state, so the app
 * owns it (docs/configuration.md, Shared Android folders). Each holds a
 * persisted tree permission, kept while any guest's list names its URI.
 */
class SharedFolders(
    private val context: Context,
    /** The active guest. */
    private val guest: () -> GuestRecord,
    /** Every guest. */
    private val guests: () -> List<GuestRecord>,
    private val grants: UriGrants = AndroidGrants(context)
) : FolderStore {
    private fun prefs(of: GuestRecord) = context.getSharedPreferences(of.prefsName(PREFS), Context.MODE_PRIVATE)
    private val _folders = MutableStateFlow(load(guest()))
    override val folders: StateFlow<List<SharedFolder>> = _folders.asStateFlow()

    private fun load(of: GuestRecord): List<SharedFolder> = runCatching {
        val a = JSONArray(prefs(of).getString(KEY, "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            val uri = it.getString("uri")
            SharedFolder(it.getString("name"), uri, it.optBoolean("writable", true) && !grants.readOnly(uri))
        }
    }.onFailure { Log.w(TAG, "shared folders: ${it.message}") }.getOrDefault(emptyList())

    private fun save(list: List<SharedFolder>) {
        val a = JSONArray(list.map { JSONObject().put("name", it.name).put("uri", it.uri).put("writable", it.writable) })
        prefs(guest()).edit { putString(KEY, a.toString()) }
        _folders.value = list
    }

    override fun problem(name: String, except: String?): String? = when {
        name.isEmpty() -> "Needs a name"
        name == "." || name == ".." || '/' in name || '\u0000' in name -> "Not a file name"
        name.toByteArray().size > 255 -> "Too long"
        folders.value.any { it.name == name && it.name != except } -> "Already a shared folder's name"
        else -> null
    }

    override fun add(uri: Uri, name: String) {
        val resolver = context.contentResolver
        val writable = runCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.isSuccess
        if (!writable) resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        save(folders.value + SharedFolder(name, uri.toString(), writable))
    }

    override fun update(folder: SharedFolder, name: String, writable: Boolean) {
        save(folders.value.map { if (it == folder) it.copy(name = name, writable = writable) else it })
    }

    override fun readOnly(folder: SharedFolder): Boolean = grants.readOnly(folder.uri)

    override fun remove(folder: SharedFolder) {
        save(folders.value - folder)
        if (guests().none { g -> load(g).any { it.uri == folder.uri } }) grants.release(folder.uri)
    }

    override fun reload() {
        _folders.value = load(guest())
    }

    /** Releases the permissions only [removed] holds, for a guest about to go: call while its list is still there. */
    fun forget(removed: GuestRecord) {
        val others = guests().filter { it.id != removed.id }.flatMap { load(it) }.map { it.uri }.toSet()
        for (uri in load(removed).map { it.uri }.distinct() - others) grants.release(uri)
    }

    companion object {
        /** The preference file of the local guest's folders, the base of the others' ([GuestRecord.prefsName]). */
        const val PREFS = "host-folders"
        private const val TAG = "SharedFolders"
        private const val KEY = "folders"

        /** The tree's own name, as the default for its folder's ("primary:Download/Books" → "Books"). */
        fun defaultName(uri: Uri): String = runCatching {
            DocumentsContract.getTreeDocumentId(uri).substringAfterLast(':').substringAfterLast('/')
        }.getOrDefault("").ifEmpty { "Android" }

        /** Where the tree lives, for display ("primary:Download/Books" → "Download/Books"). */
        fun location(uri: String): String = runCatching {
            DocumentsContract.getTreeDocumentId(uri.toUri()).substringAfter(':')
        }.getOrDefault(uri)
    }
}
