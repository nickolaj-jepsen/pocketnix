package dev.nickolaj.pocketnix.managed

import android.content.Context
import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestStorage
import dev.nickolaj.pocketnix.agent.Plan
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureDialog
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.FeatureUi
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.RequirementPrompt
import dev.nickolaj.pocketnix.core.TabEntry
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.engine.DiskImage
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Where [ManagedFeature] meets the phone: [AndroidManaged] on the phone. */
interface ManagedPhone {
    /** Where the guest's disk image goes; a setup refuses while one is there. */
    val disk: File

    /** Where the release's package index is kept. */
    val packageDir: File

    /** Grows the new image [part] to the disk's size, with the storage balloon. */
    fun grow(part: File)

    /** Keeps the app's process alive while [ManagedFeature.setup] works; what keeps it ends with the setup. */
    fun keepAlive()
}

/** [ManagedPhone] on the app's [context]; [startKeeper] starts what keeps the process alive. */
class AndroidManaged(private val context: Context, private val startKeeper: () -> Unit) : ManagedPhone {
    override val disk: File get() = DiskImage.file(context)
    override val packageDir: File get() = File(context.filesDir, "packages")

    // The base image is this app's release, whose agent has the storage balloon.
    override fun grow(part: File) = DiskImage.grow(context, part, balloon = true)

    override fun keepAlive() = startKeeper()
}

/**
 * A guest the app manages (pocketnix.guest.managed): set up from the
 * release's base image, brought in line with [store] each time it connects,
 * and rebuilt, updated, given packages and asked to run them from the app.
 *
 * A setup works while the guest is off; the rest asks the agent, and fails
 * with why while the feature is detached.
 */
