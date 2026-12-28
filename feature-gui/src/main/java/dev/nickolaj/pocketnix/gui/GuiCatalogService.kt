package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.util.Log
import dev.nickolaj.pocketnix.agent.GuiConfig
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.dirIn
import java.io.File
import kotlin.math.roundToInt

/**
 * Owns a guest's app catalog, icon cache/requests, home-screen shortcuts, and per-app window settings.
 * Shares [lock] with [GuiSession] for [askedIcons].
 */
internal class GuiCatalogService(
    private val app: Context,
    private val guest: () -> GuestRecord,
    inFront: () -> Boolean,
    overrides: OverrideStore,
    private val lock: Any,
    private val send: (ByteArray) -> Unit,
    private val isConnected: () -> Boolean,
    private val onSettingsChanged: () -> Unit,
    private val onAppsChanged: () -> Unit
) {
    val catalog = AppCatalog(catalogDir())
    val shortcuts = AppShortcuts(app, catalog, guest, inFront) { iconSize(large = true) }
    val appSettings = AppSettings(overrides)

    // The factors the compositor last got on this connection.
    @Volatile private var sentFactors: Pair<Float, Map<String, Float>>? = null

    // Icons asked for on this connection, under [lock]: each is answered once.
    private val askedIcons = HashSet<Pair<String, Int>>()

    init {
        appSettings.onChange = {
            sendSettings(force = false)
            onSettingsChanged()
        }
    }

    private fun catalogDir() = File(guest().dirIn(app.filesDir), "gui")

    fun config(c: GuiConfig?) = appSettings.config(c)

    /** Clears per-connection icon deduplication; caller holds [lock]. */
    fun resetConnection() {
        askedIcons.clear()
    }

    fun sendSettings(force: Boolean) {
        val f = appSettings.factors()
        if (!force && f == sentFactors) return
        sentFactors = f
        send(Gui.settings(f.first, f.second))
    }

    fun guestChanged() {
        catalog.moveTo(catalogDir())
        appSettings.reload()
        shortcuts.update()
    }

    fun handleApps(msg: GuiMessage.Apps) {
        val change = catalog.update(msg.apps)
        if (change.changed) Log.i(TAG, "app list: ${msg.apps.size} entries, ${change.added.size} new, ${change.gone.size} gone")
        shortcuts.update()
        requestIcons()
        onAppsChanged()
    }

    fun handleIcon(msg: GuiMessage.Icon) {
        catalog.storeIcon(msg.key, msg.size, msg.png)
        shortcuts.update()
    }

    fun iconSize(large: Boolean): Int {
        val dp = if (large) LARGE_ICON_DP else SMALL_ICON_DP
        return (dp * app.resources.displayMetrics.density).roundToInt().coerceIn(GuiWire.MIN_ICON_SIZE, GuiWire.MAX_ICON_SIZE)
    }

    fun requestIcons() {
        if (!isConnected()) return
        val wanted = catalog.missingIcons(listOf(iconSize(false), iconSize(true)).distinct())
        val ask = synchronized(lock) { wanted.filter { askedIcons.add(it) } }
        for ((key, size) in ask) send(Gui.icon(key, size))
    }

    fun appOf(toplevel: GuiMessage.Toplevel?): AppEntry? = toplevel?.app?.let(catalog::app)

    fun appKey(toplevel: GuiMessage.Toplevel?): String = toplevel?.app?.ifEmpty { toplevel.appId }.orEmpty()

    private companion object {
        const val TAG = "GuiCatalogService"
        const val SMALL_ICON_DP = 48
        const val LARGE_ICON_DP = 96
    }
}
