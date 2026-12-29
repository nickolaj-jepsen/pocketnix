package dev.nickolaj.pocketnix.managed

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentException
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.GuestStorage
import dev.nickolaj.pocketnix.agent.Plan
import dev.nickolaj.pocketnix.agent.Updates
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.AppInfo
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestScoped
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobValues
import dev.nickolaj.pocketnix.core.runSuspendCatching
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Where [ManagedFeature] meets the phone; the app implements it, as the disk is its engines'. */
interface ManagedPhone {
    /** Where the guest's disk image goes; a setup refuses while one is there. */
    val disk: File

    /** Where the release's package index is kept. */
    val packageDir: File

    /** Grows the new image [part] to the disk's size, with the storage balloon. */
    fun grow(part: File)

    /** The finished image [part] becomes [disk], whole also after a power cut. [check] runs right before, and throws to stop it. */
    fun putInPlace(part: File, check: () -> Unit)

    /** Keeps the app's process alive while [ManagedFeature.setup] works; what keeps it ends with the setup. */
    fun keepAlive()

    /** What the disk takes of the phone's storage, in bytes. */
    fun diskAllocated(): Long

    /** The phone's free space for a new disk, in whole GB. */
    fun freeGb(): Int
}

/** What the app has the agent do to a guest's system because someone asked for it. */
enum class Work {
    /** [ManagedStore.selections]. */
    CHOICES,
    UPDATE,
    SWITCH,
    PACKAGES
}

/** Why work came to nothing, with what it stopped short of compiling on the phone if it's that. */
data class Failure(val why: String, val blocked: Plan? = null)

private fun Updates.failure(): Failure? = error?.let { Failure(it, blocked) }

