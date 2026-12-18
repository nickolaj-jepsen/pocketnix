package dev.nickolaj.pocketnix.service

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.nickolaj.pocketnix.ControlActivity
import dev.nickolaj.pocketnix.MainActivity
import dev.nickolaj.pocketnix.PocketnixApp
import dev.nickolaj.pocketnix.Vm
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.gui.GuiFeature
import dev.nickolaj.pocketnix.gui.StopActivity
import dev.nickolaj.pocketnix.gui.stopOrAsk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** A Quick Settings tile that starts and stops the active guest, naming it and showing its state. */
class VmTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    private val vm: Vm get() = (applicationContext as PocketnixApp).vm

    override fun onStartListening() {
        watch = scope.launch {
            combine(vm.active.guest, vm.status) { guest, status -> guest to status }.collect { (guest, status) ->
                val tile = qsTile ?: return@collect
                tile.state = if (status.phase.off) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
                tile.subtitle = tileLine(guest, status)
                tile.updateTile()
            }
        }
    }

    override fun onStopListening() {
        watch?.cancel()
        watch = null
    }

    override fun onClick() {
        // Quick Settings works on the lock screen; starting or stopping the VM shouldn't.
        if (isLocked) unlockAndRun(::toggle) else toggle()
    }

    private fun toggle() {
        if (tileOpensApp(vm.active.guest.value, vm.localStartable())) {
            val open = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivityAndCollapse(PendingIntent.getActivity(this, 2, open, PendingIntent.FLAG_IMMUTABLE))
            return
        }
        if (vm.state.value.up()) {
            // Open GUI windows close with it: that asks first.
            stopOrAsk(requireFeature<GuiFeature>().backend.windowTitles(), vm::stop) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 1, StopActivity.intent(this), PendingIntent.FLAG_IMMUTABLE))
            }
            return
        }
        // Through an activity: a foreground service may only start from the foreground.
        val start = Intent(this, ControlActivity::class.java)
            .setAction(ControlActivity.ACTION_START)
            .putExtra(ControlActivity.EXTRA_OPEN, false)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityAndCollapse(PendingIntent.getActivity(this, 0, start, PendingIntent.FLAG_IMMUTABLE))
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}

/** Whether a tap can only open the app, whose first screen says what's next: the local [guest] can't start yet ([Vm.localStartable]). */
internal fun tileOpensApp(guest: GuestRecord, localStartable: Boolean): Boolean = guest is GuestRecord.Local && !localStartable

/** The tile's subtitle: one short line under the label, for active [guest] in [status]. */
internal fun tileLine(guest: GuestRecord, status: GuestStatus): String = "${guest.name} · ${tileSubtitle(status)}"

/** [tileLine]'s part for [status]. */
internal fun tileSubtitle(status: GuestStatus): String = status.short
