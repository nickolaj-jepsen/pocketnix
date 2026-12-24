// The phone and the guest's power and network; go/internal/protocol/host.go is the contract.
package dev.nickolaj.pocketnix.agent

import org.json.JSONObject

/** One logind inhibitor that asks the phone to stay awake. */
data class WakeHolder(val who: String, val why: String)

/** The agent's wake push: whether the guest holds a sleep inhibitor, and who. */
data class Wake(val held: Boolean, val holders: List<WakeHolder>) {
    companion object {
        fun parse(o: JSONObject): Wake {
            val a = o.optJSONArray("holders")
            val holders = if (a == null) {
                emptyList()
            } else {
                (0 until a.length()).map {
                    val h = a.getJSONObject(it)
                    WakeHolder(h.optString("who"), h.optString("why"))
                }
            }
            return Wake(o.optBoolean("held"), holders)
        }
    }
}

/** The phone's state as the guest may want it, sent as a host-state request. */
data class HostState(
    /** A tz database id. */
    val timeZone: String,
    /** A validated default network. */
    val online: Boolean,
    val metered: Boolean,
    /** On external power. */
    val charging: Boolean,
    val batteryLow: Boolean,
    val powerSave: Boolean,
    /** Bytes the guest's disk may still take on the phone; null until known. */
    val storageAvailable: Long? = null,
    /** Android's dark theme; null where nobody asked. */
    val dark: Boolean? = null
) {
    fun request(): JSONObject = JSONObject()
        .put("type", "host-state")
        .put(
            "host",
            JSONObject()
                .put("timeZone", timeZone)
                .put("online", online)
                .put("metered", metered)
                .put("charging", charging)
                .put("batteryLow", batteryLow)
                .put("powerSave", powerSave)
                .apply {
                    storageAvailable?.let { put("storageAvailable", it) }
                    dark?.let { put("dark", it) }
                }
        )
}
