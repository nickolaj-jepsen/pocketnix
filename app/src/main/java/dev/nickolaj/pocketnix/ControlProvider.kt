package dev.nickolaj.pocketnix

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.core.Knob
import dev.nickolaj.pocketnix.core.KnobScope
import dev.nickolaj.pocketnix.core.KnobType
import dev.nickolaj.pocketnix.core.Visibility
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.peerText
import dev.nickolaj.pocketnix.core.requireFeature
import dev.nickolaj.pocketnix.coreui.MenuAction
import dev.nickolaj.pocketnix.coreui.toAction
import dev.nickolaj.pocketnix.forward.ForwardFeature
import dev.nickolaj.pocketnix.forward.ForwardOffers
import dev.nickolaj.pocketnix.gui.MENU_DESKTOP
import dev.nickolaj.pocketnix.gui.MENU_MOVE_OUT
import dev.nickolaj.pocketnix.provision.requireAdbCaller
import dev.nickolaj.pocketnix.terminal.MENU_REOPEN_ENDED
import dev.nickolaj.pocketnix.terminal.RENAME
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.TerminalFeature
import dev.nickolaj.pocketnix.terminal.chipMenu
import dev.nickolaj.pocketnix.ui.shell.By
import dev.nickolaj.pocketnix.ui.shell.Focus
import dev.nickolaj.pocketnix.ui.shell.Strip
import dev.nickolaj.pocketnix.ui.shell.StripEvent
import dev.nickolaj.pocketnix.ui.shell.Target
import java.io.FileNotFoundException
import java.net.URLEncoder
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * The [knobs] [settings] shows, and so accepts, as a JSON array: id, type,
 * scope, visibility, perGuest, default, value (both as text), and min and max
 * or values where the knob has them. The CLI's `knobInfo` mirrors the field
 * names and the spellings of type, scope and visibility.
 */
internal fun knobsJson(settings: Settings, knobs: List<Knob<*>>): String = JSONArray(knobs.filter(settings::visible).map { knobJson(settings, it) }).toString()

private fun <T : Any> knobJson(settings: Settings, knob: Knob<T>) = JSONObject().apply {
    put("id", knob.id)
    put("type", knob.type.name.lowercase())
    put(
        "scope",
        when (knob.scope) {
            KnobScope.BEFORE_BOOT -> "beforeBoot"
            KnobScope.LIVE -> "live"
        }
    )
    put(
        "visibility",
        when (knob.visibility) {
            Visibility.Always -> "always"
            Visibility.DebugOnly -> "debugOnly"
            is Visibility.When -> "when"
        }
    )
    put("perGuest", knob.perGuest)
    put("default", knob.default.toString())
    put("value", settings[knob].toString())
    knob.range?.let {
        put("min", it.first)
        put("max", it.last)
    }
    if (knob.values.isNotEmpty()) put("values", JSONArray(knob.values))
}

/**
 * Stores [text] as the value of knob [id] of [knobs] and returns the value as stored.
 * [text] is the knob's value, not its extra: [Knob.parse] doesn't apply.
 *
 * @throws IllegalStateException when [settings] doesn't show the knob, or the
 *   knob doesn't take the value; nothing is stored then
 */
internal fun setKnob(settings: Settings, knobs: List<Knob<*>>, id: String, text: String): String {
    val knob = knobs.firstOrNull { it.id == id && settings.visible(it) } ?: error("no knob $id in this build")
    return storeText(settings, knob, text)
}

private fun <T : Any> storeText(settings: Settings, knob: Knob<T>, text: String): String {
    val raw: Any? = when (knob.type) {
        KnobType.BOOL -> text.toBooleanStrictOrNull()
        KnobType.INT -> text.toIntOrNull()
        KnobType.STRING, KnobType.ENUM -> text
    }
    val value = raw?.let(knob::ofType)?.takeIf(knob::inBounds) ?: error("${knob.id} doesn't take '$text'")
    settings[knob] = value
    return settings[knob].toString()
}

/** A strip has a guest from its start until the shell is turned off. */
private val Strip.on: Boolean get() = host.isNotEmpty()

