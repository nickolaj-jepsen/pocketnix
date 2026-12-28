// The app's side of the agent wire protocol; go/internal/protocol is the contract, and [Wire] its constants.
package dev.nickolaj.pocketnix.agent

import dev.nickolaj.pocketnix.core.peerText
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONArray
import org.json.JSONObject

object Protocol {
    /** The app speaks MIN_VERSION..VERSION; the agent picks one (go/internal/protocol Negotiate). */
    const val VERSION = Wire.VERSION
    const val MIN_VERSION = Wire.MIN_VERSION
    const val PORT = Wire.CONTROL_PORT

    /**
     * The app's features map, sent in its Hellos: the features it speaks, at
     * their versions. Not every feature in [Wire]: one goes here when the app
     * has its side of it.
     */
    val FEATURES: Map<String, Int> = mapOf(
        Wire.FEATURE_TERMINAL to Wire.FEATURE_TERMINAL_VERSION,
        Wire.FEATURE_FORWARD to Wire.FEATURE_FORWARD_VERSION,
        Wire.FEATURE_GUI to Wire.FEATURE_GUI_VERSION,
        Wire.FEATURE_VIDEO to Wire.FEATURE_VIDEO_VERSION,
        Wire.FEATURE_AUDIO to Wire.FEATURE_AUDIO_VERSION,
        Wire.FEATURE_FILES to Wire.FEATURE_FILES_VERSION,
        Wire.FEATURE_HOST_FS to Wire.FEATURE_HOST_FS_VERSION,
        Wire.FEATURE_CONTROL to Wire.FEATURE_CONTROL_VERSION,
        Wire.FEATURE_MANAGED to Wire.FEATURE_MANAGED_VERSION,
        Wire.FEATURE_HOST to Wire.FEATURE_HOST_VERSION,
        Wire.FEATURE_NOTIFY to Wire.FEATURE_NOTIFY_VERSION,
        Wire.FEATURE_CLIPBOARD to Wire.FEATURE_CLIPBOARD_VERSION,
        Wire.FEATURE_WATCH to Wire.FEATURE_WATCH_VERSION,
        Wire.FEATURE_JOBS to Wire.FEATURE_JOBS_VERSION
    )

    /**
     * What an agent that sends no features map serves: protocol 1's behaviours,
     * as the features that existed before the map, each at version 1. Fixed, as
     * those agents are.
     */
    val LEGACY_FEATURES: Map<String, Int> = mapOf(
        Wire.FEATURE_TERMINAL to 1,
        Wire.FEATURE_FORWARD to 1,
        Wire.FEATURE_GUI to 1,
        Wire.FEATURE_AUDIO to 1,
        Wire.FEATURE_FILES to 1,
        Wire.FEATURE_HOST_FS to 1,
        Wire.FEATURE_CONTROL to 1,
        Wire.FEATURE_MANAGED to 1,
        Wire.FEATURE_HOST to 1,
        Wire.FEATURE_NOTIFY to 1,
        Wire.FEATURE_CLIPBOARD to 1
    )

    /** The Hello that opens every stream, from an app that serves [features] on it. */
    fun hello(stream: String, app: String, features: Map<String, Int> = FEATURES, extra: JSONObject.() -> Unit = {}): JSONObject = JSONObject().apply {
        put("type", Wire.TYPE_HELLO)
        put("version", VERSION)
        put("minVersion", MIN_VERSION)
        put("app", app)
        put("stream", stream)
        put("features", JSONObject(features))
        extra()
    }

    /** Writes one JSON line in a single write. */
    fun writeJson(out: OutputStream, obj: JSONObject) {
        out.write((obj.toString() + "\n").toByteArray(Charsets.UTF_8))
        out.flush()
    }