class ManagedFeature(
    private val phone: ManagedPhone,
    /** The app's selections and packages, kept across disks. */
    val store: ManagedStore,
    app: AppInfo,
    knobValues: KnobValues,
    /** Where debug builds take the release's files from instead of GitHub ([Release.url]). */
    releaseUrl: Knob<String>,
    /** Outlives the attaches: setups and retried syncs run here. */
    private val scope: CoroutineScope
) : Feature {
    override val id = Wire.FEATURE_MANAGED

    override val knobs: List<Knob<*>> = listOf(releaseUrl)

    /** This app's release, whose base image and packages it installs and whose version its flake pins. */
    val release = Release(app) { knobValues[releaseUrl] }

    val index = PackageIndex(phone.packageDir, release)

    /** Setting up a disk from the base image. */
    sealed interface Setup {
        data object Idle : Setup

        /** Bytes so far and in all (0 if unknown); [unpacking] once downloaded. */
        data class Working(val done: Long, val total: Long, val unpacking: Boolean) : Setup

        data class Failed(val message: String) : Setup
    }

    private val _setup = MutableStateFlow<Setup>(Setup.Idle)
    val setup: StateFlow<Setup> = _setup.asStateFlow()

    private val _syncError = MutableStateFlow<String?>(null)

    /** Why the guest isn't running the app's selections yet; the next connect tries again. */
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    // One operation at a time from here; the agent refuses a second anyway.
    private val ops = Mutex()

    // The last attach's channel, whose config and updates outlive an agent restart; asked only while attached.
    @Volatile private var control: ControlChannel? = null

    @Volatile private var attached = false

    override val ui: FeatureUi = Contributions(
        _syncError.map { err -> listOfNotNull(err?.let { Banner("managed-sync", "Your settings aren't applied yet: $it", listOf(UiAction("Retry", ::retrySync))) }) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())
    )

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val control = host.control
        this.control = control
        attached = true
        scope.launch {
            control.config.map { it?.managedFlake != null }.distinctUntilChanged().collectLatest { managed -> if (managed) trySync(control) }
        }
    }

    // The attach's scope ends its sync; an operation under way ends with the link.
    override fun detach(closeWindows: Boolean) {
        attached = false
    }

    override fun dump(): List<String> {
        val control = control
        return buildList {
            add("setup=${setup.value} managed=${control?.config?.value?.managedFlake}")
            control?.updates?.value?.let { u ->
                add("updates state=${u.state} op=${u.op} available=${u.available} plan=${u.plan} blocked=${u.blocked} error=${u.error}")
                add("updates packages=${u.packages} run=${u.run} generations=${u.generations.map { "${it.number}${if (it.current) "*" else ""}" }}")
            }
        }
    }

    /** The last [lines] of the updates' log, empty while there are none. */
    fun log(lines: Int): List<String> = control?.updates?.value?.log?.takeLast(lines).orEmpty()

    /** Runs the sync a connect runs again, after [syncError]. */
    fun retrySync() {
        val control = control?.takeIf { attached } ?: return
        scope.launch { trySync(control) }
    }

    private suspend fun trySync(control: ControlChannel) {
        try {
            sync(control)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sync: ${e.message}")
        }
    }

    /**
     * Makes the disk from the base image, keeps [selections] for the guest's
     * first rebuild, and calls [onReady]. Refuses while a disk exists.
     */
    fun install(selections: Selections, onReady: () -> Unit) {
        if (_setup.value is Setup.Working) return
        _setup.value = Setup.Working(0, 0, false)
        phone.keepAlive()
        scope.launch {
            try {
                withContext(Dispatchers.IO) { installImage() }
                store.selections = selections
                store.rebuildPending = true
                _setup.value = Setup.Idle
                onReady()
            } catch (e: Exception) {
                Log.w(TAG, "setup", e)
                _setup.value = Setup.Failed(e.message ?: e.toString())
            }
        }
    }

    private fun installImage() {
        val disk = phone.disk
        if (disk.exists()) throw IOException("a disk image exists already")
        val name = release.baseImage()
        val gz = disk.resolveSibling("$name.part")
        Release.download(release.url(name), gz) { done, total -> _setup.value = Setup.Working(done, total, false) }
        Release.verify(release.url("$name.sha256"), gz)
        val part = File(disk.path + ".part")
        Release.unpack(gz, part) { done, total -> _setup.value = Setup.Working(done, total, true) }
        phone.grow(part)
        if (!part.renameTo(disk)) throw IOException("couldn't move the image into place")
        gz.delete()
    }

    /**
     * Brings a guest that just connected in line with [store]: a disk that
     * didn't have these selections, or whose rebuild to them didn't finish,
     * rebuilds (without building on the phone: the agent's blocked plan asks
     * for that), then gets the packages it lacks.
     */
    private suspend fun sync(control: ControlChannel) {
        val sel = store.selections ?: return
        val answer = writeSelections(control, sel)
        if (answer.optBoolean("changed") || store.rebuildPending) {
            store.rebuildPending = true
            // An agent that just booted may be pruning: wait rather than fail as busy.
            control.updates.filterNotNull().first { !it.busy }
            val err = rebuild(sel, null)
            _syncError.value = err
            if (err != null) {
                Log.w(TAG, "rebuild to the app's selections: $err")
                return
            }
        }
        val have = control.updates.filterNotNull().first().packages.toSet()
        val missing = store.packages - have
        if (missing.isNotEmpty()) runOp(JSONObject().put("type", Wire.TYPE_PACKAGE_ADD).put("packages", JSONArray(missing.sorted())))
    }

    private suspend fun writeSelections(control: ControlChannel, sel: Selections): JSONObject = control.call(JSONObject().put("type", Wire.TYPE_SELECTIONS).put("selections", sel.toJson()))

    private fun control(): ControlChannel = control?.takeIf { attached } ?: throw IOException("the agent isn't connected")

    /**
     * Writes [sel] and rebuilds the guest from it, pinned to this app's
     * release: checks, then asks [confirm] about anything it would compile on
     * the phone, then switches. Returns why it failed, or null (also when
     * [confirm] said no, which leaves the selections pending).
     */
    suspend fun rebuild(sel: Selections, confirm: (suspend (Plan) -> Boolean)?): String? {
        store.selections = sel
        val outcome = try {
            if (writeSelections(control(), sel).optBoolean("changed")) store.rebuildPending = true
            checkAndApply(::runOp, confirm, release.pin)
        } catch (e: IOException) {
            UpdateOutcome.Failed(e.message ?: e.toString())
        }
        if (outcome == UpdateOutcome.Done && control?.updates?.value?.blocked == null) {
            store.rebuildPending = false
            _syncError.value = null
        }
        return outcome.error
    }

    /**
     * Checks for and applies an update, as [rebuild] does without new
     * selections (see [checkAndApply]). Returns why it failed, or null (also
     * when [confirm] said no).
     */
    suspend fun update(confirm: (suspend (Plan) -> Boolean)?): String? = checkAndApply(::runOp, confirm, release.pin).error

    /**
     * Sends an update request of [type] ([generation] for switch-generation,
     * [pin] for a check); its progress arrives in [ControlChannel.updates].
     * Returns why the agent refused, or null.
     */
    suspend fun updateRequest(type: String, generation: Int? = null, pin: String? = null): String? {
        val req = JSONObject().put("type", type)
        if (generation != null) req.put("generation", generation)
        if (pin != null) req.put("pin", pin)
        return runCatching { control().call(req) }.exceptionOrNull()?.message
    }

    /** The guest's root filesystem's use, or null while the agent can't say. */
    suspend fun storage(): GuestStorage? = runCatching { GuestStorage.parse(control().call(JSONObject().put("type", Wire.TYPE_STORAGE))) }.getOrNull()

    /** Installs a package into the user's profile and keeps it. The answer's blocked plan says what it would build. */
    suspend fun addPackage(attr: String, allowBuilds: Boolean): Updates {
        val u = runOp(JSONObject().put("type", Wire.TYPE_PACKAGE_ADD).put("packages", JSONArray(listOf(attr))).put("allowBuilds", allowBuilds))
        if (attr in u.packages) store.packages = store.packages + attr
        return u
    }

    suspend fun removePackage(attr: String): Updates {
        store.packages = store.packages - attr
        return runOp(JSONObject().put("type", Wire.TYPE_PACKAGE_REMOVE).put("packages", JSONArray(listOf(attr))))
    }

    /** Fetches a package to run once; the answer's run says how to start it, or its blocked plan what it would build. */
    suspend fun run(attr: String, allowBuilds: Boolean): Updates = runOp(JSONObject().put("type", Wire.TYPE_RUN).put("package", attr).put("allowBuilds", allowBuilds))

    /**
     * Starts an agent operation and waits for it to end. An agent that
     * refused it, or went away before it ended, answers with its last state
     * and why in [Updates.error].
     */
    private suspend fun runOp(req: JSONObject): Updates = ops.withLock {
        val control = control?.takeIf { attached }
        try {
            if (control == null) throw IOException("the agent isn't connected")
            val before = upState(control).first().second
            control.call(req)
            // A restarted agent counts its operations from 0 again: a dropped link ends the wait.
            val (up, u) = upState(control).first { (up, u) -> !up || u.op < before.op || (u.op > before.op && !u.busy) }
            if (!up || u.op < before.op) throw IOException("the agent went away")
            u
        } catch (e: IOException) {
            val why = e.message ?: e.toString()
            control?.updates?.value?.copy(error = why, blocked = null, run = null) ?: noState(why)
        }
    }

    private fun noState(why: String) = Updates(emptyList(), "idle", 0, "", "", null, null, 0, why, emptyList(), emptyList())

    /** Whether [control]'s link is up, with the latest update state; throws while the agent isn't connected. */
    private fun upState(control: ControlChannel) = combine(control.link, control.updates.filterNotNull()) { link, u -> (link is ControlChannel.Link.Up) to u }
        .onStart { if (control.link.value !is ControlChannel.Link.Up) throw IOException("the agent isn't connected") }

    /** Only a banner: the sync's failure. */
    private class Contributions(override val banners: StateFlow<List<Banner>>) : FeatureUi {
        override val menuEntries: StateFlow<List<MenuEntry>> = MutableStateFlow(emptyList())
        override val tabEntries: StateFlow<List<TabEntry>> = MutableStateFlow(emptyList())
        override val dialogs: StateFlow<List<FeatureDialog>> = MutableStateFlow(emptyList())
        override val requirements: StateFlow<List<RequirementPrompt>> = MutableStateFlow(emptyList())
    }

    private companion object {
        const val TAG = "ManagedFeature"
    }
}

