package dev.nickolaj.pocketnix.core

import android.util.Log
import dev.nickolaj.pocketnix.agent.Wire
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The guest list ([GuestRecord]) and which one is active, kept in
 * `filesDir/guests.json`, each write atomic.
 *
 * The local record always exists and its names come from its id alone, so
 * nothing here can lose or rename the local guest's data: a missing or
 * unreadable list only costs the remotes and their settings' reachability.
 * An unreadable list is kept beside it as [ASIDE] and the store starts over
 * from [seed]; an entry it can't use (an unsafe id, an unknown kind) is left
 * out, with the list copied to [ASIDE]. Older apps ignore the file.
 *
 * Safe from any thread.
 */
class GuestStore(
    private val filesDir: File,
    /** The local record's engine while the list doesn't name one. */
    localEngine: String,
    /** What a list that isn't there starts with beside the local record; read only then. */
    seed: () -> Seed = { Seed() }
) {
    /** The start of a new list: [remotes], with guest [active] active. */
    data class Seed(val remotes: List<GuestRecord.Remote> = emptyList(), val active: String = GuestRecord.LOCAL_ID)

    private val file = File(filesDir, FILE)
    private val _guests: MutableStateFlow<List<GuestRecord>>
    private val _active: MutableStateFlow<GuestRecord>

    /** Every guest, the local one first. */
    val guests: StateFlow<List<GuestRecord>> get() = _guests.asStateFlow()

    val active: StateFlow<GuestRecord> get() = _active.asStateFlow()

    val local: GuestRecord.Local get() = _guests.value.filterIsInstance<GuestRecord.Local>().first()

    init {
        val defaultLocal = GuestRecord.Local(DEFAULT_LOCAL_NAME, localEngine)
        val read = read(defaultLocal)
        val start = if (read == null) seed() else null
        val list = read?.first ?: (listOf(defaultLocal) + safeRemotes(start?.remotes.orEmpty()))
        val activeId = read?.second ?: start?.active
        _guests = MutableStateFlow(list)
        _active = MutableStateFlow(list.firstOrNull { it.id == activeId } ?: list.first())
        if (read == null) save()
    }

    /** The list and active id in [file]; null when there is no list to go on. */
    private fun read(defaultLocal: GuestRecord.Local): Pair<List<GuestRecord>, String>? {
        val text = try {
            file.readText()
        } catch (e: FileNotFoundException) {
            return null
        } catch (e: IOException) {
            Log.w(TAG, "$FILE can't be read: ${e.message}")
            keepAside()
            return null
        }
        val json = try {
            JSONObject(text)
        } catch (e: JSONException) {
            Log.w(TAG, "$FILE is unreadable; starting over: ${e.message}")
            keepAside()
            return null
        }
        val entries = json.optJSONArray("guests") ?: JSONArray()
        val chosenNames = json.optInt("version") >= VERSION
        var local = defaultLocal
        val remotes = LinkedHashMap<String, GuestRecord.Remote>()
        var dropped = false
        for (i in 0 until entries.length()) {
            val o = entries.optJSONObject(i)
            when (val r = o?.let { parse(it, defaultLocal, chosenNames) }) {
                is GuestRecord.Local -> local = r
                is GuestRecord.Remote -> if (remotes.putIfAbsent(r.id, r) != null) dropped = true
                null -> dropped = true
            }
        }
        if (dropped) {
            Log.w(TAG, "$FILE has entries this app can't use; left out")
            runCatching { file.copyTo(File(filesDir, ASIDE), overwrite = true) }
        }
        return (listOf(local) + remotes.values) to json.optString("active", GuestRecord.LOCAL_ID)
    }

    private fun keepAside() {
        if (!file.renameTo(File(filesDir, ASIDE))) Log.w(TAG, "couldn't keep the old $FILE")
    }

    private fun safeRemotes(list: List<GuestRecord.Remote>) = list.filter { isSafeId(it.id) }.distinctBy { it.id }

    /** The guest with [id], or null. */
    fun find(id: String): GuestRecord? = _guests.value.firstOrNull { it.id == id }

    /** Makes guest [id] active; false when there is no such guest. */
    @Synchronized
    fun activate(id: String): Boolean {
        val g = find(id) ?: return false
        _active.value = g
        save()
        return true
    }

    /**
     * Adds [record], or replaces the record with its id. A local record changes
     * only the one local guest.
     *
     * @throws IllegalArgumentException for a remote id that isn't [isSafeId]
     */
    @Synchronized
    fun put(record: GuestRecord) {
        require(record is GuestRecord.Local || isSafeId(record.id)) { "not a guest id: ${record.id}" }
        val list = _guests.value
        val known = list.any { it.id == record.id }
        _guests.value = if (known) list.map { if (it.id == record.id) record else it } else list + record
        if (_active.value.id == record.id) _active.value = record
        save()
    }

    /**
     * Forgets remote [id]: only the record; [deleteFiles] and the preferences are
     * the caller's, first, so an interrupted remove can run again. The active
     * guest and the local one can't go.
     *
     * @return whether a record went
     */
    @Synchronized
    fun remove(id: String): Boolean {
        val g = find(id) as? GuestRecord.Remote ?: return false
        if (_active.value.id == id) return false
        _guests.value = _guests.value - g
        save()
        return true
    }

    /**
     * Deletes `guests/<id>` under the files directory, and nothing outside it:
     * refuses the local guest, an id that isn't [isSafeId], and a path a link
     * leads elsewhere; links inside are deleted, not followed.
     *
     * @return false when it refused, or a file wouldn't go; what's left can be deleted by another call
     */
    fun deleteFiles(id: String): Boolean {
        if (!isSafeId(id)) {
            Log.w(TAG, "refusing to delete the files of guest '$id'")
            return false
        }
        val root = File(filesDir, GUESTS_DIR)
        val dir = File(root, id)
        return try {
            if (dir.canonicalFile != File(File(filesDir.canonicalFile, GUESTS_DIR), id)) {
                Log.w(TAG, "refusing to delete ${dir.path}: it leads out of $GUESTS_DIR")
                return false
            }
            if (Files.exists(dir.toPath())) walkAndDelete(dir.toPath())
            true
        } catch (e: IOException) {
            Log.w(TAG, "deleting ${dir.path}: ${e.message}")
            false
        }
    }

    private fun walkAndDelete(dir: Path) {
        Files.walkFileTree(
            dir,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            }
        )
    }

    /**
     * Pins [refusal]'s offered key on its guest, as long as the record still has
     * the address and the pin it was refused against: a confirmation shown for
     * something since changed confirms nothing.
     *
     * @return whether it did
     */
    @Synchronized
    fun pinHostKey(refusal: HostKeyRefusal): Boolean {
        val g = find(refusal.guest) as? GuestRecord.Remote ?: return false
        if (g.host != refusal.host || g.port != refusal.port || g.hostKey != refusal.pinned) return false
        put(g.copy(hostKey = refusal.offered))
        return true
    }

    /**
     * Whether remote [id] is watched while it isn't connected ([GuestRecord.Remote.watch]).
     *
     * @return false for the local guest and an id it doesn't know
     */
    @Synchronized
    fun setWatch(id: String, on: Boolean): Boolean {
        val g = find(id) as? GuestRecord.Remote ?: return false
        if (g.watch != on) put(g.copy(watch = on))
        return true
    }

    /** Stores an edit of [record], a form's, which may have opened before the pin or the watch it holds changed: those stay the store's. */
    @Synchronized
    fun edit(record: GuestRecord) {
        val known = find(record.id)
        put(if (record is GuestRecord.Remote && known is GuestRecord.Remote) record.copy(hostKey = known.hostKey, watch = known.watch) else record)
    }

    /** The debug TCP agent at [address] (`host:port`), found or newly added; null when [address] names none. */
    @Synchronized
    fun tcp(address: String): GuestRecord.Remote? {
        val (host, port) = tcpEndpoint(address) ?: return null
        val known = _guests.value.filterIsInstance<GuestRecord.Remote>().firstOrNull { it.transport == GuestRecord.Transport.TCP && it.host == host && it.port == port }
        return known ?: tcpRecord(host, port).let { r -> r.copy(id = unusedId(r.id)) }.also(::put)
    }

    /**
     * The ssh machine `[user]@[host]:[port]`, found or newly added.
     *
     * @return null when those can't name one: see [isSshAddress]
     */
    @Synchronized
    fun ssh(host: String, port: Int, user: String): GuestRecord.Remote? {
        if (!isSshAddress(host, port, user)) return null
        return addSsh(sshRecord(host, port, user))
    }

    /** The guest with [record]'s ssh address, or null. */
    fun knownSsh(record: GuestRecord.Remote): GuestRecord.Remote? = _guests.value.filterIsInstance<GuestRecord.Remote>().firstOrNull { it.transport == GuestRecord.Transport.SSH && it.host == record.host && it.port == record.port && it.user == record.user }

    /** [knownSsh], or else [record], added under an id no guest has. */
    @Synchronized
    fun addSsh(record: GuestRecord.Remote): GuestRecord.Remote = knownSsh(record) ?: record.copy(id = unusedId(record.id)).also(::put)

    /** [wanted], with a number after it if a guest has it. */
    fun unusedId(wanted: String): String = generateSequence(1) { it + 1 }.map { if (it == 1) wanted else "$wanted-$it" }.first { find(it) == null }

    private fun save() {
        val o = JSONObject()
            .put("version", VERSION)
            .put("active", _active.value.id)
            .put("guests", JSONArray(_guests.value.map(::toJson)))
        val tmp = File(filesDir, "$FILE.tmp")
        try {
            FileOutputStream(tmp).use {
                it.write(o.toString(2).toByteArray())
                // The rename is what a crash mustn't reorder ahead of the bytes.
                it.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("rename to $FILE failed")
        } catch (e: IOException) {
            // Held in memory: the next write tries again, and the local guest needs none of this.
            Log.w(TAG, "saving $FILE: ${e.message}")
            tmp.delete()
        }
    }

    companion object {
        private const val TAG = "GuestStore"
        private const val FILE = "guests.json"

        /** Where an unusable list goes. */
        const val ASIDE = "guests.json.bad"
        private const val GUESTS_DIR = "guests"

        /** The local record's name until the user changes it. */
        const val DEFAULT_LOCAL_NAME = "Phone VM"

        /** The first list without [OLD_LOCAL_NAME] as the default. */
        private const val VERSION = 2

        /** What an older list may hold as the default. */
        private const val OLD_LOCAL_NAME = "This phone"
        private const val MAX_PORT = 65_535
        private val SAFE_ID = Regex("[a-z0-9][a-z0-9_-]{0,63}")

        /** Whether [id] can name a remote: one file-name component, with no dots, in lower case. */
        fun isSafeId(id: String): Boolean = id != GuestRecord.LOCAL_ID && SAFE_ID.matches(id)

        /** [text] as a remote id: what [isSafeId] takes, close to it. */
        fun idFrom(text: String): String = text.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(SAFE_ID_LENGTH).trim('-').ifEmpty { "guest" }.let { if (it == GuestRecord.LOCAL_ID) "$it-guest" else it }

        private const val SAFE_ID_LENGTH = 60

        /** The host and port of `host:port`, the port [Wire.CONTROL_PORT] without a readable one; null without a host. */
        fun tcpEndpoint(address: String): Pair<String, Int>? {
            val host = address.substringBeforeLast(':', address).trim()
            if (host.isEmpty()) return null
            val port = address.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..MAX_PORT } ?: Wire.CONTROL_PORT.toInt()
            return host to port
        }

        /** A debug TCP agent's record. */
        fun tcpRecord(host: String, port: Int) = GuestRecord.Remote(
            id = idFrom("tcp-$host-$port"),
            name = "$host:$port",
            transport = GuestRecord.Transport.TCP,
            host = host,
            port = port,
            user = "",
            socketPath = "",
            hostKey = null
        )

        /** The port a new ssh machine starts with. */
        const val SSH_PORT = 22

        /** Whether an ssh connection can be asked for with these: a [host] and a [user] without spaces, and a real port. */
        fun isSshAddress(host: String, port: Int, user: String): Boolean = isSshName(host) && isSshName(user) && port in 1..MAX_PORT

        private fun isSshName(s: String) = s.isNotEmpty() && s.none(Char::isWhitespace)

        /** A new ssh machine's record; its socket is asked of the machine, and its host key pinned on first use. */
        fun sshRecord(host: String, port: Int, user: String) = GuestRecord.Remote(
            id = idFrom(host),
            name = "$host:$port",
            transport = GuestRecord.Transport.SSH,
            host = host,
            port = port,
            user = user,
            socketPath = "",
            hostKey = null
        )

        private fun toJson(g: GuestRecord): JSONObject = JSONObject().put("id", g.id).put("name", g.name).apply {
            when (g) {
                is GuestRecord.Local -> put("kind", "local").put("engine", g.engineId)

                is GuestRecord.Remote -> {
                    put("kind", "remote").put("transport", g.transport.name.lowercase()).put("host", g.host).put("port", g.port)
                    put("user", g.user).put("socketPath", g.socketPath)
                    g.hostKey?.let { put("hostKey", it) }
                    if (g.watch) put("watch", true)
                }
            }
        }

        /**
         * The record in [o], or null when it isn't one this app can use: a stored id goes into file names, so it's checked
         * here. Without [chosenNames] the local one's may be [OLD_LOCAL_NAME] by default.
         */
        private fun parse(o: JSONObject, defaultLocal: GuestRecord.Local, chosenNames: Boolean): GuestRecord? = when (o.optString("kind")) {
            "local" -> if (o.optString("id") != GuestRecord.LOCAL_ID) {
                null
            } else {
                GuestRecord.Local(o.optString("name").takeIf { it.isNotEmpty() && (chosenNames || it != OLD_LOCAL_NAME) } ?: defaultLocal.name, o.optString("engine").ifEmpty { defaultLocal.engineId })
            }

            "remote" -> {
                val id = o.optString("id")
                val transport = GuestRecord.Transport.entries.firstOrNull { it.name.lowercase() == o.optString("transport") }
                if (!isSafeId(id) || transport == null) {
                    null
                } else {
                    GuestRecord.Remote(
                        id = id,
                        name = o.optString("name").ifEmpty { id },
                        transport = transport,
                        host = o.optString("host"),
                        port = o.optInt("port"),
                        user = o.optString("user"),
                        socketPath = o.optString("socketPath"),
                        hostKey = o.optString("hostKey").ifEmpty { null },
                        watch = o.optBoolean("watch")
                    )
                }
            }

            else -> null
        }
    }
}

/** This guest's files' directory under the app's [filesDir]: [filesDir] itself for the local guest. */
fun GuestRecord.dirIn(filesDir: File): File = if (this.filesDir.isEmpty()) filesDir else File(filesDir, this.filesDir)

/**
 * A feature that keeps something of the active guest beyond its link: told of
 * a switch once the old guest's detach has run and before the new guest can
 * attach, on the host's thread.
 */
interface GuestScoped {
    fun guestChanged(guest: GuestRecord)

    /** Remote [guest] was removed, with its files and preferences. */
    fun guestRemoved(guest: GuestRecord) {}
}