    /** Reads one line a byte at a time, so a following frame or raw stream stays unread. */
    fun readLine(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("stream ended inside a line")
            if (b == '\n'.code) return buf.toString(Charsets.UTF_8.name())
            if (buf.size() >= Wire.MAX_LINE) throw IOException("line too long")
            buf.write(b)
        }
    }

    /** Reads the agent's answer to a Hello, throwing [AgentException] for an error reply. */
    fun readHello(input: InputStream): JSONObject {
        val msg = JSONObject(readLine(input))
        when (msg.optString("type")) {
            Wire.TYPE_HELLO -> {
                val v = msg.optInt("version")
                if (v !in MIN_VERSION..VERSION) throw AgentException("the agent chose protocol $v; the app speaks $MIN_VERSION–$VERSION")
                return msg
            }

            Wire.TYPE_ERROR -> throw AgentException.of(msg)

            else -> throw IOException("expected hello, got ${msg.optString("type")}")
        }
    }

    /** A Hello's features map, name to version; null from a legacy peer, which sends none. Entries that aren't numbers are left out. */
    fun features(hello: JSONObject): Map<String, Int>? {
        val o = hello.optJSONObject("features") ?: return null
        return o.keys().asSequence().mapNotNull { k -> (o.opt(k) as? Number)?.let { k to it.toInt() } }.toMap()
    }
}

/**
 * Whether an agent with this features map serves [feature] at [version] or
 * later; a null map is a legacy agent's, which serves [Protocol.LEGACY_FEATURES].
 */
fun Map<String, Int>?.serves(feature: String, version: Int = 1): Boolean = ((this ?: Protocol.LEGACY_FEATURES)[feature] ?: 0) >= version

/**
 * The agent refused a request. [code] is what it means (a `Wire.CODE_*`): the
 * code the agent sent or, from an agent that sends none, the one its message's
 * prefix stands for ([Wire.LEGACY_CODES]); null for any other failure.
 */
class AgentException(message: String, sentCode: String? = null) : IOException(message) {
    val code: String? = sentCode?.takeIf { it.isNotEmpty() } ?: Wire.LEGACY_CODES.entries.firstOrNull { message.startsWith(it.key) }?.value

    companion object {
        /** The exception for an agent's error message ([Wire.TYPE_ERROR]). */
        fun of(msg: JSONObject) = AgentException(peerText(msg.optString("message"), MESSAGE_MAX, keepLines = true), msg.optString("code"))

        // Generous: a failed build's message is shown whole.
        private const val MESSAGE_MAX = 4096
    }
}

/** [udp] forwards datagrams instead of TCP connections; the two may share a [hostPort]. */
data class Forward(val name: String, val guestPort: Int, val hostPort: Int, val lan: Boolean, val udp: Boolean = false)

data class Profile(val name: String, val command: String?)

data class ExtraKey(val key: String, val popup: String?, val label: String?)

data class Theme(val colors: Map<String, String>, val font: String?, val fontSha256: String?)

/** A command-palette entry; [submit] presses Enter after typing [command]. */
data class Snippet(val name: String, val command: String, val submit: Boolean)

/** Per-app GUI settings from the module (gui-protocol.md, Contract); null inherits. */
data class GuiAppSettings(val size: String?, val input: String?) {
    companion object {
        fun parse(o: JSONObject?) = GuiAppSettings(o?.optStringOrNull("size"), o?.optStringOrNull("input"))
    }
}

/** The guest's GUI: [enable] keeps the GUI stream open. */
data class GuiConfig(val enable: Boolean, val defaults: GuiAppSettings, val appDefaults: Map<String, GuiAppSettings>) {
    companion object {
        fun parse(o: JSONObject): GuiConfig {
            val apps = o.optJSONObject("appDefaults") ?: JSONObject()
            return GuiConfig(
                enable = o.optBoolean("enable"),
                defaults = GuiAppSettings.parse(o.optJSONObject("defaults")),
                appDefaults = apps.keys().asSequence().associateWith { GuiAppSettings.parse(apps.optJSONObject(it)) }
            )
        }
    }
}

