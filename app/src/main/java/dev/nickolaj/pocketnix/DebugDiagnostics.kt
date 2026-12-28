package dev.nickolaj.pocketnix

import android.content.Context
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.core.VmState
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.engine.ConsoleLog
import dev.nickolaj.pocketnix.engine.Launched
import dev.nickolaj.pocketnix.engine.MemoryLimit
import dev.nickolaj.pocketnix.engine.engineLine
import dev.nickolaj.pocketnix.ui.shell.StripStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/** How late Android may write the record of a process's end. */
private const val EXIT_RECORD_MS = 1_000L

/** [stats] with what [DebugDiagnostics.debugStats] adds. */
internal fun statsJson(stats: JSONObject, launched: Launched?): JSONObject = stats.put("guestRam", launched?.guestRam ?: false).put("gpu", launched?.gpu)

/**
 * Debug-only diagnostics: the control dump, stats JSON, limiter-kill reporting,
 * and memory-limit warnings.
 */
internal class DebugDiagnostics(
    private val app: Context,
    private val settings: Settings,
    private val console: ConsoleLog,
    private val control: () -> ControlChannel,
    private val parts: () -> AppFeatures,
    private val watches: Watches,
    private val strip: () -> StripStore
) {
    /** The limiter kill this process told the user of, for the debug dump. */
    @Volatile private var limiterKill: LimiterKills.Exit? = null

    /**
     * The control dump: the VM's own line, the guests and the local VM's state
     * behind them, which process that runs in, the watched guests' links ([Watches.dump]), [checkpoint]'s line, [jobs]' and [sshKey]'s, then the terminal background and where it came from, what
     * the last launch ([Launched]) gave the VM and the guest sound's stream, the shell's strip ([stripLine]), the features' lines
     * ([featureLines]), the updates' log's last [lines], the last [lines] of
     * every tab's transcript (only tab [only]'s if given) and, for all tabs,
     * the GUI windows. On the main thread.
     */
    fun debugDump(state: VmState, phase: VmPhase, active: ActiveGuest, checkpoint: String, jobs: String, sshKey: String, featureLines: List<String>, only: Int?, lines: Int): List<String> = dumpLines(state, phase, active, checkpoint, jobs, sshKey, featureLines, only, lines).map { peerText(it, Int.MAX_VALUE) }

    // Peers' text goes in here, and it all reaches the terminal that asked.
    private fun dumpLines(state: VmState, phase: VmPhase, active: ActiveGuest, checkpoint: String, jobs: String, sshKey: String, featureLines: List<String>, only: Int?, lines: Int): List<String> = buildList {
        val engine = active.engine.value
        val curControl = control()
        val curParts = parts()
        val curStrip = strip()
        // The CLI's vmStateField, vmPhaseRunning and dumpPhase read this line's start.
        add("state=$state phase=$phase link=${curControl.link.value} host=${curControl.config.value?.hostname}")
        add("guests active=${active.guest.value.id} all=${active.guests.value.joinToString(",") { it.id }} up=${active.upGuests.value.sorted().joinToString(",")} local=${active.local.state.value} localEngine=${active.local.id}")
        add("vm process=${if (active.local.ownProcess) "own" else "app"}")
        addAll(watches.dump())
        add(checkpoint)
        add(jobs)
        add(sshKey)
        add(curParts.terminal.themeLine())
        add("${engineLine(engine.launched)} audio=${curParts.audio.status.name.lowercase()}")
        // The CLI's dumpReboots reads this line.
        add("guest reboots=${engine.guestReboots}")
        add(stripLine(curStrip.strip.value))
        limiterKill?.let { add("limiter kill at=${it.timestamp} description=${it.description}") }
        addAll(featureLines)
        for (line in curParts.managed.log(lines)) add("|log| $line")
        addAll(curParts.terminal.tabLines(only, lines))
        if (only == null) for (line in curParts.gui.backend.dump()) add("gui $line")
    }

    /**
     * Puts a kill of the VM by Android's memory limiter that the user hasn't heard of on the console and in a notification.
     * [justNow]: the VM's process has only just ended, so Android may still be writing its record.
     */
    fun tellLimiterKill(scope: CoroutineScope, justNow: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            if (tellNewLimiterKill() || !justNow) return@launch
            delay(EXIT_RECORD_MS)
            tellNewLimiterKill()
        }
    }

    private fun tellNewLimiterKill(): Boolean {
        val appHoldsVm = !settings[KnobRegistry.vmProcess]
        val kill = LimiterKills.newest(LimiterKills.read(app), settings.limiterKillSeen) { isVmProcess(it) || appHoldsVm } ?: return false
        settings.limiterKillSeen = kill.timestamp
        limiterKill = kill
        console.append("\r\n[pocketnix: ${LimiterKills.TITLE}: ${LimiterKills.TEXT}]\r\n")
        LimiterKills.notify(app)
        return true
    }

    /** Warns on the console of a local VM of [memoryMb], its engine holding [besideRamMib] more, bigger than Android's memory limit lets run out of front. */
    fun warnMemoryLimit(memoryMb: Int, besideRamMib: Int) {
        MemoryLimit.read(app)?.warning(memoryMb, besideRamMib)?.let { console.append("\r\n[pocketnix: $it]\r\n") }
    }

    /**
     * The active GUI backend's stats as JSON, with `guestRam` (false without a launch: frames cross as pixels),
     * once there is a launch ([launched]) `gpu`, the tabs' under `terminal` (with `selectedWindow` from the focused strip window),
     * and any other feature's [Feature.stats] under its id.
     */
    fun debugStats(launched: Launched?): String {
        val curParts = parts()
        val selectedWindow = strip().strip.value.focusedKey?.let(curParts::guiWindowId) ?: 0
        val out = statsJson(curParts.gui.stats(), launched).put("terminal", curParts.terminal.debugStats(selectedWindow))
        for (f in curParts.list) {
            if (f === curParts.gui || f === curParts.terminal) continue
            f.stats()?.let { out.put(f.id, it) }
        }
        return out.toString()
    }
}
