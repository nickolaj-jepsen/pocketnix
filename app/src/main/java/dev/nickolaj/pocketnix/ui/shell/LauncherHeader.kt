package dev.nickolaj.pocketnix.ui.shell

import dev.nickolaj.pocketnix.ACTION_CONNECT
import dev.nickolaj.pocketnix.ACTION_CONSOLE
import dev.nickolaj.pocketnix.ACTION_TRY_AGAIN
import dev.nickolaj.pocketnix.BANNER_FAILED
import dev.nickolaj.pocketnix.BANNER_HOST_KEY
import dev.nickolaj.pocketnix.BANNER_NOT_CONNECTED
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.GuestStatus
import dev.nickolaj.pocketnix.core.Light
import dev.nickolaj.pocketnix.core.Requirement
import dev.nickolaj.pocketnix.core.UiAction
import dev.nickolaj.pocketnix.core.VmPhase
import dev.nickolaj.pocketnix.gui.APPS_COMING
import dev.nickolaj.pocketnix.gui.DesktopApps
import dev.nickolaj.pocketnix.gui.GUI_COMING
import dev.nickolaj.pocketnix.gui.LaunchState
import dev.nickolaj.pocketnix.gui.SplashStatus
import dev.nickolaj.pocketnix.gui.guiOff
import dev.nickolaj.pocketnix.gui.guiOption
import dev.nickolaj.pocketnix.gui.launcherOff
import dev.nickolaj.pocketnix.gui.noAppsInstalled
import dev.nickolaj.pocketnix.gui.noAppsYet
import dev.nickolaj.pocketnix.gui.splashStatus
import dev.nickolaj.pocketnix.managed.CONFIGURE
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
    /** Why the last start failed, unless one of [banners] says it. */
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
    /** What there is to do about [note]. */
    val noteAction: UiAction? = null,
    val launches: List<LaunchLine> = emptyList()
)

/** An app on its way, or why it isn't. [id] is its [Opening]'s. One that [waits] opens once the person has started the guest. */
internal data class LaunchLine(val id: String, val app: String, val status: SplashStatus, val waits: Boolean = false)

internal fun launcherHeader(
    /** The guest's name in Hosts. */
    name: String,
    status: GuestStatus,
    /** What the guest needs before it can start. */
    missing: List<Requirement>,
    /** What is known of the guest's desktop apps. */
    apps: DesktopApps?,
    /** The GUI stream is up. */
    guiReady: Boolean,
    /** The app looks after the guest's system. */
    managed: Boolean,
    /** Opens the sheet with a managed guest's switch for desktop apps; null while it can't. */
    openSwitch: UiAction?,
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
    val option = guiOption(status.boots, managed)
    val appsOff = apps == DesktopApps.OFF
    val start = when {
        !phase.off || needs -> null
        phase is VmPhase.Failed -> ACTION_TRY_AGAIN
        else -> if (status.boots) "Start" else ACTION_CONNECT
    }
    // The page says itself that it isn't connected, and has the console where a banner does.
    val (failed, others) = banners.filter { it.id != BANNER_NOT_CONNECTED }
        .map { b -> b.copy(actions = b.actions.filter { it.label != start && it.label != ACTION_CONSOLE }) }
        .partition { it.id == BANNER_FAILED }
    return LauncherHeader(
        status = when {
            phase is VmPhase.Failed -> if (status.boots) "The VM failed" else "Connecting failed"
            phase == VmPhase.Stopped && listed && !needs -> launcherOff(status)
            else -> statusText(status, name)
        },
        light = status.light,
        start = start,
        stop = if (phase.off || phase == VmPhase.Stopping) {
            null
        } else if (status.boots) {
            "Stop"
        } else {
            "Disconnect"
        },
        failure = (phase as? VmPhase.Failed)?.message?.takeIf { others.none { b -> b.id == BANNER_HOST_KEY } },
        failureActions = failed.flatMap { it.actions },
        banners = others,
        needs = needs,
        terminals = running,
        note = when {
            needs -> null
            appsOff && option == null && openSwitch == null -> "Desktop apps are off. $CONFIGURE turns them on while the VM runs."
            appsOff -> guiOff(option)
            apps == DesktopApps.COMING -> GUI_COMING
            listed || desktopOnly -> null
            !running -> noAppsYet(status.boots)
            guiReady -> noAppsInstalled(packages = managed)
            else -> APPS_COMING
        },
        noteAction = openSwitch.takeIf { !needs && appsOff && option == null },
        launches = openings.map {
            val app = it.app.label
            if (phase.off && it.state !is LaunchState.Failed) {
                // Why the guest is off stands above, with the button that starts it, and the launch goes along with that start.
                LaunchLine(it.id, app, SplashStatus(if (status.boots) "Opens once the VM runs." else "Opens once you've connected."), waits = true)
            } else {
                LaunchLine(it.id, app, splashStatus(app, name, status, apps, guiReady, it.state, option))
            }
        }
    )
}