/** How a managed guest's [checkAndApply] ended. */
sealed interface UpdateOutcome {
    /** It switched, or found nothing newer. */
    data object Done : UpdateOutcome

    /** The confirm said no to compiling on the phone: nothing was applied. */
    data object Declined : UpdateOutcome

    data class Failed(val why: String) : UpdateOutcome

    /** Why it failed, or null. */
    val error: String? get() = (this as? Failed)?.why
}

/**
 * Checks for an update pinned to [pin], this app's release (none for a build
 * that isn't one), then applies it, each an operation [runOp] runs on the
 * agent. A plan that compiles on the phone goes ahead only on [confirm]'s
 * yes; a null [confirm] applies without building, so the agent records what
 * it stopped short of.
 */
internal suspend fun checkAndApply(runOp: suspend (JSONObject) -> Updates, confirm: (suspend (Plan) -> Boolean)?, pin: String? = null): UpdateOutcome {
    fun withPin(req: JSONObject): JSONObject = req.apply { pin?.let { put("pin", it) } }
    var u = runOp(withPin(JSONObject().put("type", Wire.TYPE_UPDATE_CHECK)))
    u.error?.let { return UpdateOutcome.Failed(it) }
    if (u.available == null) return UpdateOutcome.Done
    val plan = u.plan ?: Plan(0, emptyList())
    val builds = plan.builds.isNotEmpty()
    if (builds && confirm != null && !confirm(plan)) return UpdateOutcome.Declined
    u = runOp(withPin(JSONObject().put("type", Wire.TYPE_UPDATE_APPLY).put("allowBuilds", builds && confirm != null)))
    return u.error?.let { UpdateOutcome.Failed(it) } ?: UpdateOutcome.Done
}
