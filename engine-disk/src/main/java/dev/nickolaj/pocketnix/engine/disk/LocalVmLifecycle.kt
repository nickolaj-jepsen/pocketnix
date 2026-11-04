package dev.nickolaj.pocketnix.engine.disk

import android.util.Log
import dev.nickolaj.pocketnix.agent.AgentDialer
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.VmEngine
import dev.nickolaj.pocketnix.engine.VmSettings
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What a boot's end means, which only the engine that ran it can say. */
sealed interface BootOutcome {
    data object Stopped : BootOutcome

    data class Failed(val message: String) : BootOutcome

    /**
     * Boots again, as [line] tells the console log; a [guestReboot] counts in `guestReboots`, while one for a fallback
     * doesn't. Settings are read afresh.
     */
    data class BootAgain(val line: String, val guestReboot: Boolean) : BootOutcome
}

/** One boot of a VM on the phone, from the moment it runs. [stop], [kill], [stillAlive] and [release] may block; the rest mustn't. */
interface LocalBoot {
    val dialer: AgentDialer

    /** What this boot got; read after it ends too. */
    val launched: Launched

    /** Asks the VM to end. Its end comes through [LaunchContext.exited]. */
    fun stop()

    /** A stop's second stage, after [LifecycleTimings.killAfterMs] with no end. */
    fun kill() {}

    /** What this boot's end means: [stopRequested] says whether anyone asked for it. */
    fun outcome(stopRequested: Boolean): BootOutcome

    /** The agent answered a dial on this boot. */
    fun agentAnswered() {}

    /** Whether a VM from this boot is still there, after a stop that had no answer in time. */
    fun stillAlive(): Boolean = false

    /** Lets go of what the boot held, whichever way it ended. Bounded by the lifecycle. */
    fun release()
}

/** What a [LocalLauncher] sees of the lifecycle during one launch and the boot it makes. */
class LaunchContext internal constructor(private val stop: () -> Boolean, private val end: () -> Unit, private val say: (String) -> Unit) {
    /** Whether a stop has been asked for: a launch checks this between steps, and throws or returns. */
    val stopRequested: Boolean get() = stop()

    /** The VM has ended. Safe from any thread at any time, also before the launch returns; later calls change nothing. */
    fun exited() = end()

    /** Writes a line on the console for the user. A tab that's behind can't hold this up. */
    fun note(line: String) = say(line)
}

/** Boots a guest: on a thread of its own, as it may block for long. */
fun interface LocalLauncher {
    /**
     * Starts a VM on [settings], with its console on [console], and returns it running.
     *
     * @throws Exception when it can't, with nothing left running. Its message is what the user sees.
     */
    fun launch(settings: VmSettings, console: ConsoleLog, context: LaunchContext): LocalBoot
}

/** The lifecycle's bounds, in milliseconds. */
data class LifecycleTimings(
    /** How long a launch may take before it's given up on, as a platform call can hang. */
    val launchMs: Long = 120_000,
    /** How long a stop waits before [LocalBoot.kill]. */
    val killAfterMs: Long = 5_000,
    /** How long a stop waits for the VM's end before reporting Stopped anyway. */
    val stopGiveUpMs: Long = 10_000,
    /** How long a boot's release may take before the state moves on without it. */
    val releaseMs: Long = 5_000,
    /** Reboots in a row that look like a boot dying, by [silentBootMs] and [earlyDeathMs], before it's called a boot loop. */
    val maxSilentReboots: Int = 5,
    /** A boot in which dials went unanswered for longer than this isn't dying early, whatever became of it. An agent's late by then. */
    val silentBootMs: Long = VmEngine.AGENT_LATE_MS,
    /**
     * A boot nobody dialled (a VM behind a remote guest) can't be said to have failed to answer, so it only counts when it
     * ended sooner than any agent could have come up.
     */
    val earlyDeathMs: Long = 30_000,
    /** How long the lifecycle waits for a line of its own to reach the console, before it goes on without. */
    val noteWaitMs: Long = 100,
    /** Milliseconds, from any fixed point. */
    val now: () -> Long = { System.nanoTime() / 1_000_000 }
)

/**
 * The lifecycle the engines that boot a local disk share: what makes `VmEngine`'s contract true, whatever a launcher or a
 * platform does.
 *
 * - One attempt at a time, each a [LaunchContext] of its own, so what an earlier one says after it's over changes nothing.
 * - Platform calls run off the caller's thread and off any callback's, and never under the lock, so a hung one holds up
 *   neither a stop nor the state.
 * - A launch or a stop that gets no answer ends in a state within a bound. A VM that may still be there is remembered, and
 *   a later start says so rather than racing it.
 * - Whatever is thrown ends in a state: an app crash would power the VM off.
 *
 * A reader who sees Running sees this boot's [dialer] and [launched].
 */