/** A job of the guest's that the phone may boot it for (go/internal/protocol Job), once what it asks for holds. */
data class GuestJob(
    val name: String,
    val charging: Boolean,
    val unmetered: Boolean,
    /** The least time between runs. */
    val intervalMs: Long,
    /** How long the agent lets a run take. */
    val limitMs: Long
) {
    /** As the agent sends it: [parseAll] gives the same job back. */
    fun json(): JSONObject = JSONObject()
        .put("name", name)
        .put("conditions", JSONArray(listOfNotNull(Wire.JOB_CHARGING.takeIf { charging }, Wire.JOB_UNMETERED.takeIf { unmetered })))
        .put("intervalSeconds", intervalMs / 1000)
        .put("limitSeconds", limitMs / 1000)

    companion object {
        private val NAME = Regex(Wire.JOB_NAME_PATTERN)

        /** Longer than a phone lives, and no date that far off overflows. */
        private const val MAX_SECONDS = 100L * 365 * 24 * 60 * 60

        /**
         * The jobs in [list] that can run on just the terms they declare; never throws. One with anything missing, malformed
         * or unknown is left out, and so are all that share a name, as the agent runs whichever it finds first.
         */
        fun parseAll(list: JSONArray?): List<GuestJob> {
            val jobs = list?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? JSONObject } }.orEmpty()
            val named = jobs.groupingBy { it.opt("name") }.eachCount()
            return jobs.filter { named[it.opt("name")] == 1 }.mapNotNull(::parse)
        }

        private fun parse(o: JSONObject): GuestJob? {
            val name = (o.opt("name") as? String)?.takeIf(NAME::matches) ?: return null
            val listed = o.opt("conditions") as? JSONArray ?: return null
            val conditions = (0 until listed.length()).mapTo(HashSet()) { listed.opt(it) }
            if (!setOf(Wire.JOB_CHARGING, Wire.JOB_UNMETERED).containsAll(conditions)) return null
            val interval = seconds(o, "intervalSeconds") ?: return null
            val limit = seconds(o, "limitSeconds")?.takeIf { it > 0 } ?: return null
            return GuestJob(
                name,
                charging = Wire.JOB_CHARGING in conditions,
                unmetered = Wire.JOB_UNMETERED in conditions,
                intervalMs = interval.coerceIn(Wire.MIN_JOB_INTERVAL_SECONDS.toLong(), MAX_SECONDS) * 1000,
                limitMs = limit.coerceAtMost(MAX_SECONDS) * 1000
            )
        }

        private fun seconds(o: JSONObject, key: String): Long? = when (val v = o.opt(key)) {
            is Int -> v.toLong()
            is Long -> v
            else -> null
        }
    }
}

/** Where the run [ref] of [job] is (go/internal/protocol JobState). Once [ended], it stays as it is. */
data class JobState(
    val job: String,
    val ref: String,
    /** One of the protocol's Job* phases, or a newer agent's, which is final. */
    val phase: String,
    /** Why it failed or overran, in the guest's words, fit to show; oldest first. */
    val log: List<String>
) {
    val ended: Boolean get() = phase != Wire.JOB_RUNNING

    companion object {
        /** Null for anything but a job-state that names its run and phase; never throws. */
        fun parse(o: JSONObject): JobState? {
            if (o.optString("type") != Wire.TYPE_JOB_STATE) return null
            fun text(key: String) = (o.opt(key) as? String)?.takeIf { it.isNotEmpty() }
            val log = o.optJSONArray("log")?.let { a -> (maxOf(0, a.length() - Wire.JOB_LOG_LINES) until a.length()).mapNotNull { a.opt(it) as? String } }
            return JobState(
                job = text("job") ?: return null,
                ref = text("ref") ?: return null,
                phase = text("phase") ?: return null,
                log = log.orEmpty().map { peerText(it, Wire.JOB_LOG_LINE_BYTES) }
            )
        }
    }
}