/** The window's id as the control commands print and take it: a guest's compositor chose part of it. */
private val WindowKey.printed: String get() = peerText(id, Int.MAX_VALUE)

/**
 * The shell's [strip] as JSON: whether it's on, its guest's id as host, whether the launcher has the focus and whether a
 * finger holds the strip, then its columns from left to right, each with its windows. A window that isn't live is away: it
 * has only its kind and its saved id, and a column of nothing else isn't shown. id is what [stripTarget] takes, and
 * [entries] have the titles.
 */
internal fun stripJson(strip: Strip, entries: Map<WindowKey, WindowEntry>): String {
    val columns = strip.columns.map { c ->
        val windows = c.windows.map { p ->
            val key = p.key
            JSONObject().put("kind", p.kind.wire).put("saved", peerText(p.saved, Int.MAX_VALUE)).put("live", key != null).apply {
                if (key == null) return@apply
                put("id", key.printed)
                put("title", peerText(entries[key]?.title.orEmpty(), Int.MAX_VALUE))
                put("focused", key == strip.focusedKey)
                put("unseen", key in strip.unseen)
                put("fullscreen", key in strip.fullscreen)
            }
        }
        JSONObject().put("windows", JSONArray(windows))
    }
    return JSONObject()
        .put("on", strip.on)
        .put("host", strip.host)
        .put("launcher", strip.on && strip.focus == Focus.Launcher)
        .put("held", strip.held)
        .put("columns", JSONArray(columns))
        .toString()
}

/** The control dump's line on [strip]: columns counts the shown ones, and focus is a window's id, as [stripTarget] takes it. */
internal fun stripLine(strip: Strip): String = if (strip.on) {
    "shell on=true host=${strip.host} held=${strip.held} columns=${strip.shown.size} unseen=${strip.unseen.size} focus=${strip.focusedKey?.printed ?: STRIP_LAUNCHER}"
} else {
    "shell on=false"
}

/**
 * Where [to] points in [strip]: the launcher, a step to the next or previous page, or the live window with that id, which is
 * a terminal's tab id.
 *
 * @throws IllegalStateException when the shell is off or has no such window
 */
internal fun stripTarget(strip: Strip, to: String): Target {
    if (!strip.on) error("the shell is off: the ${KnobRegistry.shell.id} knob turns it on")
    return when (to) {
        STRIP_LAUNCHER -> Target.Launcher
        "next" -> Target.Step(1)
        "previous" -> Target.Step(-1)
        else -> strip.columns.flatMap { it.windows }.firstNotNullOfOrNull { p -> p.key?.takeIf { it.printed == to } }?.let(Target::Window) ?: error("no window $to in the strip")
    }
}

private const val STRIP_LAUNCHER = "launcher"

/**
 * Starts ended tab [id] again; in the shell, whose [strip] this is, it's picked too.
 *
 * @throws IllegalStateException when it can't start
 */
internal fun reopen(terminal: TerminalFeature, strip: Strip, id: Int) {
    terminal.reopenTab(id) ?: error("the agent can't be reached")
    if (strip.on) terminal.tabs.select(id)
}

