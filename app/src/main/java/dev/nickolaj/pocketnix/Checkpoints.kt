package dev.nickolaj.pocketnix

import android.util.Log
import dev.nickolaj.pocketnix.engine.disk.Checkpoint
import dev.nickolaj.pocketnix.host.StorageBalloon
import dev.nickolaj.pocketnix.managed.CONFIGURE
import dev.nickolaj.pocketnix.managed.ManagedFeature
import dev.nickolaj.pocketnix.managed.ManagedStore
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * The local guest's checkpoint: making one, and later keeping what changed since or going back, one at a time, with the VM
 * down for what needs that ([ActiveGuest.holdDisk]). Made before anything can start the VM, as it finishes what a dead
 * process left ([settle]).
 *
 * Every member but [room] runs on [scope]'s dispatcher, the main thread in the app. None throws what goes wrong with the
 * files: it's in [state].
 */
class Checkpoints(
    private val active: ActiveGuest,
    private val files: Checkpoint,
    /** The local guest's, whichever is active. */
    private val managed: ManagedFeature,
    private val scope: CoroutineScope,
    /** Why the disk mustn't be copied or replaced now, or null. */
    private val blocked: () -> String?,
    /** Why a VM that was to go down for a [discard] may not have, or null. */
    private val stillUp: () -> String?,
    /** An operation ended, so there may be another disk. */
    private val changed: () -> Unit
) {
    data class State(
        val taken: Checkpoint.Taken? = null,
        /** What's under way, or null. */
        val work: Work? = null,
        /** Why the last operation didn't do all it should, until [dismissFailure]. */
        val failure: String? = null
    )

    sealed interface Work {
        /** The VM is shutting down for the copy. */
        data object Stopping : Work

        data class Copying(val percent: Int) : Work

        data object Discarding : Work

        data object Deleting : Work
    }

    /** The free space a checkpoint needs and the phone has, in bytes. */
    data class Room(val needed: Long, val free: Long) {
        val enough: Boolean get() = free >= needed
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Held by whatever changes the files. */
    private val lock = Mutex()

    @Volatile private var cancelled = false

    /** No discard is left half done by this process or the last: the disk and the guest's choices go together. */
    private var settled = false

    init {
        settle()
        _state.update { it.copy(taken = taken()) }
    }

    /**
     * Finishes a discard that was cut short or couldn't put the guest's choices back, trying again at each call until it has.
     * False when it can't, with why in [state]: the VM mustn't boot then, as the guest would be rebuilt to the newer choices.
     */
    fun settle(): Boolean {
        if (settled) return true
        // What the last try said is over, one way or the other.
        dismissFailure()
        try {
            files.reconcile(::restore)
        } catch (e: Exception) {
            Log.w(TAG, "finishing the last discard", e)
            fail(unsettled(e))
            return false
        }
        settled = true
        scope.launch(Dispatchers.IO) {
            try {
                lock.withLock { files.sweepPart() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "the part of a copy stays", e)
            }
        }
        return true
    }

    /**
     * Puts the choices of a checkpoint back. An [IOException] may pass, so it comes out and [settle] tries again. Choices that
     * can't be read never can be: the app then forgets its own, which leaves the guest as its disk has it, rather than keep a
     * good disk from booting.
     */
    private fun restore(choices: JSONObject) {
        try {
            managed.restore(choices)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "unreadable choices in the checkpoint", e)
            managed.restore(NO_CHOICES)
            fail("The disk is back as it was at the checkpoint, but the app couldn't read the services and packages it kept with it. The VM runs as it did then. When you next change one under $CONFIGURE, choose them all again.")
        }
    }

    /** Copies the disk, with the VM down for it. */
    fun take() = operate(Work.Stopping) {
        // Before the VM goes down for nothing.
        if (!room().enough) throw IOException(NO_ROOM)
        cancelled = false
        active.holdDisk(claim = true) {
            working(Work.Copying(0))
            withContext(Dispatchers.IO) {
                // With the VM down: a rebuild that still ran could change them.
                files.take(managed.store.snapshot(), StorageBalloon.RESERVE, { cancelled }) { done, total ->
                    working(Work.Copying(if (total <= 0) 0 else (done * 100 / total).toInt()))
                }
            }
            true
        }
    }

    /** Ends a copy, and nothing else. */
    fun cancel() {
        if (_state.value.work is Work.Copying) cancelled = true
    }

    /** Deletes the checkpoint, the VM running on. */
    fun keep() = operate(Work.Deleting) { withContext(Dispatchers.IO) { files.keep() } }

    /** Goes back to the checkpoint, with the VM down for it. */
    fun discard() = operate(Work.Discarding) {
        active.holdDisk(claim = false) {
            stillUp()?.let { throw IOException(it) }
            withContext(Dispatchers.IO) {
                try {
                    files.discard(::restore)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // With a checkpoint still there, nothing happened.
                    if (taken() != null) throw e
                    Log.w(TAG, "a discard is unfinished", e)
                    settled = false
                    fail(unsettled(e))
                    false
                }
            }
        }
    }

    /** Whether the app's own choices of services and packages are among what [discard] takes back. */
    fun hasChoices(): Boolean = managed.store.selections != null

    fun dismissFailure() = _state.update { it.copy(failure = null) }

    suspend fun room(): Room = withContext(Dispatchers.IO) { Room(files.needed(StorageBalloon.RESERVE), files.free()) }

    /** Debug builds, over adb: the dump's line. */
    internal fun line(): String = state.value.let { s ->
        val work = when (val w = s.work) {
            null -> "none"
            is Work.Copying -> "copying:${w.percent}"
            else -> w.toString().lowercase()
        }
        "checkpoint taken=${s.taken?.at} allocated=${s.taken?.allocated} work=$work settled=$settled failure=${s.failure}"
    }

    /** Runs [op] as the one operation under way, shown as [work] from before it begins; a second one is ignored. */
    private fun operate(work: Work, op: suspend () -> Unit) {
        if (_state.value.work != null) return
        if (work != Work.Deleting) blocked()?.let { return fail(it) }
        _state.update { it.copy(work = work, failure = null) }
        scope.launch {
            try {
                // All of them need it, and no start may run it beside one.
                lock.withLock { if (settle()) op() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "$work", e)
                fail(e.message ?: e.toString())
            } finally {
                _state.update { it.copy(taken = taken(), work = null) }
                changed()
            }
        }
    }

    private fun working(work: Work) = _state.update { it.copy(work = work) }

    private fun fail(why: String) = _state.update { it.copy(failure = why) }

    private fun taken(): Checkpoint.Taken? = try {
        files.taken()
    } catch (e: Exception) {
        Log.w(TAG, "looking for a checkpoint", e)
        null
    }

    private fun unsettled(e: Exception) = "Going back to the checkpoint isn't finished: the app couldn't put back the services and packages chosen then. The VM stays off until it has; start it to try again. (${e.message ?: e})"

    private companion object {
        const val TAG = "Checkpoints"
        const val NO_ROOM = "The phone has too little free space for a checkpoint."

        /** [ManagedStore.snapshot] of a guest the app was never asked to set up. */
        val NO_CHOICES: JSONObject get() = JSONObject().put("selections", JSONObject.NULL).put("rebuildPending", false).put("packages", JSONArray())
    }
}

/** [work] in the notification's words, which stay the same while a copy gets on. */
internal fun workText(work: Checkpoints.Work): String = when (work) {
    Checkpoints.Work.Stopping -> "Shutting down to make a checkpoint…"
    is Checkpoints.Work.Copying -> "Making a checkpoint…"
    Checkpoints.Work.Discarding -> "Going back to the checkpoint…"
    Checkpoints.Work.Deleting -> "Deleting the checkpoint…"
}