private inline fun orFailure(work: () -> Failure?): Failure? = try {
    work()
} catch (e: IOException) {
    Failure(e.message ?: e.toString())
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
    val phone: ManagedPhone,
    /** The app's selections and packages, kept across disks. */
    val store: ManagedStore,
    app: AppInfo,
    knobValues: KnobValues,
    /** Where debug builds take the release's files from instead of GitHub ([Release.url]). */
    releaseUrl: Knob<String>,
    /** Outlives the attaches and the sheets: setups run here, and what a sheet starts. */
    private val scope: CoroutineScope,
    /** Builds its part of the main screen; null for none. */
    uiOf: ((ManagedFeature) -> ManagedUi)? = null
) : Feature,
    GuestScoped {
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

    /** What [store] holds, as of the last change this feature made to it. */
    data class Choices(
        val selections: Selections?,
        /** [ManagedStore.rebuildPending]. */
        val waiting: Boolean,
        val packages: Set<String>
    )

    private val _choices = MutableStateFlow(stored())
    val choices: StateFlow<Choices> = _choices.asStateFlow()

    private val _failures = MutableStateFlow<Map<Work, Failure>>(emptyMap())

    /**
     * Why the last try at each kind of work came to nothing. For [Work.CHOICES] until the guest runs them, which the next
     * connect tries again; for the others until the next try, or until it's [read]. A connect that adds the packages kept
     * from an earlier disk ends the failure of the connect that didn't.
     */
    val failures: StateFlow<Map<Work, Failure>> = _failures.asStateFlow()

    /** Whether [work] may compile [plan] on the phone. */
    class Question(val work: Work, val plan: Plan) {
        internal val said = CompletableDeferred<Boolean>()

        fun answer(yes: Boolean) {
            said.complete(yes)
        }

        /** Nobody can answer any more, so the work fails: a no is only someone's own. */
        internal fun drop() {
            said.completeExceptionally(IOException("the VM went away before you answered"))
        }
    }

    private val _question = MutableStateFlow<Question?>(null)

    /** What work begun with a `start…` waits to be told, whether or not a sheet is there to show it. */
    val question: StateFlow<Question?> = _question.asStateFlow()

    private val _working = MutableStateFlow<Work?>(null)

    /** What the agent's operation under way is for; null for none, and for one nobody here asked for. */
    val working: StateFlow<Work?> = _working.asStateFlow()

    // One operation at a time from here; the agent refuses a second anyway.
    private val ops = Mutex()

    // The last attach's channel, whose config and updates outlive an agent restart; asked only while attached.
    @Volatile private var control: ControlChannel? = null

    @Volatile private var attached = false

    // What the attached guest's flake has for selections; null until it took any, and once it may hold half of some.
    @Volatile private var written: Selections? = null

    // What [addKept] told last, which a later one ends: the failure of someone's own change to the packages isn't its to end.
    @Volatile private var keptWaits: Failure? = null

    // The attach's scope: what's for this guest only ends with it.
    @Volatile private var attachScope: CoroutineScope? = null

    override val ui: ManagedUi? by lazy { uiOf?.invoke(this) }

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        val control = host.control
        this.control = control
        attachScope = scope
        written = null
        attached = true
        scope.launch {
            control.config.map { it?.managedFlake != null }.distinctUntilChanged().collectLatest { managed -> if (managed) trySync(control) }
        }
    }

    // The attach's scope ends its sync; an operation under way ends with the link.
    override fun detach(closeWindows: Boolean) {
        attached = false
        _question.value?.drop()
    }

    override fun guestChanged(guest: GuestRecord) = reread()

    /** [ManagedStore.restore] of [store], for a guest that got the disk back that goes with [choices]. */
    fun restore(choices: JSONObject) {
        store.restore(choices)
        reread()
    }

    /** Another disk's choices are in [store], and what failed was the last one's. */
    private fun reread() {
        _failures.value = emptyMap()
        _choices.value = stored()
    }

    private fun stored() = Choices(store.selections, store.rebuildPending, store.packages)

    private fun keep(change: ManagedStore.() -> Unit) {
        store.change()
        _choices.value = stored()
    }

    private fun tell(work: Work, failure: Failure?) = _failures.update { if (failure == null) it - work else it + (work to failure) }

    /** Someone has seen why [works] failed. */
    fun read(vararg works: Work) = _failures.update { it - works.toSet() }

    /** Whoever begins something has read what came of the last. The choices still wait, unless it's [work] on them. */
    private fun begun(work: Work? = null) = _failures.update { it.filterKeys { k -> k == Work.CHOICES && k != work } }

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

    /** Runs the sync a connect runs again, after a failure of [Work.CHOICES]. */
    fun retrySync() {
        val control = control?.takeIf { attached } ?: return
        attachScope?.launch { trySync(control) }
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
                keep {
                    this.selections = selections
                    rebuildPending = true
                }
                _setup.value = Setup.Idle
                onReady()
            } catch (e: CancellationException) {
                throw e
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
        Release.verify(release.url(name + Wire.RELEASE_SUM_SUFFIX), gz)
        // Not the part `pocketnix provision` writes to, which may be there too.
        val part = File(disk.path + ".setup.part")
        Release.unpack(gz, part) { done, total -> _setup.value = Setup.Working(done, total, true) }
        phone.grow(part)
        phone.putInPlace(part) {
            // The download takes minutes, and this would replace a disk that came meanwhile.
            if (disk.exists()) {
                part.delete()
                gz.delete()
                throw IOException("a disk image came while this one was set up")
            }
        }
        gz.delete()
    }

    /**
     * Brings a guest that just connected in line with [store]: a disk that
     * didn't have these selections, or whose rebuild to them didn't finish,
     * rebuilds (without building on the phone: the agent's blocked plan asks
     * for that), then gets the packages it lacks, which wait for the rebuild
     * if that stopped.
     */
    private suspend fun sync(control: ControlChannel) {
        val sel = store.selections ?: return tell(Work.CHOICES, null)
        val answer = try {
            writeSelections(control, sel)
        } catch (e: AgentException) {
            if (store.selections == sel) {
                keep { rebuildPending = true }
                tell(Work.CHOICES, Failure(e.message ?: e.toString()))
            }
            throw e
        }
        // Others applied meanwhile are their own rebuild's, which writes them after these.
        if (store.selections != sel) return
        if (answer.optBoolean("changed") || store.rebuildPending) {
            keep { rebuildPending = true }
            // An agent that just booted may be pruning: wait rather than fail as busy.
            control.updates.filterNotNull().first { !it.busy }
            if (store.selections != sel) return
            val failure = rebuild(sel, null)
            tell(Work.CHOICES, failure)
            if (failure != null) Log.w(TAG, "rebuild to the app's selections: ${failure.why}")
        } else {
            tell(Work.CHOICES, null)
            addKept(control)
        }
    }

    /** Adds the packages of [store] that the guest lacks, as those kept from an earlier disk. */
    private suspend fun addKept(control: ControlChannel) {
        val have = control.updates.filterNotNull().first().packages.toSet()
        val missing = store.packages - have
        if (missing.isNotEmpty()) {
            val u = runOp(Work.PACKAGES, JSONObject().put("type", Wire.TYPE_PACKAGE_ADD).put("packages", JSONArray(missing.sorted())))
            if (u.blocked != null) {
                keptWaits = u.failure()
                tell(Work.PACKAGES, keptWaits)
            }
            if (u.error != null) return
        }
        _failures.update { if (it[Work.PACKAGES] == keptWaits) it - Work.PACKAGES else it }
    }

    private suspend fun writeSelections(control: ControlChannel, sel: Selections): JSONObject {
        written = null
        return control.call(JSONObject().put("type", Wire.TYPE_SELECTIONS).put("selections", sel.toJson())).also { written = sel }
    }

    private fun control(): ControlChannel = control?.takeIf { attached } ?: throw IOException("the agent isn't connected")

    /**
     * Writes [sel] and rebuilds the guest from it, pinned to this app's
     * release: checks, then asks [confirm] about anything it would compile on
     * the phone, then switches. Returns why it failed, or null (also when
     * [confirm] said no, which leaves the selections pending).
     */
    suspend fun rebuild(sel: Selections, confirm: (suspend (Plan) -> Boolean)?): Failure? {
        keep {
            if (sel != selections) rebuildPending = true
            selections = sel
        }
        return orFailure {
            if (writeSelections(control(), sel).optBoolean("changed")) keep { rebuildPending = true }
            updateFor(Work.CHOICES, confirm)
        }
    }

    /**
     * Checks for and applies an update, as [rebuild] does without new
     * selections (see [checkAndApply]). Returns why it failed, or null (also
     * when [confirm] said no). One that's done applied [store]'s selections
     * too, if the guest took them.
     */
    suspend fun update(confirm: (suspend (Plan) -> Boolean)?): Failure? = updateFor(Work.UPDATE, confirm)

    private suspend fun updateFor(work: Work, confirm: (suspend (Plan) -> Boolean)?): Failure? {
        // Not what's written by the end, which it may not have applied.
        val applies = written
        val outcome = checkAndApply({ runOp(work, it) }, confirm, release.pin)
        if (outcome == UpdateOutcome.Done && control?.updates?.value?.blocked == null && applies == store.selections) {
            keep { rebuildPending = false }
            tell(Work.CHOICES, null)
            control?.let { addKept(it) }
        }
        return outcome.failure
    }

    /** Has [work]'s compiling wait for an answer to [question]; throws once the guest is gone. An older question still open gets a no. */
    private suspend fun ask(work: Work, plan: Plan): Boolean {
        val asked = Question(work, plan)
        _question.getAndUpdate { asked }?.answer(false)
        return try {
            asked.said.await()
        } finally {
            _question.compareAndSet(asked, null)
        }
    }

    // What the sheets begin: it goes on when its sheet is closed, asks in [question] and tells in [failures].

    private fun start(work: Work, job: suspend () -> Failure?) {
        scope.launch {
            begun(work)
            tell(work, orFailure { job() })
        }
    }

    /** [rebuild], begun. */
    fun startRebuild(sel: Selections) = start(Work.CHOICES) { rebuild(sel) { ask(Work.CHOICES, it) } }

    /** [update], begun; for a guest with its owner's own flake, what its agent makes of that. */
    fun startUpdate() = start(Work.UPDATE) {
        if (control?.config?.value?.managedFlake != null) update { ask(Work.UPDATE, it) } else runOp(Work.UPDATE, JSONObject().put("type", Wire.TYPE_UPDATE_APPLY)).failure()
    }

    /** Begins to make [generation] of the system the current one. */
    fun startSwitch(generation: Int) = start(Work.SWITCH) { runOp(Work.SWITCH, JSONObject().put("type", Wire.TYPE_SWITCH_GENERATION).put("generation", generation)).failure() }

    /** [addPackage], begun, asking about what it would build. */
    fun startAdd(attr: String) = start(Work.PACKAGES) {
        val u = addPackage(attr, false)
        val plan = u.blocked
        when {
            plan == null -> u.failure()
            ask(Work.PACKAGES, plan) -> addPackage(attr, true).failure()
            else -> null
        }
    }

    /** [removePackage], begun. */
    fun startRemove(attr: String) = start(Work.PACKAGES) { removePackage(attr).failure() }

    /**
     * Sends an update request of [type] ([pin] for a check); its progress
     * arrives in [ControlChannel.updates]. Returns why the agent refused, or
     * null.
     */
    suspend fun updateRequest(type: String, pin: String? = null): String? {
        begun()
        val req = JSONObject().put("type", type)
        if (pin != null) req.put("pin", pin)
        return runSuspendCatching { control().call(req) }.exceptionOrNull()?.message
    }

    /** The guest's root filesystem's use, or null while the agent can't say. */
    suspend fun storage(): GuestStorage? = runSuspendCatching { GuestStorage.parse(control().call(JSONObject().put("type", Wire.TYPE_STORAGE))) }.getOrNull()

    /** Installs a package into the user's profile and keeps it, also when who asked is gone by then. The answer's blocked plan says what it would build. */
    suspend fun addPackage(attr: String, allowBuilds: Boolean): Updates = scope.async {
        val u = runOp(Work.PACKAGES, JSONObject().put("type", Wire.TYPE_PACKAGE_ADD).put("packages", JSONArray(listOf(attr))).put("allowBuilds", allowBuilds))
        if (attr in u.packages) keep { packages = packages + attr }
        u
    }.await()

    /** Removes a package from the user's profile. It's off [ManagedStore.packages] meanwhile, or a connect would add it back, and on it again if that failed. */
    suspend fun removePackage(attr: String): Updates {
        val kept = store.packages
        keep { packages = kept - attr }
        val u = runOp(Work.PACKAGES, JSONObject().put("type", Wire.TYPE_PACKAGE_REMOVE).put("packages", JSONArray(listOf(attr))))
        if (u.error != null && attr in kept) keep { packages = packages + attr }
        return u
    }

    /** Fetches a package to run once; the answer's run says how to start it, or its blocked plan what it would build. */
    suspend fun run(attr: String, allowBuilds: Boolean): Updates = runOp(Work.PACKAGES, JSONObject().put("type", Wire.TYPE_RUN).put("package", attr).put("allowBuilds", allowBuilds))

    /**
     * Starts an agent operation for [work] and waits for it to end. An agent
     * that refused it, or went away before it ended, answers with its last
     * state and why in [Updates.error].
     */
    private suspend fun runOp(work: Work, req: JSONObject): Updates = ops.withLock {
        val control = control?.takeIf { attached }
        _working.value = work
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
        } finally {
            _working.value = null
        }
    }

    private fun noState(why: String) = Updates(emptyList(), "idle", 0, "", "", null, null, 0, why, emptyList(), emptyList())

    /** Whether [control]'s link is up, with the latest update state; throws while the agent isn't connected. */
    private fun upState(control: ControlChannel) = combine(control.link, control.updates.filterNotNull()) { link, u -> (link is ControlChannel.Link.Up) to u }
        .onStart { if (control.link.value !is ControlChannel.Link.Up) throw IOException("the agent isn't connected") }

    private companion object {
        const val TAG = "ManagedFeature"
    }
}

/** How a managed guest's [checkAndApply] ended. */
sealed interface UpdateOutcome {
    /** Why it failed, or null. */
    val failure: Failure? get() = null

    /** It switched, or found nothing newer. */
    data object Done : UpdateOutcome

    /** The confirm said no to compiling on the phone: nothing was applied. */
    data object Declined : UpdateOutcome

    data class Failed(override val failure: Failure) : UpdateOutcome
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
    u.failure()?.let { return UpdateOutcome.Failed(it) }
    if (u.available == null) return UpdateOutcome.Done
    val plan = u.plan ?: Plan(0, emptyList())
    val builds = plan.builds.isNotEmpty()
    if (builds && confirm != null && !confirm(plan)) return UpdateOutcome.Declined
    u = runOp(withPin(JSONObject().put("type", Wire.TYPE_UPDATE_APPLY).put("allowBuilds", builds && confirm != null)))
    return u.failure()?.let { UpdateOutcome.Failed(it) } ?: UpdateOutcome.Done
}