class LocalVmLifecycle(private val tag: String, private val launcher: LocalLauncher, private val timings: LifecycleTimings = LifecycleTimings()) {
    private val lock = Any()
    private val notes = ConsoleNotes(tag, timings.noteWaitMs)

    private val _state = MutableStateFlow<VmState>(VmState.Stopped)
    val state: StateFlow<VmState> = _state.asStateFlow()

    @Volatile var dialer: AgentDialer? = null
        private set

    /** The last launch's. */
    val launched: Launched? get() = lastBoot?.launched

    @Volatile private var lastBoot: LocalBoot? = null

    @Volatile var guestReboots = 0
        private set

    /** The attempt in progress, from a start until its end is published. */
    private var current: Attempt? = null

    /** A VM a stop never heard the end of. */
    private var unconfirmed: LocalBoot? = null

    /** A launch still inside a platform call after it was given up on; no other can get past that call while it's there. */
    private var stuckLaunch: Thread? = null
    private var silentReboots = 0

    private enum class Phase { LAUNCHING, UP, ENDING }

    private inner class Attempt(val settings: () -> VmSettings, val console: ConsoleLog) {
        var phase = Phase.LAUNCHING
        var boot: LocalBoot? = null
        var stopRequested = false
        var exited = false
        var answered = false
        var dialTried = false
        var upSince = timings.now()
        var thread: Thread? = null
        val deadlines = ArrayList<Deadline>()
    }

    /**
     * Boots the guest, with no effect while one is up or on its way. [state] has left Stopped by the time this returns.
     */
    fun start(settings: () -> VmSettings, console: ConsoleLog) {
        synchronized(lock) {
            if (current != null) return
            if (stuckLaunch?.isAlive == true) {
                _state.value = VmState.Failed("Android's VM service hasn't answered the last start. Restart the app to reach it again.")
                return
            }
            stuckLaunch = null
            silentReboots = 0
            launch(Attempt(settings, console))
        }
    }

    // Under the lock.
    private fun launch(attempt: Attempt) {
        current = attempt
        dialer = null
        _state.value = VmState.Starting
        try {
            val thread = worker("launch") { runLaunch(attempt) }
            attempt.thread = thread
            attempt.deadlines += after(timings.launchMs, "launch deadline") { launchTimedOut(attempt) }
            thread.start()
        } catch (e: Throwable) {
            // No thread to be had. This runs on a caller's thread, and on the main thread a throw costs the VM.
            Log.e(tag, "no thread for a launch", e)
            publishEndLocked(VmState.Failed("The phone couldn't start a thread: ${describe(e)}"))
        }
    }

    private fun runLaunch(attempt: Attempt) {
        val context = LaunchContext(
            stop = { synchronized(lock) { attempt.stopRequested } },
            end = { exited(attempt) },
            say = { notes.say(attempt.console, it) }
        )
        val boot = try {
            confirmNothingLeftRunning()
            launcher.launch(attempt.settings(), attempt.console, context)
        } catch (e: Throwable) {
            launchFailed(attempt, e)
            return
        }
        launched(attempt, boot)
    }

    private fun confirmNothingLeftRunning() {
        val left = synchronized(lock) { unconfirmed } ?: return
        if (left.stillAlive()) throw IOException("The last VM is still shutting down. Try again shortly, or restart the app if this keeps happening.")
        synchronized(lock) { if (unconfirmed === left) unconfirmed = null }
    }

    private fun launchFailed(attempt: Attempt, e: Throwable) {
        val state = synchronized(lock) {
            if (current !== attempt) return
            cancelDeadlines(attempt)
            attempt.phase = Phase.ENDING
            if (attempt.stopRequested) VmState.Stopped else VmState.Failed(describe(e))
        }
        Log.w(tag, "a launch ended: $e")
        publishEnd(attempt, state)
    }

