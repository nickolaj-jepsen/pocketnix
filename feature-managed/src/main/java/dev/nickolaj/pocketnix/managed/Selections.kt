package dev.nickolaj.pocketnix.managed

import android.content.Context
import androidx.core.content.edit
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.GuestRecord
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/** A service switch; [id] is a [Wire.ServiceId]'s. */
data class Service(val id: String, val label: String, val detail: String)

val SERVICES = Wire.ServiceId.entries.map {
    when (it) {
        // Port 2022 is the module's forwards.ssh hostPort for this switch.
        Wire.ServiceId.SSH -> Service(it.id, "SSH", "Log in from your computer on phone port 2022. Needs your public key in ~/.ssh/authorized_keys first.")

        Wire.ServiceId.TAILSCALE -> Service(it.id, "Tailscale", "Join your tailnet. Afterwards, run in a terminal: tailscale up")

        Wire.ServiceId.PODMAN -> Service(it.id, "Podman", "Run containers")

        Wire.ServiceId.GUI -> Service(it.id, "Desktop apps", "Show them as pages here, with their sound and the clipboard")
    }
}

/** What the app configures in a managed guest: its flake's pocketnix.json (go/internal/protocol Selections). */
data class Selections(val user: String, val services: Set<String>, val keepGenerations: Int = 0) {
    fun toJson(): JSONObject = JSONObject()
        .put("user", user)
        .put("services", JSONObject().apply { for (s in services) put(s, true) })
        .put("keepGenerations", keepGenerations)

    companion object {
        /** A Linux user name. */
        val USER_NAME = Regex(Wire.USER_NAME_PATTERN)

        /** A new guest's, which keeps a generation to go back to. An existing guest's stay as stored, as a change rebuilds it at its next connect. */
        fun forNewGuest(user: String, services: Set<String>) = Selections(user, services, keepGenerations = 1)

        /** [toJson]'s reverse; throws for an object without a user. */
        fun of(o: JSONObject): Selections {
            val services = o.optJSONObject("services") ?: JSONObject()
            return Selections(
                user = o.getString("user"),
                services = services.keys().asSequence().filter { services.optBoolean(it) }.toSet(),
                keepGenerations = o.optInt("keepGenerations")
            )
        }
    }
}

/**
 * The managed guest's settings, kept by the app so a fresh disk rebuilds to
 * the same system: the selections (null until set up) and the packages.
 */
interface ManagedStore {
    var selections: Selections?

    /** The guest may not run [selections] yet: set until a rebuild to them finishes. */
    var rebuildPending: Boolean

    var packages: Set<String>

    /** All of it, for [restore]. */
    fun snapshot(): JSONObject = JSONObject()
        .put("selections", selections?.toJson() ?: JSONObject.NULL)
        .put("rebuildPending", rebuildPending)
        .put("packages", JSONArray(packages.sorted()))

    /**
     * Back to what [snapshot] returned, on the phone's storage by the time this returns. Throws when it isn't; one it can't
     * read changes nothing.
     */
    fun restore(o: JSONObject)
}

/** [ManagedStore] in the active guest's `managed` prefs. */
class ManagedPrefs(private val context: Context, private val guest: () -> GuestRecord) : ManagedStore {
    private val prefs get() = context.getSharedPreferences(guest().prefsName(PREFS), Context.MODE_PRIVATE)

    override var selections: Selections?
        get() {
            val j = prefs.getString("selections", null) ?: return null
            return runCatching { Selections.of(JSONObject(j)) }.getOrNull()
        }
        set(v) = prefs.edit { putString("selections", v?.toJson()?.toString()) }

    override var rebuildPending: Boolean
        get() = prefs.getBoolean("rebuildPending", false)
        set(v) = prefs.edit { putBoolean("rebuildPending", v) }

    override var packages: Set<String>
        get() = strings(JSONArray(prefs.getString("packages", "[]")))
        set(v) = prefs.edit { putString("packages", JSONArray(v.sorted()).toString()) }

    override fun restore(o: JSONObject) {
        val selections = if (o.isNull("selections")) null else Selections.of(o.getJSONObject("selections"))
        val rebuildPending = o.getBoolean("rebuildPending")
        val packages = strings(o.getJSONArray("packages"))
        val written = prefs.edit()
            .putString("selections", selections?.toJson()?.toString())
            .putBoolean("rebuildPending", rebuildPending)
            .putString("packages", JSONArray(packages.sorted()).toString())
            .commit()
        if (!written) throw IOException("The app couldn't save the guest's choices.")
    }

    private fun strings(a: JSONArray): Set<String> = (0 until a.length()).map { a.getString(it) }.toSet()

    companion object {
        /** The preference file of the local guest's selections, the base of the others' ([GuestRecord.prefsName]). */
        const val PREFS = "managed"
    }
}