/** What the NixOS module declares for the app; arrives on the control stream. */
data class GuestConfig(
    val hostname: String,
    val forwards: List<Forward>,
    val profiles: List<Profile>,
    val defaultProfile: String,
    val extraKeys: List<List<ExtraKey>>,
    val theme: Theme,
    val snippets: List<Snippet> = emptyList(),
    /** Null from an agent without GUI support. */
    val gui: GuiConfig? = null,
    /** The flake of a guest the app manages, or null. */
    val managedFlake: String? = null,
    /** Whom a managed guest runs sessions as; null when its agent doesn't say. */
    val managedUser: String? = null,
    /** The module asks for the phone's GPU from the VM's next start. */
    val gpu: Boolean = false,
    /** The agent serves the `audio` stream (go/internal/protocol's Config.Audio). */
    val audio: Boolean = false,
    /** What the phone may boot the guest for, by unique names. */
    val jobs: List<GuestJob> = emptyList()
) {
    companion object {
        fun parse(json: String, features: Map<String, Int>? = null): GuestConfig = parse(JSONObject(json), features)

        /**
         * The config [o], less what the agent's [features] map (null: a legacy
         * agent's) leaves out: without `gui` or `video` it has no [gui], without
         * `audio` no [audio], without `forward` no [forwards], and without `jobs` no [jobs].
         */
        fun parse(o: JSONObject, features: Map<String, Int>? = null): GuestConfig {
            val t = o.optJSONObject("terminal") ?: JSONObject()
            val theme = t.optJSONObject("theme") ?: JSONObject()
            val colors = theme.optJSONObject("colors") ?: JSONObject()
            return GuestConfig(
                hostname = peerText(o.optString("hostname")),
                forwards = o.optJSONArray("forwards").objects().takeIf { features.serves(Wire.FEATURE_FORWARD) }.orEmpty().map {
                    val guest = it.getInt("guestPort")
                    Forward(
                        it.optString("name"),
                        guest,
                        it.optInt("hostPort", guest).takeIf { p -> p > 0 } ?: guest,
                        it.optBoolean("lan"),
                        udp = it.optString("protocol") == "udp"
                    )
                },
                profiles = t.optJSONArray("profiles").objects().map { Profile(it.getString("name"), it.optStringOrNull("command")) },
                defaultProfile = t.optString("defaultProfile"),
                extraKeys = t.optJSONArray("extraKeys").arrays().map { row ->
                    row.objects().map { ExtraKey(it.getString("key"), it.optStringOrNull("popup"), it.optStringOrNull("label")) }
                },
                theme = Theme(
                    colors = colors.keys().asSequence().associateWith { colors.getString(it) },
                    font = theme.optStringOrNull("font"),
                    fontSha256 = theme.optStringOrNull("fontSha256")
                ),
                snippets = t.optJSONArray("snippets").objects().map {
                    Snippet(it.getString("name"), it.getString("command"), it.optBoolean("submit"))
                },
                gui = o.optJSONObject("gui")?.takeIf { features.serves(Wire.FEATURE_GUI) || features.serves(Wire.FEATURE_VIDEO) }?.let(GuiConfig::parse),
                managedFlake = o.optJSONObject("managed")?.optStringOrNull("flake"),
                managedUser = o.optJSONObject("managed")?.optStringOrNull("user"),
                gpu = o.optBoolean("gpu"),
                audio = o.optBoolean("audio") && features.serves(Wire.FEATURE_AUDIO),
                jobs = if (features.serves(Wire.FEATURE_JOBS)) GuestJob.parseAll(o.optJSONArray("jobs")) else emptyList()
            )
        }
    }
}

/** One system profile generation. */
data class Generation(
    val number: Int,
    val path: String,
    /** Unix seconds. */
    val date: Long,
    val label: String?,
    val current: Boolean,
    val booted: Boolean
)

