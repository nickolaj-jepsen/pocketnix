package dev.nickolaj.pocketnix

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.nickolaj.pocketnix.agent.GuestJob
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.VisibilityContext
import dev.nickolaj.pocketnix.engine.VmSettings
import kotlin.reflect.KProperty
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** One preference file. */
interface KnobPrefs {
    /** The value under [key] as [type]'s value class; null when absent or stored as another type. */
    fun read(key: String, type: KnobType): Any?

    /** The Long under [key]; null when absent or stored as another type. */
    fun readLong(key: String): Long?

    /** Stores a Boolean, Int, Long or String. */
    fun write(key: String, value: Any)

    /** Stores [value], and returns whether it will be there after a crash: not on a full phone, though [read] gives it until then. */
    fun writeNow(key: String, value: String): Boolean

    fun remove(key: String)
}

/** [knob]'s stored value, for what [Settings] itself goes by, and so can't ask it; false in a release build, as [Settings] would say. */
internal fun KnobPrefs.debugSwitch(knob: Knob<Boolean>, debug: Boolean): Boolean = debug && read(knob.id, KnobType.BOOL) == true

/**
 * What every guest's [Settings] share: what [Visibility.When] predicates decide on, whose contract
 * is [VisibilityContext]'s, and word of each change. Safe from any thread.
 */
class KnobInputs(private val app: AppInfo, private val engines: () -> Set<String>) {
    constructor(app: AppInfo, engines: Set<String>) : this(app, { engines })

    private val seen = MutableStateFlow<Map<String, Map<String, Int>>>(emptyMap())

    private val count = MutableStateFlow(0)

    /** Another value at each [changed]. */
    val changes: StateFlow<Any> get() = count

    /** Some guest's values may read otherwise. Called after what changed them, as a follower reads at once. */
    fun changed() = count.update { it + 1 }

    fun context(guest: GuestRecord) = VisibilityContext(app, engines(), seen.value[guest.id])

    /** [guest]'s agent came up with [features], null from a legacy agent. */
    fun agentSeen(guest: GuestRecord, features: Map<String, Int>?) {
        seen.update { if (features == null) it - guest.id else it + (guest.id to features) }
        changed()
    }

    /** [guest] is gone: another record may come to have its id. */
    fun forget(guest: GuestRecord) = agentSeen(guest, null)
}

/**
 * The knobs' values ([KnobRegistry]) for a guest, and the app's state stored
 * beside them. A stored value reads back as stored, unparsed; a knob that
 * isn't visible in [inputs] reads its default, whatever is stored. Per-guest knobs live in the guest's file of [PREFS], the
 * rest in [PREFS] itself; for the local guest the two are one file.
 *
 * A guest may have any number of these, made for as little as one read. Those that share [inputs] share their changes.
 */
