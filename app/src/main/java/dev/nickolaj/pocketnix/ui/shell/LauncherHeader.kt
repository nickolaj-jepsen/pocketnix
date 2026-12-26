package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.ACTION_CONNECT
import dev.nickolaj.pocketnix.ACTION_CONSOLE
import dev.nickolaj.pocketnix.ACTION_TRY_AGAIN
import dev.nickolaj.pocketnix.BANNER_FAILED
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.gui.SplashStatus
import dev.nickolaj.pocketnix.gui.guiOffHint
import dev.nickolaj.pocketnix.gui.launcherOff
import dev.nickolaj.pocketnix.gui.noAppsHint
import dev.nickolaj.pocketnix.gui.splashStatus
import dev.nickolaj.pocketnix.ui.showsRequirements
import dev.nickolaj.pocketnix.ui.statusText

/** What the launcher's page shows of the guest, above its apps. */
internal data class LauncherHeader(
    val status: String,
    val light: Light,
    /** The button that starts or connects the guest; null for none. */
    val start: String? = null,
    /** The button that stops it or ends the connection; null for none. */
    val stop: String? = null,
    /** Why the last start failed. */
    val failure: String? = null,
    /** What there is to do about [failure] beside the page's own buttons. */
    val failureActions: List<UiAction> = emptyList(),
    /** The other banners, without the actions the page has buttons for. */
    val banners: List<Banner> = emptyList(),
    /** What the guest needs before it can start is to show. */
    val needs: Boolean = false,
    /** A terminal can be opened. */
    val terminals: Boolean = false,
    /** Why there are no apps, or why they won't start. */
    val note: String? = null,
    val launches: List<LaunchLine> = emptyList()
)

/** The dot beside the guest's name. */
internal enum class Light { OFF, BUSY, ON, FAILED }

/** An app on its way, or why it isn't. [id] is its [Opening]'s. */
internal data class LaunchLine(val id: String, val app: String, val status: SplashStatus)

/** The banners' actions that are buttons of the page's too. */
private val OWN_BUTTONS = setOf(ACTION_CONSOLE, ACTION_TRY_AGAIN, ACTION_CONNECT)

internal fun launcherHeader(
    status: GuestStatus,
    /** What the guest needs before it can start. */
    missing: List<Requirement>,
    /** `gui.enable` of the guest's config; null before one arrived. */
    guiEnabled: Boolean?,
    /** The GUI stream is up. */
    guiReady: Boolean,
    /** What turns GUI apps on in this guest. */
    guiSwitch: String,
    /** The guest's apps are known. */
    listed: Boolean,
    /** The guest's GUI is a desktop alone, which has its apps inside it. */
    desktopOnly: Boolean,
    banners: List<Banner>,
    openings: List<Opening>
): LauncherHeader {
    val phase = status.phase
    val needs = showsRequirements(phase, missing)
    val running = phase is VmPhase.Running
    val (failed, others) = banners.map { b -> b.copy(actions = b.actions.filter { it.label !in OWN_BUTTONS }) }.partition { it.id == BANNER_FAILED }
    return LauncherHeader(
        status = when {
            phase is VmPhase.Failed -> if (status.boots) "The VM failed" else "Connecting failed"
            phase == VmPhase.Stopped && listed && !needs -> launcherOff(status.boots)
            else -> statusText(status)
        },
        light = when (phase) {
            VmPhase.Stopped -> Light.OFF
            is VmPhase.Failed, is VmPhase.Refused -> Light.FAILED
            is VmPhase.Running -> Light.ON
            VmPhase.Starting, VmPhase.Booting, VmPhase.AgentLate, VmPhase.Stopping -> Light.BUSY
        },
        start = when {
            !phase.off || needs -> null
            phase is VmPhase.Failed -> ACTION_TRY_AGAIN
            else -> if (status.boots) "Start" else ACTION_CONNECT
        },
        stop = if (phase.off || phase == VmPhase.Stopping) {
            null
        } else if (status.boots) {
            "Stop"
        } else {
            "Disconnect"
        },
        failure = (phase as? VmPhase.Failed)?.message,
        failureActions = failed.flatMap { it.actions },
        banners = others,
        needs = needs,
        terminals = running,
        note = when {
            needs -> null
            running && guiEnabled == false -> guiOffHint(guiSwitch)
            !listed && !desktopOnly -> noAppsHint(status.boots, guiSwitch)
            else -> null
        },
        launches = openings.map { LaunchLine(it.id, it.app.label, splashStatus(it.app.label, status, guiEnabled, guiReady, it.state, guiSwitch)) }
    )
}