/** The guest's update state, pushed by the agent (go/internal/protocol/updates.go). */
data class Updates(
    val sources: List<String>,
    /** One of the protocol's Update* states. */
    val state: String,
    val op: Int,
    val current: String,
    val booted: String,
    val available: String?,
    val source: String?,
    /** Unix seconds of the last finished check, or 0. */
    val checkedAt: Long,
    val error: String?,
    val log: List<String>,
    /** Newest first. */
    val generations: List<Generation>,
    /** What applying [available] costs; the local source only. */
    val plan: Plan? = null,
    /** What the last operation stopped short of building; repeat it allowing builds to go on. */
    val blocked: Plan? = null,
    /** The nixpkgs attributes in a managed guest's user profile. */
    val packages: List<String> = emptyList(),
    val run: RunResult? = null,
    /** [error]'s code (a `Wire.CODE_*`); null when it has none, always from an older agent. */
    val errorCode: String? = null
) {
    val busy: Boolean get() = state != "idle"

    /** It changes the system or the store, which a reboot would cut off; a check or a download only starts over. */
    val rebootCuts: Boolean get() = busy && state != "checking" && state != "fetching"

    /** The running system isn't the booted one: a reboot boots what a switch only activated. */
    val rebootPending: Boolean get() = booted.isNotEmpty() && current.isNotEmpty() && booted != current

    companion object {
        fun parse(o: JSONObject) = Updates(
            sources = o.optJSONArray("sources").strings(),
            state = o.optString("state", "idle"),
            op = o.optInt("op"),
            current = o.optString("current"),
            booted = o.optString("booted"),
            available = o.optStringOrNull("available"),
            source = o.optStringOrNull("source"),
            checkedAt = o.optLong("checkedAt"),
            error = o.optStringOrNull("error"),
            log = o.optJSONArray("log").strings(),
            generations = o.optJSONArray("generations").objects().map {
                Generation(
                    number = it.getInt("number"),
                    path = it.getString("path"),
                    date = it.optLong("date"),
                    label = it.optStringOrNull("label"),
                    current = it.optBoolean("current"),
                    booted = it.optBoolean("booted")
                )
            },
            plan = o.optJSONObject("plan")?.let(Plan::parse),
            blocked = o.optJSONObject("blocked")?.let(Plan::parse),
            packages = o.optJSONArray("packages").strings(),
            run = o.optJSONObject("run")?.let {
                RunResult(it.getString("package"), it.optJSONArray("apps").strings(), it.optStringOrNull("command"))
            },
            errorCode = o.optStringOrNull("errorCode")
        )
    }
}

/** The guest's root filesystem, in bytes (go/internal/protocol Storage); [available] is what the storage balloon leaves it. */
data class GuestStorage(val total: Long, val used: Long, val available: Long) {
    companion object {
        fun parse(o: JSONObject) = GuestStorage(o.optLong("total"), o.optLong("used"), o.optLong("available"))
    }
}

/** The guest's listeners the app may offer to forward (go/internal/protocol PortListeners). */
data class PortListeners(
    /** Allowed forwards bind 0.0.0.0, not 127.0.0.1. */
    val lan: Boolean,
    /** Guest ports, ascending, at most [MAX_PORTS]. */
    val ports: List<Int>
) {
    companion object {
        const val MAX_PORTS = Wire.MAX_PORT_LISTENERS

        /** Null for anything but a well-formed port-listeners message; never throws. */
        fun parse(line: String): PortListeners? = runCatching { JSONObject(line) }.getOrNull()?.let(::parse)

        fun parse(o: JSONObject): PortListeners? {
            if (o.optString("type") != Wire.TYPE_PORT_LISTENERS) return null
            val a = o.optJSONArray("ports") ?: return null
            val ports = (0 until a.length()).map { i ->
                (a.opt(i) as? Int)?.takeIf { it in 1..65535 } ?: return null
            }
            return PortListeners(o.optBoolean("lan"), ports.sorted().distinct().take(MAX_PORTS))
        }
    }
}

/** What realising a system or package costs: bytes to download, and the packages it would compile on the phone. */
data class Plan(val download: Long, val builds: List<String>) {
    companion object {
        fun parse(o: JSONObject) = Plan(o.optLong("download"), o.optJSONArray("builds").strings())
    }
}

/** How to start what a run request fetched: launch one of [apps], or else run [command] in a tab. */
data class RunResult(val pkg: String, val apps: List<String>, val command: String?)

private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

private fun JSONArray?.arrays(): List<JSONArray> = if (this == null) emptyList() else (0 until length()).map { getJSONArray(it) }

private fun JSONObject.optStringOrNull(key: String): String? = if (has(key) && !isNull(key)) getString(key).takeIf { it.isNotEmpty() } else null
