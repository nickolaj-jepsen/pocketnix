package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.engine.disk.DiskImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Whether a guest can start, and what's in the way when it can't. */
sealed interface Verdict {
    /** What's missing, in the engine's order: a start waits for all of it. */
    val unmet: List<Requirement>

    /** It can start, or is up already. */
    data object Ready : Verdict {
        override val unmet: List<Requirement> get() = emptyList()
    }

    /** The phone's own guest, once the user has done what's left of [steps], which holds the met ones too. */
    data class NeedsSetup(val steps: List<Requirement>) : Verdict {
        override val unmet: List<Requirement> get() = steps.filter { !it.satisfied }

        /** The disk, for the form that makes one. */
        val disk: Requirement? get() = unmet.firstOrNull { it.id == DiskImage.REQUIREMENT }

        /** The rest of [unmet], each with its own fix. */
        val grants: List<Requirement> get() = unmet.filter { it.id != DiskImage.REQUIREMENT }
    }

    /** The phone's own guest on a phone that can't run it: no grant or disk would help, so a machine is all there is to offer (D7). */
    data class CantRunHere(override val unmet: List<Requirement>) : Verdict

    /** A remote this build has no way to reach. */
    data class Unreachable(override val unmet: List<Requirement>) : Verdict
}

/** [dev.nickolaj.pocketnix.core.GuestStatus.unset], by the verdict on the phone's own guest. */
internal val Verdict.unset: Boolean get() = this is Verdict.CantRunHere || unmet.any { it.id == DiskImage.REQUIREMENT }

/**
 * The verdict on the phone's own guest ([local]) or a remote, whose engine is [up] and [runnable] on this phone.
 * [requirements], which can be slow to read, isn't asked of a guest that's up: that one is left alone whatever it says.
 */
internal fun verdictOn(local: Boolean, up: Boolean, runnable: Boolean, requirements: () -> List<Requirement>): Verdict {
    if (up) return Verdict.Ready
    val all = requirements()
    return when {
        all.all { it.satisfied } -> Verdict.Ready
        !local -> Verdict.Unreachable(all.filter { !it.satisfied })
        !runnable -> Verdict.CantRunHere(all.filter { !it.satisfied })
        else -> Verdict.NeedsSetup(all)
    }
}

/**
 * Whether the app's guests can start, the one answer every way of starting one goes by. It asks the engine, on the main
 * thread, when [changes] emits or someone calls; grants and a pushed disk change nothing it could follow, so a screen
 * [check]s as it resumes.
 */
class Readiness(
    private val app: Context,
    private val active: ActiveGuest,
    /** Ids of the engines this phone can run. */
    private val runnable: () -> Set<String>,
    scope: CoroutineScope,
    /** What changes an answer beside the active engine and its state. */
    changes: Flow<*>
) {
    private val _local = MutableStateFlow(readLocal())

    /** On the phone's own guest, whichever is active, as of the last [check]. */
    val local: StateFlow<Verdict> = _local.asStateFlow()

    private val _verdict = MutableStateFlow(read())

    /** On the active guest, as of the last [check]. */
    val verdict: StateFlow<Verdict> = _verdict.asStateFlow()

    init {
        scope.launch { combine(active.engine, active.state, active.localState, changes) { _, _, _, _ -> }.collect { check() } }
    }

    /** The verdict on the active guest, read now, as [local] is. */
    fun check(): Verdict {
        checkLocal()
        return read().also { _verdict.value = it }
    }

    /** The verdict on the phone's own guest, read now, whichever guest is active. */
    fun checkLocal(): Verdict = readLocal().also { _local.value = it }

    private fun readLocal(): Verdict = active.local.let { e -> verdictOn(true, e.state.value.up(), e.id in runnable()) { e.requirements(app) } }

    // The local guest's engine is the one a start would run, which a changed record makes another than the active one.
    private fun read(): Verdict = if (active.guest.value is GuestRecord.Local) {
        _local.value
    } else {
        active.engine.value.let { e -> verdictOn(false, e.state.value.up(), runnable = false) { e.requirements(app) } }
    }
}
