package dev.nickolaj.pocketnix.engine.qemu

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONException
import org.json.JSONObject

/** QEMU's machine protocol, on the socket its `-mon` was given: one JSON object a line. */
internal class Qmp(input: InputStream, private val output: OutputStream) {
    private val reader = BufferedReader(input.reader())

    /**
     * The reason of the last SHUTDOWN event: `guest-reset` for a reboot under
     * `-action reboot=shutdown`, `guest-shutdown` for a poweroff. QEMU exits 0
     * for either, so this is the only way to tell them apart.
     */
    @Volatile var shutdownReason: String? = null
        private set

    /**
     * Reads the greeting and leaves QMP's negotiation mode.
     *
     * @throws IOException when QEMU goes first, or refuses
     */
    fun negotiate() {
        readLine() ?: throw IOException("QEMU closed QMP before its greeting")
        send(JSONObject().put("execute", "qmp_capabilities"))
        while (true) {
            val o = readLine() ?: throw IOException("QEMU closed QMP in its negotiation")
            if (o.has("return")) return
            if (o.has("error")) throw IOException("QMP refused its capabilities: $o")
        }
    }

    /** Follows events until QEMU closes the socket. */
    fun follow() {
        try {
            while (true) readLine() ?: return
        } catch (_: IOException) {
            // The socket went with QEMU.
        }
    }

    /** Asks QEMU to exit, flushing its disk writes first. @throws IOException when it's gone */
    fun quit() = send(JSONObject().put("execute", "quit"))

    private fun send(o: JSONObject) {
        output.write((o.toString() + "\n").toByteArray())
        output.flush()
    }

    // A line QEMU sent that isn't JSON is skipped: nothing here depends on it.
    private fun readLine(): JSONObject? {
        while (true) {
            val line = reader.readLine() ?: return null
            val o = try {
                JSONObject(line)
            } catch (_: JSONException) {
                continue
            }
            if (o.optString("event") == "SHUTDOWN") shutdownReason = o.optJSONObject("data")?.optString("reason")
            return o
        }
    }
}