/**
 * Debug builds' scripted checks over adb, answered to the caller rather
 * than in logcat, so they work with the phone locked too. `pocketnix
 * control` wraps them.
 *
 * - `content read --uri content://<package>.control/dump[?tab=<id>&lines=<n>]`:
 *   the VM's state, the last `lines` ([DUMP_LINES]) of every tab's transcript (or one
 *   tab's) and the GUI windows, as text; `error: <message>` when it can't
 * - `content call --uri content://<package>.control --method tab [--arg <profile>]
 *   [--extra input:s:<text>] [--extra enter:b:true] [--extra timeoutMs:l:<ms>]`:
 *   opens a terminal tab once the agent is up (`timeoutMs`, [TAB_TIMEOUT_MS]),
 *   types `input` and, with `enter`, Enter into it, and answers its id as `tab`
 * - `--method type --arg <tab id> --extra input:s:<text> [--extra enter:b:true]`:
 *   types into an open tab
 * - `--method menu --arg <tab id> [--extra label0:s:<label> [--extra label1:s:…]]`:
 *   the tab's context menu (`TerminalActions.menu`, with no selection), or the
 *   page the labels lead to, as `entries`: `<label>\t<enabled|disabled>`
 *   lines; a path ending at an action runs it
 * - `--method chip-menu --arg <tab id> [--extra label0:s:<label> …]`: the
 *   same for the tab's long-press menu (`chipMenu`); Rename… asks on the
 *   screen, so it answers an error here
 * - `--method main-menu [--extra label0:s:<label> …]`: the same for the ⋮
 *   menu (`MainUi.menu`); entries that open a dialog or ask first answer an error
 * - `--method links --arg <tab id>`: the tab's Open link… list as `links`,
 *   one URL per line, newest first
 * - `--method rename --arg <tab id> --extra title:s:<title>`: gives a terminal
 *   tab its user title; an empty one clears it
 * - `--method reopen --arg <tab id>`: starts an ended terminal tab again; in the shell the strip goes to it
 * - `--method close --arg <tab id>`: closes a terminal tab as its × does,
 *   hanging up what still runs in it
 * - `--method drop`: ends every terminal tab's stream as a lost link
 *   (`Tabs.disconnectAll`), the app and the guest running on
 * - `--method select --arg <tab id> --extra r0:i:<row> --extra c0:i:<column>
 *   --extra r1:i:<row> --extra c1:i:<column>`: shows the tab and selects those
 *   cells in its surface (`TerminalSurface.select`), which copies them to the
 *   phone's clipboard, and answers them as `text`, URL-encoded; needs the screen,
 *   and answers an error within [SELECT_TIMEOUT_MS] without one
 * - `--method paste --arg <tab id>`: shows the tab and pastes the phone's clipboard
 *   into it as the selection's Paste does; the same applies, and Android lets only
 *   the app in the foreground read the clipboard
 * - `--method shell`: the shell's strip as `shell` ([stripJson])
 * - `--method shell-go --arg <window id|launcher|next|previous>`: moves the strip as the person would ([stripTarget])
 * - `--method offers`: the port forward offers as `offers`, one
 *   [ForwardOffers.describe] line per known guest port
 * - `--method offer --arg <guest port> --extra answer:s:<allow|dismiss>`:
 *   answers an offer as its notification does; an allow returns once the
 *   phone port listens ([OFFER_TIMEOUT_MS])
 * - `--method knobs`: the knobs this build shows, as `knobs` ([knobsJson])
 * - `--method knob --arg <id> [--extra value:s:<value>]`: stores a knob's value
 *   ([setKnob]; no extra is an empty value) and answers it as `value`. It only
 *   stores: restarting the VM for a before-boot knob is the caller's
 * - `--method guests`: the guest records as `guests`, one `<id>\t<name>` line each,
 *   active or not; the dump's `guests` line says which is active
 * - `--method guest-remove --arg <id>`: removes a remote and everything it keeps
 *   here, as its dialog does ([ActiveGuest.remove])
 * - `--method guest-watch --arg <id> --extra on:b:<true|false>`: whether a remote is
 *   watched while another guest is active ([ActiveGuest.setWatch]); the dump's
 *   `watch` lines say how each one's link is doing
 * - `--method checkpoint --arg <take|keep|discard|status>`: the local guest's
 *   checkpoint, unasked ([Checkpoints]). It answers the dump's `checkpoint` line as
 *   `checkpoint`; the operation goes on after that, and the line says when it's done
 * - `--method gc`: collects the heap, and with it what cleaners free
 * - `content read --uri content://<package>.control/stats`: the GUI link's
 *   counters and histograms (`GuiBackend.stats`) and the tabs' counters as
 *   one line of JSON (`AppFeatures.debugStats`)
 *
 * `content` takes a backslash in a value as escaping the next character, and
 * splits at unescaped colons: send `\\` for each backslash in `input` and
 * `\:` for each colon.
 * A call's errors come back as an `error` key. A listing comes back URL-encoded
 * (`URLEncoder`), since `content` prints a bundle without quoting.
 */