    private fun launched(attempt: Attempt, boot: LocalBoot) {
        var stop = false
        var handleExit = false
        val givenUpOn = synchronized(lock) {
            if (current !== attempt) {
                true
            } else {
                cancelDeadlines(attempt)
                lastBoot = boot
                attempt.boot = boot
                attempt.upSince = timings.now()
                // From here its end goes the usual way, whether or not a stop is what brings that.
                attempt.phase = Phase.UP
                when {
                    attempt.exited -> handleExit = true

                    attempt.stopRequested -> stop = true

                    else -> {
                        dialer = answerMarking(attempt, boot)
                        _state.value = VmState.Running
                    }
                }
                false
            }
        }
        if (givenUpOn) {
            // Nobody's waiting for this one, and it mustn't stay. On this thread, so that a next start waits for it (`stuckLaunch`).
            abandon(boot)
        } else if (handleExit) {
            handleEnd(attempt)
        } else if (stop) {
            beginStop(attempt, boot)
        }
    }

    private fun answerMarking(attempt: Attempt, boot: LocalBoot) = AgentDialer {
        synchronized(lock) { attempt.dialTried = true }
        val stream = try {
            boot.dialer.dial()
        } catch (e: IOException) {
            throw e
        } catch (e: Throwable) {
            // A guest not listening yet is ordinary, and the app retries: this mustn't end the process.
            throw IOException("dial: $e", e)
        }
        synchronized(lock) {
            attempt.answered = true
            silentReboots = 0
        }
        boot.agentAnswered()
        stream
    }

    private fun launchTimedOut(attempt: Attempt) {
        val message = synchronized(lock) {
            if (current !== attempt || attempt.phase != Phase.LAUNCHING) return
            attempt.phase = Phase.ENDING
            stuckLaunch = attempt.thread
            if (attempt.stopRequested) null else "Android's VM service didn't answer in ${timings.launchMs / 1000} s. Restart the app to reach it again."
        }
        Log.w(tag, "a launch got no answer in time")
        // Its boot, if it ever comes, is gone by then too, and this is what the launch can't get to.
        attempt.console.input = null
        publishEnd(attempt, if (message == null) VmState.Stopped else VmState.Failed(message))
    }

    /** Stops the VM at once: [state] reaches Stopped within [LifecycleTimings.stopGiveUpMs], whether or not it's heard the VM end. */
    fun forceStop() {
        var boot: LocalBoot? = null
        var attempt: Attempt? = null
        synchronized(lock) {
            attempt = current
            val a = attempt
            if (a == null) {
                if (_state.value != VmState.Stopped) _state.value = VmState.Stopped
                return
            }
            if (a.stopRequested) return
            a.stopRequested = true
            when (a.phase) {
                Phase.UP -> boot = a.boot
                Phase.ENDING -> Unit
                Phase.LAUNCHING -> a.deadlines += after(timings.stopGiveUpMs, "stop deadline") { stopGaveUp(a) }
            }
        }
        boot?.let { beginStop(attempt!!, it) }
    }

    private fun beginStop(attempt: Attempt, boot: LocalBoot) {
        synchronized(lock) {
            attempt.deadlines += after(timings.killAfterMs, "stop kill") { worker("kill") { guarded("kill") { boot.kill() } }.start() }
            attempt.deadlines += after(timings.stopGiveUpMs, "stop deadline") { stopGaveUp(attempt) }
        }
        worker("stop") { guarded("stop") { boot.stop() } }.start()
    }

    private fun stopGaveUp(attempt: Attempt) {
        val boot = synchronized(lock) {
            if (current !== attempt || attempt.phase == Phase.ENDING) return
            if (attempt.phase == Phase.LAUNCHING) stuckLaunch = attempt.thread
            attempt.phase = Phase.ENDING
            attempt.boot?.also { unconfirmed = it }
        }
        Log.w(tag, "a stop had no answer in time; reporting the VM stopped, as far as anyone can tell")
        if (boot == null) attempt.console.input = null
        notes.say(attempt.console, "\r\n[The VM didn't confirm it stopped.]\r\n")
        publishEnd(attempt, VmState.Stopped, boot)
    }

    private fun exited(attempt: Attempt) {
        val proceed = synchronized(lock) {
            if (attempt.exited) return
            attempt.exited = true
            // An end after a stop gave up: what that stop couldn't confirm is confirmed now.
            attempt.boot?.let { if (unconfirmed === it) unconfirmed = null }
            current === attempt && attempt.phase == Phase.UP
        }
        if (proceed) handleEnd(attempt)
    }

