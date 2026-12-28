package dev.nickolaj.pocketnix.service

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.nickolaj.pocketnix.ControlActivity
import dev.nickolaj.pocketnix.MainActivity
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.Verdict
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.gui.StopActivity
import dev.nickolaj.pocketnix.unset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** A Quick Settings tile that starts and stops [tileGuest], naming it and showing its state. */
class VmTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    private val vm: Vm get() = (applicationContext as PocketnixApp).vm

    override fun onStartListening() {
        // A disk that came another way than through the app changes whose tile this is.
        vm.readiness.checkLocal()
        watch = scope.launch {
            combine(vm.active.guest, vm.guests, vm.readiness.local, vm.statuses) { _, _, _, statuses -> guest().let { it.name to statuses[it.id] } }
                .collect { (name, status) ->
                    val tile = qsTile ?: return@collect
                    if (status == null) return@collect
                    tile.state = if (status.phase.off) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
                    tile.label = name
                    tile.subtitle = tileSubtitle(status)
                    tile.updateTile()
                }
        }
    }

    private fun guest(): GuestRecord = tileGuest(vm.guests.value, vm.active.guest.value, vm.readiness.local.value)

    override fun onStopListening() {
        watch?.cancel()
        watch = null
    }

    override fun onClick() {
        // Quick Settings works on the lock screen; starting or stopping the VM shouldn't.
        if (isLocked) unlockAndRun(::toggle) else toggle()
    }

    private fun toggle() {
        val verdict = vm.readiness.check()
        val guest = guest()
        val local = guest is GuestRecord.Local
        when (tileTap(if (local) vm.readiness.local.value else verdict, (if (local) vm.active.localState else vm.state).value.up())) {
            TileTap.OPEN_APP -> {
                // Its first screen says what it lacks.
                vm.activate(guest.id, connect = false)
                val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivityAndCollapse(PendingIntent.getActivity(this, 2, open, PendingIntent.FLAG_IMMUTABLE))
            }

            // Only an activity can ask.
            TileTap.STOP -> if (vm.stopQuestion(guest.id) == null) {
                vm.stopGuest(guest.id)
            } else {
                startActivityAndCollapse(PendingIntent.getActivity(this, 1, StopActivity.intent(this, guest.id), PendingIntent.FLAG_IMMUTABLE))
            }

            // Through an activity: a foreground service may only start from the foreground.
            TileTap.START -> startActivityAndCollapse(PendingIntent.getActivity(this, 0, ControlActivity.startIntent(this, guest.id), PendingIntent.FLAG_IMMUTABLE))
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** Whose the tile is among [guests]: the phone's VM's where one is set up, as [local] says, else that of the one in [front]. */
internal fun tileGuest(guests: List<GuestRecord>, front: GuestRecord, local: Verdict): GuestRecord = if (local.unset) front else guests.first { it is GuestRecord.Local }

/** What a tap on the tile does. */
internal enum class TileTap { OPEN_APP, STOP, START }

/**
 * The tap's meaning for a guest with [verdict] that's [up] or not. The app's first screen says what to do about a
 * local guest that can't start; a remote out of reach has nothing to set up, so its start says why it fails.
 */
internal fun tileTap(verdict: Verdict, up: Boolean): TileTap = when (verdict) {
    is Verdict.NeedsSetup, is Verdict.CantRunHere -> TileTap.OPEN_APP
    Verdict.Ready, is Verdict.Unreachable -> if (up) TileTap.STOP else TileTap.START
}

/** The tile's line under its guest's name. */
internal fun tileSubtitle(status: GuestStatus): String = status.short
