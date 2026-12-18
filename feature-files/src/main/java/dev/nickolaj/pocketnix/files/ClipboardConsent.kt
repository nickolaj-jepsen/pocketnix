package dev.nickolaj.pocketnix.files

import dev.nickolaj.pocketnix.core.EngineCapabilities
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobStorage
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import org.json.JSONObject

/** The active guest as the clipboard goes by it, and what the app keeps for each. Asked at every decision, from any thread. */
interface ClipboardGuests {
    /** The active guest's record, as the settings show it. */
    val saved: GuestRecord

    /** The record the connection was made for, which an edit of [saved] reaches only later. */
    val connected: GuestRecord

    /** The active guest's engine, whose `localDisk` says the guest is on this phone. */
    val engine: EngineCapabilities

    /** What [guest]'s own preferences hold as a string under [key], or null. */
    fun read(guest: GuestRecord, key: String): String?

    fun write(guest: GuestRecord, key: String, value: String)

    fun remove(guest: GuestRecord, key: String)
}

/**
 * The user's consent to send a machine off the phone Android's clipboard, each machine's own. A grant names an endpoint
 * and its pin, not just a guest's id: an edit can point the saved record at a new machine while the old connection is
 * still live, so it holds only while it names both. Writing it, whichever way and whatever was stored, has the
 * feature [forget] what it kept of the clipboard.
 */
internal class ClipboardConsent(private val guests: ClipboardGuests, private val forget: () -> Unit) {
    private val grant = object : KnobStorage<Boolean> {
        override fun read(guest: GuestRecord): Boolean? {
            if (guest !is GuestRecord.Remote) return null
            val granted = guests.read(guest, ID) ?: return false
            return granted == machineOf(guest) && granted == machineOf(guests.connected)
        }

        override fun write(guest: GuestRecord, value: Boolean) {
            if (guest !is GuestRecord.Remote) return
            if (value) guests.write(guest, ID, machineOf(guest)) else guests.remove(guest, ID)
            forget()
        }
    }

    val knob: Knob<Boolean> = Knob(ID, KnobType.BOOL, false, Visibility.Always, KnobScope.LIVE, perGuest = true, storage = grant)

    /** Whether the active guest has it. */
    fun granted(): Boolean = grant.read(guests.saved) == true

    private companion object {
        const val ID = "clipboard.sync"
    }
}

/**
 * The remote endpoint and its pin, encoded without delimiter ambiguities. A display-name edit preserves consent.
 * Stored grants are compared with it as strings: another field, order or encoding takes back every one.
 */
private fun machineOf(record: GuestRecord): String {
    if (record !is GuestRecord.Remote) return ""
    return JSONObject()
        .put("transport", record.transport.name)
        .put("host", record.host)
        .put("port", record.port)
        .put("user", record.user)
        .put("socket", record.socketPath)
        .put("key", record.hostKey ?: JSONObject.NULL)
        .toString()
}