    /** Off any callback's thread, as it may take a platform call or wait for what the boot held. */
    private fun handleEnd(attempt: Attempt) {
        worker("end") {
            val outcome: BootOutcome
            val boot: LocalBoot
            synchronized(lock) {
                if (current !== attempt || attempt.phase == Phase.ENDING) return@worker
                attempt.phase = Phase.ENDING
                cancelDeadlines(attempt)
                boot = attempt.boot ?: return@worker
                outcome = runCatching { boot.outcome(attempt.stopRequested) }.getOrElse { BootOutcome.Failed(describe(it)) }
                // Booting again starts now, for all that what the last boot held takes a moment to go.
                if (outcome is BootOutcome.BootAgain) {
                    dialer = null
                    _state.value = VmState.Starting
                }
            }
            when (outcome) {
                BootOutcome.Stopped -> publishEnd(attempt, VmState.Stopped, boot)

                is BootOutcome.Failed -> publishEnd(attempt, VmState.Failed(outcome.message), boot)

                is BootOutcome.BootAgain -> {
                    release(boot)
                    bootAgain(attempt, outcome)
                }
            }
        }.start()
    }

    private fun bootAgain(attempt: Attempt, outcome: BootOutcome.BootAgain) {
        val loop = synchronized(lock) {
            if (current !== attempt) return
            if (attempt.stopRequested) {
                publishEndLocked(VmState.Stopped)
                return
            }
            if (outcome.guestReboot) {
                guestReboots++
                if (lookedLikeADyingBoot(attempt)) silentReboots++ else silentReboots = 0
                silentReboots > timings.maxSilentReboots
            } else {
                false
            }
        }
        if (loop) {
            // One per host core can do this on some phones: a guest dying in early boot looks like a reboot.
            publishEnd(attempt, VmState.Failed("The guest keeps rebooting before its agent answers (${timings.maxSilentReboots} times in a row). Try one CPU in Settings, or the boot menu for an older generation."), null)
            return
        }
        notes.say(attempt.console, outcome.line)
        synchronized(lock) {
            if (current !== attempt) return
            // A stop may have come while that was written.
            if (attempt.stopRequested) publishEndLocked(VmState.Stopped) else launch(Attempt(attempt.settings, attempt.console))
        }
    }

    // Under the lock. A guest that answered, or ran on past when an agent would be late, is really rebooting.
    private fun lookedLikeADyingBoot(attempt: Attempt): Boolean {
        if (attempt.answered) return false
        val lived = timings.now() - attempt.upSince
        return lived < if (attempt.dialTried) timings.silentBootMs else timings.earlyDeathMs
    }

    private fun publishEnd(attempt: Attempt, state: VmState, boot: LocalBoot? = null) {
        boot?.let(::release)
        synchronized(lock) {
            if (current === attempt) publishEndLocked(state)
        }
    }

    private fun publishEndLocked(state: VmState) {
        current?.let(::cancelDeadlines)
        current = null
        dialer = null
        _state.value = state
    }

    private fun release(boot: LocalBoot) {
        val done = worker("release") { guarded("release") { boot.release() } }
        done.start()
        // A join that times out only means the state moves on: what's held goes when the call returns.
        runCatching { done.join(timings.releaseMs) }
    }

    private fun abandon(boot: LocalBoot) {
        guarded("stop") { boot.stop() }
        guarded("release") { boot.release() }
    }

    private fun cancelDeadlines(attempt: Attempt) {
        attempt.deadlines.forEach { it.cancel() }
        attempt.deadlines.clear()
    }

    private fun describe(e: Throwable): String = e.message ?: e.toString()

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.w(tag, "$what: $e")
        }
    }

    private fun worker(name: String, body: () -> Unit) = Thread({
        // The uncaught handler costs the process, and so the VM.
        guarded(name, body)
    }, "$tag-$name").apply { isDaemon = true }

    private fun after(ms: Long, name: String, action: () -> Unit): Deadline = Deadline(ms, "$tag-$name") { guarded(name, action) }

    /** Runs an action once after a delay, unless cancelled. A thread each, as there are at most a few and only around a launch or a stop. */
    private class Deadline(ms: Long, name: String, action: () -> Unit) {
        @Volatile private var cancelled = false
        private val thread = Thread({
            try {
                Thread.sleep(ms)
                if (!cancelled) action()
            } catch (_: InterruptedException) {
                // Cancelled.
            }
        }, name).apply {
            isDaemon = true
            start()
        }

        fun cancel() {
            cancelled = true
            if (thread !== Thread.currentThread()) thread.interrupt()
        }
    }
}

/** What a launch fails with when there's no disk file: both ways to get one. */
const val NO_DISK_MESSAGE = "No disk image yet. Set one up in the app, or run `pocketnix provision`."