class ControlProvider : ContentProvider() {
    override fun onCreate() = true

    // Binder threads, never the main one: blocking on it here can't deadlock.
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        requireAdbCaller("control the app")
        val out = Bundle()
        try {
            if (!BuildConfig.DEBUG) error("debug builds only")
            val vm = (context!!.applicationContext as PocketnixApp).vm
            val terminal = vm.features.requireFeature<TerminalFeature>()
            fun actions() = terminal.actions ?: error("this build has no terminal screen")
            val input = extras?.getString("input").orEmpty()
            val enter = extras?.getBoolean("enter", false) ?: false
            when (method) {
                "tab" -> {
                    val timeout = extras?.getLong("timeoutMs", TAB_TIMEOUT_MS) ?: TAB_TIMEOUT_MS
                    val id = runBlocking { withTimeoutOrNull(timeout) { withContext(Dispatchers.Main) { terminal.debugOpenTab(arg, input, enter) } } }
                        ?: error("the agent wasn't up within $timeout ms")
                    out.putInt("tab", id)
                }

                "type" -> onMain { terminal.debugType(tabId(arg ?: error("type needs a tab id")), input, enter) }

                "menu" -> {
                    val id = tabId(arg ?: error("menu needs a tab id"))
                    menu(out, extras) {
                        val tab = tab(vm, id)
                        // The screen's surface, while it shows this tab, as the menu on the screen offers it.
                        val surface = terminal.tabs.surfaces.surfaceOf(tab.model)?.takeIf { it.jumpsToPrompts }
                        actions().menu(tab, null, surface?.let { it::jumpToPrompt })
                    }
                }

                "chip-menu" -> {
                    val id = tabId(arg ?: error("chip-menu needs a tab id"))
                    var asked = false
                    menu(out, extras) { terminal.chipMenu(tab(vm, id), vm.control.link.value is ControlChannel.Link.Up, actions()::shareTranscript) { asked = true }.map { it.toAction() } }
                    if (asked) error("$RENAME asks on the screen: use rename")
                }

                "main-menu" -> {
                    var screenOnly: String? = null
                    menu(out, extras) {
                        vm.ui.menu { entry -> if (entry.id in SCRIPTABLE_MENU) entry.run() else screenOnly = entry.label }
                    }
                    screenOnly?.let { error("$it needs the screen") }
                }

                "rename" -> {
                    val t = onMain { tab(vm, tabId(arg ?: error("rename needs a tab id"))) }
                    if (t.kind == Tab.Kind.Console) error("the console can't be renamed")
                    onMain { terminal.tabs.rename(t.id, extras?.getString("title").orEmpty()) }
                }

                "reopen" -> {
                    val t = onMain { tab(vm, tabId(arg ?: error("reopen needs a tab id"))) }
                    if (!t.ended) error("tab ${t.id} hasn't ended")
                    onMain { reopen(terminal, vm.strip.strip.value, t.id) }
                }

                "close" -> {
                    val t = onMain { tab(vm, tabId(arg ?: error("close needs a tab id"))) }
                    if (t.kind == Tab.Kind.Console) error("the console can't be closed")
                    onMain { terminal.tabs.close(t.id) }
                }

                "drop" -> onMain { terminal.tabs.disconnectAll() }

                "links" -> {
                    val id = tabId(arg ?: error("links needs a tab id"))
                    out.putString("links", encode(onMain { actions().links(tab(vm, id)) }))
                }

                "select" -> {
                    val id = tabId(arg ?: error("select needs a tab id"))
                    fun cell(key: String) = extras?.takeIf { it.containsKey(key) }?.getInt(key) ?: error("select needs $key")
                    val text = runBlocking { withTimeoutOrNull(SELECT_TIMEOUT_MS) { withContext(Dispatchers.Main) { terminal.debugSelect(id, cell("r0"), cell("c0"), cell("r1"), cell("c1")) } } }
                        ?: error("tab $id wasn't on a screen within $SELECT_TIMEOUT_MS ms")
                    out.putString("text", URLEncoder.encode(text, "UTF-8"))
                }

                "paste" -> {
                    val id = tabId(arg ?: error("paste needs a tab id"))
                    runBlocking { withTimeoutOrNull(SELECT_TIMEOUT_MS) { withContext(Dispatchers.Main) { terminal.debugPaste(id) } } }
                        ?: error("tab $id wasn't on a screen within $SELECT_TIMEOUT_MS ms")
                }

                "shell" -> out.putString("shell", URLEncoder.encode(onMain { stripJson(vm.strip.strip.value, vm.strip.entries.value) }, "UTF-8"))

                "shell-go" -> onMain { vm.strip.send(StripEvent.Go(stripTarget(vm.strip.strip.value, arg ?: error("shell-go needs a target")), By.USER)) }

                "offers" -> out.putString("offers", encode(vm.features.requireFeature<ForwardFeature>().offers.value.describe()))

                "gc" -> {
                    Runtime.getRuntime().gc()
                    System.runFinalization()
                }

                "hog" -> MemoryHog.hold(arg?.toIntOrNull()?.takeIf { it >= 0 } ?: error("hog needs a size in MiB"))

                "self-limiter" -> out.putString(
                    "output",
                    URLEncoder.encode(
                        when (arg) {
                            "status" -> SelfLimiter.status()
                            "ignore" -> SelfLimiter.ignoreSelf()
                            else -> error("self-limiter takes status or ignore")
                        },
                        "UTF-8"
                    )
                )

                "offer" -> {
                    val port = arg?.toIntOrNull() ?: error("offer needs a guest port")
                    val allow = when (extras?.getString("answer")) {
                        "allow" -> true
                        "dismiss" -> false
                        else -> error("offer needs answer allow or dismiss")
                    }
                    runBlocking { vm.features.requireFeature<ForwardFeature>().answerOffer(port, allow) }
                    if (allow) awaitForward(vm, port)
                }

                "checkpoint" -> {
                    val checkpoints = vm.checkpoints
                    val operation: (() -> Unit)? = when (arg) {
                        "take" -> checkpoints::take
                        "keep" -> checkpoints::keep
                        "discard" -> checkpoints::discard
                        "status" -> null
                        else -> error("checkpoint takes take, keep, discard or status")
                    }
                    if (operation != null) {
                        onMain {
                            if (checkpoints.state.value.work != null) error("another operation is under way")
                            operation()
                            if (checkpoints.state.value.work == null) checkpoints.state.value.failure?.let { error(it) }
                        }
                    }
                    out.putString("checkpoint", encode(listOf(onMain { checkpoints.line() })))
                }

                "guests" -> out.putString("guests", encode(vm.guests.value.map { "${it.id}\t${it.name}" }))

                "guest-remove" -> if (!onMain { vm.active.remove(arg ?: error("guest-remove needs an id")) }) error("couldn't remove $arg: no such remote, or its files won't delete")

                "guest-watch" -> {
                    val on = extras?.takeIf { it.containsKey("on") }?.getBoolean("on") ?: error("guest-watch needs on")
                    if (!onMain { vm.active.setWatch(arg ?: error("guest-watch needs an id"), on) }) error("no such remote: $arg")
                }

                "knobs" -> out.putString("knobs", URLEncoder.encode(knobsJson(vm.settings, vm.knobs), "UTF-8"))

                "knob" -> {
                    val value = setKnob(vm.settings, vm.knobs, arg ?: error("knob needs an id"), extras?.getString("value").orEmpty())
                    out.putString("value", URLEncoder.encode(value, "UTF-8"))
                }

                else -> error("unknown method $method")
            }
            out.putBoolean("ok", true)
        } catch (e: Exception) {
            out.putString("error", e.message ?: e.javaClass.simpleName)
        }
        return out
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        requireAdbCaller("control the app")
        if (uri.path != "/dump" && uri.path != "/stats") throw FileNotFoundException(uri.toString())
        val text = try {
            if (!BuildConfig.DEBUG) error("debug builds only")
            if (uri.path == "/stats") {
                (context!!.applicationContext as PocketnixApp).vm.debugStats()
            } else {
                val tab = uri.getQueryParameter("tab")?.let(::tabId)
                val lines = uri.getQueryParameter("lines")?.toIntOrNull() ?: DUMP_LINES
                onMain { (context!!.applicationContext as PocketnixApp).vm.debugDump(tab, lines) }.joinToString("\n")
            }
        } catch (e: Exception) {
            "error: ${e.message ?: e.javaClass.simpleName}"
        }
        val (read, write) = ParcelFileDescriptor.createPipe()
        // A pipe holds 64 KiB: the reader drains it while this writes.
        thread(name = "control-dump", isDaemon = true) {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write("$text\n".toByteArray()) } }
                .onFailure { Log.w(TAG, "dump: ${it.message}") }
        }
        return read
    }

    private fun <T> onMain(block: () -> T): T = runBlocking { withContext(Dispatchers.Main) { block() } }

    private fun tabId(arg: String) = arg.toIntOrNull() ?: error("not a tab id: $arg")

    /**
     * Answers [build]'s menu, walked by the `label<n>` extras: the page reached
     * as `entries`, or nothing once an action ran.
     */
    private fun menu(out: Bundle, extras: Bundle?, build: () -> List<MenuAction>) {
        val labels = generateSequence(0) { it + 1 }.map { extras?.getString("label$it") }.takeWhile { it != null }.filterNotNull().toList()
        val entries = onMain { walk(build(), labels) }
        if (entries != null) out.putString("entries", encode(entries.map { "${peerText(it.label, Int.MAX_VALUE)}\t${if (it.enabled) "enabled" else "disabled"}" }))
    }

    /** Waits until allowed guest [port]'s phone port listens; throws when it went back to an offer, or in [OFFER_TIMEOUT_MS]. */
    private fun awaitForward(vm: Vm, port: Int) {
        val forward = vm.features.requireFeature<ForwardFeature>()
        val deadline = System.currentTimeMillis() + OFFER_TIMEOUT_MS
        while (true) {
            val o = forward.offers.value.offers[port]
            if (o?.state != ForwardOffers.State.ALLOWED) error(o?.failure ?: "guest port $port is no longer allowed")
            if (forward.listeningForwards().any { it.guestPort == port && it.hostPort == o.phonePort }) return
            if (System.currentTimeMillis() > deadline) error("phone port ${o.phonePort} isn't listening after $OFFER_TIMEOUT_MS ms")
            Thread.sleep(OFFER_POLL_MS)
        }
    }

    private fun tab(vm: Vm, id: Int) = vm.features.requireFeature<TerminalFeature>().tabs.all().firstOrNull { it.id == id } ?: error("no tab $id")

    /**
     * Follows [labels] through [items] as the menu's pages do: returns the
     * entries of the page reached, or runs the action reached and returns null.
     */
    private fun walk(items: List<MenuAction>, labels: List<String>): List<MenuAction>? {
        var page = items
        for ((i, label) in labels.withIndex()) {
            val a = page.firstOrNull { it.label == label } ?: error("no entry '$label'")
            if (!a.enabled) error("'$label' is disabled")
            if (a.children.isEmpty()) {
                if (i != labels.lastIndex) error("'$label' is an action, not a page")
                a.run()
                return null
            }
            page = a.children
        }
        return page
    }

    private fun encode(lines: List<String>) = URLEncoder.encode(lines.joinToString("\n"), "UTF-8")

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val TAG = "ControlProvider"
        const val DUMP_LINES = 40
        const val TAB_TIMEOUT_MS = 60_000L
        const val SELECT_TIMEOUT_MS = 10_000L
        const val OFFER_TIMEOUT_MS = 5_000L
        const val OFFER_POLL_MS = 50L

        // The ⋮ entries that act without the screen: the others open a dialog or ask first.
        val SCRIPTABLE_MENU = setOf(MENU_REOPEN_ENDED, MENU_MOVE_OUT, MENU_DESKTOP)
    }
}
