package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.core.WindowKind
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class SavedWindow(val kind: WindowKind, val id: String)

data class SavedColumn(val windows: List<SavedWindow>, val focused: Int = 0, val width: Width = Width.FULL, val mode: Mode = Mode.STACK)

/** A strip's order as it's kept over a restart of the app. [focused] is an index in [columns]; null for the launcher. */
data class SavedStrip(val columns: List<SavedColumn> = emptyList(), val focused: Int? = null)

/**
 * What of the strip can be found again: not the console, nor a window whose saved id isn't known. While the window
 * that had the focus at the last save isn't back yet, it still counts as the focused one.
 */
fun Strip.saved(): SavedStrip {
    val front = remembered?.let { r -> columns.firstOrNull { c -> c.windows.any { it.kind == r.kind && it.saved == r.saved } }?.id } ?: (focus as? Focus.On)?.column
    var focused: Int? = null
    val saved = ArrayList<SavedColumn>()
    for (c in columns) {
        val (windows, at) = c.windows.map { p -> SavedWindow(p.kind, p.saved).takeIf { p.kind != WindowKind.CONSOLE && p.saved.isNotEmpty() } }.keep(c.focused)
        if (windows.isEmpty()) continue
        if (c.id == front) focused = saved.size
        saved += SavedColumn(windows, at, c.width, c.mode)
    }
    return SavedStrip(saved, focused)
}

/** One guest's [SavedStrip] in a file. Any thread, one at a time. */
class StripFile(private val dir: File) {
    /** The saved strip; null when there's none, or none this app can use. */
    fun read(): SavedStrip? {
        val file = File(dir, NAME)
        return try {
            if (file.length() > MAX_BYTES) null else parse(file.readText())
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Replaces the saved strip, as a whole or not at all.
     *
     * @throws IOException when it can't; the old one is still there
     */
    fun write(strip: SavedStrip) {
        dir.mkdirs()
        val tmp = File(dir, "$NAME.tmp")
        try {
            FileOutputStream(tmp).use {
                it.write(format(strip).toByteArray())
                // The rename is what a crash mustn't reorder ahead of the bytes.
                it.fd.sync()
            }
            if (!tmp.renameTo(File(dir, NAME))) throw IOException("rename to $NAME failed")
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    /** Forgets the saved strip, and the directory if that leaves it empty. */
    fun delete() {
        File(dir, NAME).delete()
        dir.delete()
    }

    companion object {
        const val NAME = "shell.json"
        const val MAX_BYTES = 256 * 1024

        /** A window with a longer id is left out. */
        const val MAX_ID = 256
        private const val VERSION = 1

        fun format(strip: SavedStrip): String {
            val columns = strip.columns.map { c ->
                JSONObject()
                    .put("width", c.width.wire)
                    .put("mode", c.mode.wire)
                    .put("focused", c.focused)
                    .put("windows", JSONArray(c.windows.map { JSONObject().put("kind", it.kind.wire).put("id", it.id) }))
            }
            // A null puts nothing.
            return JSONObject().put("version", VERSION).put("focused", strip.focused).put("columns", JSONArray(columns)).toString()
        }

        /** The strip in [text]; null when it's no JSON or another version's. Windows this app can't use are left out. */
        fun parse(text: String): SavedStrip? {
            val o = try {
                JSONObject(text)
            } catch (_: JSONException) {
                return null
            }
            if (o.opt("version") != VERSION) return null
            val front = o.optInt("focused", -1)
            var focused: Int? = null
            val columns = ArrayList<SavedColumn>()
            for ((i, c) in o.optJSONArray("columns").objects().withIndex()) {
                val (windows, at) = c?.optJSONArray("windows").objects().map { it?.let(::window) }.keep(c?.optInt("focused") ?: 0)
                if (c == null || windows.isEmpty()) continue
                if (i == front) focused = columns.size
                val width = Width.entries.firstOrNull { it.wire == c.opt("width") } ?: Width.FULL
                val mode = Mode.entries.firstOrNull { it.wire == c.opt("mode") } ?: Mode.STACK
                columns += SavedColumn(windows, at, width, mode)
            }
            return SavedStrip(columns, focused)
        }

        private fun window(o: JSONObject): SavedWindow? {
            val kind = WindowKind.entries.firstOrNull { it.wire == o.opt("kind") } ?: return null
            val id = o.opt("id") as? String ?: return null
            return SavedWindow(kind, id).takeIf { id.length in 1..MAX_ID && kind != WindowKind.CONSOLE }
        }

        private fun JSONArray?.objects(): List<JSONObject?> = if (this == null) emptyList() else List(length()) { optJSONObject(it) }
    }
}