class Settings(
    private val prefs: (String) -> KnobPrefs,
    /** Whose values these are, asked at every read and write; after a change of it, [reread] is the caller's. */
    private val guest: () -> GuestRecord,
    private val inputs: KnobInputs
) : KnobValues {
    /** [guest]'s, in the app's preferences. */
    constructor(context: Context, guest: GuestRecord, inputs: KnobInputs) : this(
        { name -> SharedKnobPrefs(context.getSharedPreferences(name, Context.MODE_PRIVATE)) },
        { guest },
        inputs
    )

    private val shared = prefs(PREFS)
    private val own get() = ownOf(guest())

    private fun ownOf(g: GuestRecord) = prefs(g.prefsName(PREFS))

    /** Each [flow] takes its value again: whose it is may have changed. */
    fun reread() = inputs.changed()

    /** This guest's agent came up with [features] (see [KnobInputs.agentSeen]). */
    fun agentSeen(features: Map<String, Int>?) = inputs.agentSeen(guest(), features)

    /** Remote [gone] was removed; its id starts over in [inputs]. */
    fun forget(gone: GuestRecord) = inputs.forget(gone)

    /** This guest's features map as [VisibilityContext.features] has it. */
    val lastFeatures: Map<String, Int>? get() = inputs.context(guest()).features

    /** Changes when [visible]'s answers may have, beside a switch. */
    val visibilityChanges: StateFlow<Any> get() = inputs.changes

    /** [to]'s values, whichever guest this follows. */
    fun of(to: GuestRecord) = Settings(prefs, { to }, inputs)

    /** Values following [guest], whichever guest this follows. */
    fun of(guest: () -> GuestRecord) = Settings(prefs, guest, inputs)

    private fun storeOf(knob: Knob<*>, g: GuestRecord) = if (knob.perGuest) ownOf(g) else shared

    /** Whether [knob] is shown and takes its extra. */
    fun visible(knob: Knob<*>): Boolean = visible(knob, guest())

    private fun visible(knob: Knob<*>, g: GuestRecord) = knob.visibility.allows(inputs.context(g))

    override fun <T : Any> get(knob: Knob<T>): T {
        val g = guest()
        knob.storage?.let { return it.read(g) ?: knob.default }
        if (!visible(knob, g)) return knob.default
        return storeOf(knob, g).read(knob.id, knob.type)?.let(knob::ofType) ?: knob.default
    }

    override fun <T : Any> set(knob: Knob<T>, value: T) {
        val g = guest()
        val s = knob.storage
        if (s != null) s.write(g, value) else storeOf(knob, g).write(knob.id, value)
        inputs.changed()
    }

    // It reads through get, so there is no copy to go stale and none to keep for an instance that goes.
    override fun <T : Any> flow(knob: Knob<T>): StateFlow<T> = inputs.changes.view { get(knob) }

    var memoryMb by KnobRegistry.memoryMb
    var cpus by KnobRegistry.cpus
    var network by KnobRegistry.network
    var audio by KnobRegistry.audio
    var guestRam by KnobRegistry.guestRam
    var releaseUrl by KnobRegistry.releaseUrl
    var guiHashes by KnobRegistry.guiHashes
    var startOnBoot by KnobRegistry.startOnBoot
    var keepScreenOn by KnobRegistry.keepScreenOn
    var textSize by KnobRegistry.textSize
    var wakeLocks by KnobRegistry.wakeLocks

    /** When the last Android memory limiter kill the user was told of happened, in ms since the epoch. */
    var limiterKillSeen: Long
        get() = shared.readLong("limiterKillSeen") ?: 0
        set(v) = shared.write("limiterKillSeen", v)

    /** The guest's last config asked for the phone's GPU (`pocketnix.guest.gpu.enable`); read at each VM start. */
    var guestGpu: Boolean
        get() = own.read("guestGpu", KnobType.BOOL) as Boolean? ?: false
        set(v) = own.write("guestGpu", v)

    /** The guest's last config had a GUI (`pocketnix.guest.gui.enable`); true before the first. Read at each VM start. */
    var guestGui: Boolean
        get() = own.read("guestGui", KnobType.BOOL) as Boolean? ?: true
        set(v) = own.write("guestGui", v)

    /** The jobs in the guest's last config (`pocketnix.guest.jobs`): what the phone goes by while the VM is off. */
    var guestJobs: List<GuestJob>
        get() = runCatching { GuestJob.parseAll(JSONArray(string("guestJobs"))) }.getOrDefault(emptyList())
        set(v) = own.write("guestJobs", JSONArray(v.map { it.json() }).toString())

    /** How each job last went, by its name; a job that never ran has none. */
    val jobRecords: Map<String, JobRecord> get() = JobRecord.parseAll(string("jobRecords"))

    /** Stores [jobRecords], and returns whether they outlast a crash: a run begun without that could begin again at every one. */
    fun keepJobRecords(records: Map<String, JobRecord>): Boolean = own.writeNow("jobRecords", JobRecord.json(records).toString())

    /** The jobs the user was asked about and won't have the phone start the VM for, by name. */
    var jobsDeclined: Set<String>
        get() = runCatching { JSONArray(string("jobsDeclined")).let { a -> (0 until a.length()).mapTo(LinkedHashSet()) { a.getString(it) } } }.getOrDefault(emptySet())
        set(v) = own.write("jobsDeclined", JSONArray(v).toString())

    private fun string(key: String): String? = own.read(key, KnobType.STRING) as String?

    /** This guest's disk is another one: what the last one's config said isn't its. */
    fun forgetConfig() {
        own.remove("guestGpu")
        own.remove("guestGui")
        own.remove("guestJobs")
        own.remove("jobRecords")
    }

    /** The module's last terminal colours, so a cold start draws them before the agent sends them; null before the first. */
    var terminalColors: Map<String, String>?
        get() = (own.read("terminalColors", KnobType.STRING) as String?)?.let { s ->
            runCatching { JSONObject(s).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } }.getOrNull()
        }
        set(v) = if (v == null) own.remove("terminalColors") else own.write("terminalColors", JSONObject(v).toString())

    fun vm() = VmSettings(memoryMb = memoryMb, cpus = cpus, network = network, gpu = guestGpu, audio = audio, guestRam = guestRam, gui = guestGui)

    companion object {
        /** The preference file of the local guest's knobs and the app-wide ones. */
        const val PREFS = "settings"
    }
}

operator fun <T : Any> Knob<T>.getValue(values: KnobValues, property: KProperty<*>): T = values[this]

operator fun <T : Any> Knob<T>.setValue(values: KnobValues, property: KProperty<*>, value: T) {
    values[this] = value
}

internal class SharedKnobPrefs(private val prefs: SharedPreferences) : KnobPrefs {
    override fun read(key: String, type: KnobType): Any? {
        if (!prefs.contains(key)) return null
        // A value stored as another type throws.
        return runCatching {
            when (type) {
                KnobType.BOOL -> prefs.getBoolean(key, false)
                KnobType.INT -> prefs.getInt(key, 0)
                KnobType.STRING, KnobType.ENUM -> prefs.getString(key, null)
            }
        }.getOrNull()
    }

    override fun readLong(key: String): Long? = if (prefs.contains(key)) runCatching { prefs.getLong(key, 0) }.getOrNull() else null

    override fun write(key: String, value: Any) = prefs.edit {
        when (value) {
            is Boolean -> putBoolean(key, value)
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is String -> putString(key, value)
            else -> error("no preference type for ${value::class}")
        }
    }

    // Returns commit()'s Boolean result, which SharedPreferences.edit KTX discards.
    @SuppressLint("UseKtx")
    override fun writeNow(key: String, value: String): Boolean = prefs.edit().putString(key, value).commit()

    override fun remove(key: String) = prefs.edit { remove(key) }
}
