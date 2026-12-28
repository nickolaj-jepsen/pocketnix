package dev.nickolaj.pocketnix.gui

import android.content.ComponentName
import android.content.Context
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.HandlerThread
import android.os.PersistableBundle
import android.util.Log
import androidx.core.graphics.createBitmap
import dev.nickolaj.pocketnix.core.GuestLifecycle
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.MAIN_ACTIVITY
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.guestLifecycle
import dev.nickolaj.pocketnix.feature.gui.R
import kotlin.math.roundToInt

/**
 * Launcher shortcuts for one guest's apps: pins, and the recent apps on the
 * long-press menu of pocketnix's icon. Shortcut calls run on their own
 * thread: they are binder calls, and some throw when Android rate-limits an
 * app in the background.
 *
 * There is one list of recent apps for all guests, which has those of the one
 * [inFront]; the next one there replaces them at its [update]. A pin is its guest's
 * for good: its id and intent name a remote ([shortcutId], [GuiWindowActivity.appIntent]);
 * [nameHosts] keeps up its host's name.
 */
class AppShortcuts(
    private val context: Context,
    private val catalog: AppCatalog,
    private val guest: () -> GuestRecord,
    private val inFront: () -> Boolean,
    private val iconSize: () -> Int
) {
    private val handler = Handler(HandlerThread("gui-shortcuts").apply { start() }.looper)
    private val sm: ShortcutManager get() = context.getSystemService(ShortcutManager::class.java)
    private val syncNow = Runnable {
        guard("shortcuts: sync") { sync(catalog.apps.associateBy { it.id }) }
        // A pin made here can make another host's need telling apart.
        nameHosts(context, context.guestLifecycle.hostNames.value)
    }

    /** The icon the shortcuts belong to. */
    private val main: ComponentName get() = ComponentName(context, MAIN_ACTIVITY)

    /** What [pin] did. */
    enum class Pin { ASKED, ALREADY, UNSUPPORTED }

    /** Brings pins and the recent apps in line with the catalog, soon: icons arrive in bursts. */
    fun update() {
        handler.removeCallbacks(syncNow)
        handler.postDelayed(syncNow, SYNC_DELAY_MS)
    }

    /**
     * Asks the launcher to pin [app]; only works while pocketnix is in the
     * foreground. A second request would add a second icon, so an app
     * already pinned (from any of its shortcuts) isn't asked again.
     */
    fun pin(app: AppEntry): Pin = guard("shortcuts: pin ${app.id}", Pin.UNSUPPORTED) {
        val sm = sm
        if (!sm.isRequestPinShortcutSupported) return@guard Pin.UNSUPPORTED
        if (ownPins(sm).any { appOf(it.id) == app.id }) return@guard Pin.ALREADY
        sm.requestPinShortcut(info(app, shortcutId(guest().id, PIN, app.id), 0, elsewhere(sm)), null)
        Pin.ASKED
    }

    /** Disables [app]'s pins now: a launch found it gone, whatever the cached list says. */
    fun disable(app: String) {
        handler.post {
            guard("shortcuts: disable $app") {
                val ids = ownPins(sm).filter { it.isEnabled && appOf(it.id) == app }
                for (s in ids) sm.disableShortcuts(listOf(s.id), appGone(nameOf(s), guest().name))
            }
        }
    }

    /** The pins of [removed], which is gone with its apps: they say so instead of opening anything. */
    fun guestRemoved(removed: GuestRecord) {
        handler.post {
            guard("shortcuts: guest ${removed.id} removed") {
                val pins = sm.pinnedShortcuts.filter { it.isEnabled && guestOf(it.id) == removed.id }
                for (s in pins) sm.disableShortcuts(listOf(s.id), "${removed.name} was removed from pocketnix")
            }
        }
    }

    private fun ownPins(sm: ShortcutManager) = guest().id.let { active -> sm.pinnedShortcuts.filter { guestOf(it.id) == active } }

    private fun sync(apps: Map<String, AppEntry>) {
        val sm = sm
        val pinned = ownPins(sm)
        val gone = pinned.filter { it.isEnabled && appOf(it.id) !in apps }
        if (gone.isNotEmpty()) {
            Log.i(TAG, "disabling pins of apps the guest no longer has: ${gone.map { it.id }}")
            for (s in gone) sm.disableShortcuts(listOf(s.id), appGone(nameOf(s), guest().name))
        }
        val present = pinned.filter { appOf(it.id) in apps }
        val back = present.filter { !it.isEnabled }.map { it.id }
        if (back.isNotEmpty()) sm.enableShortcuts(back)
        // Names and icons change with a switch.
        val elsewhere = elsewhere(sm)
        if (present.isNotEmpty()) sm.updateShortcuts(present.map { info(apps.getValue(appOf(it.id)), it.id, 0, elsewhere) })

        if (!inFront()) return
        val recent = catalog.recent.filter { !it.noDisplay }.take(RECENT_SHOWN)
        val active = guest().id
        sm.dynamicShortcuts = recent.mapIndexed { rank, app -> info(app, shortcutId(active, RECENT, app.id), rank, elsewhere) }
    }

    /** The names of the apps that other guests have pins of. */
    private fun elsewhere(sm: ShortcutManager): Set<String> = guest().id.let { active -> sm.pinnedShortcuts.filter { it.isEnabled && guestOf(it.id) != active }.map(::nameOf).toSet() }

    private fun info(app: AppEntry, id: String, rank: Int, elsewhere: Set<String>): ShortcutInfo = ShortcutInfo.Builder(context, id)
        .named(app.label, labels(app.label, context.guestLifecycle.hostNames.value[guest().id], shared = app.label in elsewhere))
        .setIcon(icon(app))
        .setIntent(GuiWindowActivity.appIntent(context, app.id, guest = guest().id))
        .setRank(rank)
        .setActivity(main)
        .build()

    /** The cached icon centred on an adaptive icon's background, or a generic one. */
    private fun icon(app: AppEntry): Icon {
        val size = iconSize()
        val png = catalog.icon(app.icon, size)?.let { BitmapFactory.decodeFile(it.path) }
            ?: return Icon.createWithResource(context, R.drawable.ic_guest_app)
        // An adaptive icon is 108dp with a 72dp safe zone, which launchers mask further.
        val side = (size * ADAPTIVE_SIDE / ICON_SIDE).roundToInt()
        val out = createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        val inset = (side - size) / 2f
        c.drawBitmap(png, null, RectF(inset, inset, inset + size, inset + size), Paint(Paint.FILTER_BITMAP_FLAG))
        return Icon.createWithAdaptiveBitmap(out)
    }

    companion object {
        private const val TAG = "AppShortcuts"
        private const val PIN = "app:"
        private const val RECENT = "recent-main:"

        /** The extra with the app's own name, which a label may have its host's before. */
        private const val APP_NAME = "app"

        // Launchers show four on a long-press.
        private const val RECENT_SHOWN = 4
        private const val SYNC_DELAY_MS = 500L

        // The icon's share of the adaptive icon: 54dp of 108dp keeps a square's corners inside a round mask.
        private const val ICON_SIDE = 54f
        private const val ADAPTIVE_SIDE = 108f

        /** A shortcut's id: the local guest's are as they were before guest records, so existing pins stay these. */
        internal fun shortcutId(guest: String, kind: String, app: String): String = if (guest == GuestRecord.LOCAL_ID) kind + app else "@$guest/$kind$app"

        /** What a shortcut says: launchers show [long] where there's room, and else [short], cut off at its end. */
        internal data class Labels(val short: String, val long: String)

        /** The labels of the [app] on [host], which is null while it needs no telling; the short one tells it where another host has a pin of that app too ([shared]). */
        internal fun labels(app: String, host: String?, shared: Boolean): Labels = when {
            host == null -> Labels(app, app)
            shared -> Labels("$host: $app", "$app on $host")
            else -> Labels(app, "$app on $host")
        }

        /** What shortcuts are to say with the [hosts]' names: by id, those that don't already, as [shown] has it beside their apps' names. [pins] are the ids of the pinned ones. */
        internal fun renamed(shown: Map<String, Pair<String, Labels>>, pins: Set<String>, hosts: Map<String, String>): Map<String, Labels> = shown
            .mapValues { (id, now) -> labels(now.first, hosts[guestOf(id)], shared = pins.any { guestOf(it) != guestOf(id) && shown[it]?.first == now.first }) }
            .filter { (id, wanted) -> shown.getValue(id).second != wanted }

        /** Gives a shortcut of [app] its [labels]. */
        private fun ShortcutInfo.Builder.named(app: String, labels: Labels) = setShortLabel(labels.short).setLongLabel(labels.long).setExtras(PersistableBundle().apply { putString(APP_NAME, app) })

        /** The name of the app that [s] is of; one from before the extra has it as its short label. */
        private fun nameOf(s: ShortcutInfo): String = s.extras?.getString(APP_NAME) ?: (s.shortLabel ?: appOf(s.id)).toString()

        /** Brings every guest's shortcuts in line with the [hosts]' names ([GuestLifecycle.hostNames]); binder calls. */
        fun nameHosts(context: Context, hosts: Map<String, String>) = guard("shortcuts: name the hosts") {
            val sm = context.getSystemService(ShortcutManager::class.java) ?: return@guard
            val pinned = sm.pinnedShortcuts
            val shown = (pinned + sm.dynamicShortcuts).filter { it.isEnabled && it.shortLabel != null }
                .associate { it.id to (nameOf(it) to Labels(it.shortLabel.toString(), it.longLabel?.toString().orEmpty())) }
            val changed = renamed(shown, pinned.map { it.id }.toSet(), hosts)
            // Whatever isn't set stays as it is.
            if (changed.isNotEmpty()) sm.updateShortcuts(changed.map { (id, labels) -> ShortcutInfo.Builder(context, id).named(shown.getValue(id).first, labels).build() })
        }

        /** The guest a shortcut id names. */
        internal fun guestOf(shortcutId: String): String = if (shortcutId.startsWith("@")) shortcutId.substring(1).substringBefore('/') else GuestRecord.LOCAL_ID

        /** The app a shortcut id names, whichever kind it is. */
        internal fun appOf(shortcutId: String): String = (if (shortcutId.startsWith("@")) shortcutId.substringAfter('/') else shortcutId).substringAfter(':')
    }
}
