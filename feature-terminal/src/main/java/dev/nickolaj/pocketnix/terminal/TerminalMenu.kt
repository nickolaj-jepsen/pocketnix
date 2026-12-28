package dev.nickolaj.pocketnix.terminal

import android.content.Context
import android.util.Log
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.MenuEntry
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.runSuspendCatching
import java.net.URI
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val PASTE = "Paste"
private const val OPEN_LINK = "Open link…"
private const val NO_LINKS = "No links"
private const val RESET_TERMINAL = "Reset terminal"
private const val RESET_AND_CLEAR = "Reset and clear"
const val PREVIOUS_PROMPT = "Previous prompt"
const val NEXT_PROMPT = "Next prompt"

// Guest output is untrusted: these bound the main-thread work and the menu a tab's text can cause.
// A longer plain URL isn't offered (browsers stop near this length too).
const val MAX_URL_CHARS = 2048

// Open link… shows only the newest this many, each label shortened to this.
const val MAX_LINKS = 50
const val MAX_LINK_LABEL = 80

/** What a tap on the terminal does. */
sealed interface TapAction {
    data class Open(val url: String) : TapAction

    data object Keyboard : TapAction
}

/**
 * A tap on an OSC 8 [hyperlink] opens it; any other tap brings up the
 * keyboard. With [mouseTracking] on the program already got the tap as a
 * click, so it opens nothing.
 */
fun tapAction(hyperlink: String?, mouseTracking: Boolean): TapAction = if (hyperlink != null && !mouseTracking) TapAction.Open(hyperlink) else TapAction.Keyboard

/** Where a link printed in a tab leads; guest output chooses it, so only these open. */
sealed interface LinkTarget {
    data class Web(val url: String) : LinkTarget

    /** A file on this guest, at the decoded absolute [path]. */
    data class GuestFile(val path: String) : LinkTarget

    /** A file on [host], another machine (a link printed over ssh). */
    data class OtherHost(val host: String) : LinkTarget

    /** A scheme Android could launch something with, or not a URL. */
    data class Refused(val scheme: String) : LinkTarget
}

/** Classifies [url] for opening; `file:` links are this guest's when their host is empty, `localhost` or [hostname]. */
fun classifyLink(url: String, hostname: String?): LinkTarget {
    val uri = runCatching { URI(url) }.getOrNull() ?: return LinkTarget.Refused("")
    return when (val scheme = uri.scheme?.lowercase().orEmpty()) {
        // Android matches schemes case-sensitively, so the launched URL carries the lowercased one.
        "http", "https" -> if (uri.isOpaque) LinkTarget.Refused(scheme) else LinkTarget.Web(scheme + url.substring(scheme.length))

        "file" -> {
            // The authority, not the host: java.net.URI leaves host null for names it can't parse (an underscore).
            val host = uri.rawAuthority.orEmpty()
            val path = uri.path
            when {
                path == null || !path.startsWith("/") -> LinkTarget.Refused(scheme)
                host.isEmpty() || host.equals("localhost", ignoreCase = true) || host.equals(hostname, ignoreCase = true) -> LinkTarget.GuestFile(path)
                else -> LinkTarget.OtherHost(host)
            }
        }

        else -> LinkTarget.Refused(scheme)
    }
}

/**
 * [url] pointed at the phone port of the listening TCP forward in [forwards]
 * whose guest port it names on `localhost` or `127.0.0.1`; unchanged without one.
 */
fun rewriteLocalhost(url: String, forwards: List<Forward>): String {
    val uri = runCatching { URI(url) }.getOrNull() ?: return url
    val port = localhostPort(uri) ?: return url
    val f = forwards.firstOrNull { !it.udp && it.guestPort == port } ?: return url
    if (f.hostPort == port) return url
    val authority = (uri.rawUserInfo?.let { "$it@" } ?: "") + uri.host + ":" + f.hostPort
    return "${uri.scheme}://$authority${uri.rawPath.orEmpty()}" +
        (uri.rawQuery?.let { "?$it" } ?: "") + (uri.rawFragment?.let { "#$it" } ?: "")
}

// The guest port a web link names on `localhost` or `127.0.0.1`, or null.
private fun localhostPort(uri: URI): Int? {
    val host = uri.host?.lowercase() ?: return null
    if (host != "localhost" && host != "127.0.0.1") return null
    if (uri.port != -1) return uri.port
    return when (uri.scheme?.lowercase()) {
        "http" -> 80
        "https" -> 443
        else -> null
    }
}

/** How a web link opens. */
sealed interface WebOpen {
    data class Now(val url: String) : WebOpen

    /** Allow guest [port]'s offer, as a tap on a link to it is consent, then open [url] through its forward ([rewriteLocalhost]). */
    data class AllowThenOpen(val port: Int, val url: String) : WebOpen
}

/**
 * How web link [url] opens: through a [listening] forward of the guest port
 * it names on localhost, or, with none and that port in the [offerable]
 * listener snapshot, once a session forward for it is allowed. Any other
 * link opens unchanged.
 */
fun webOpen(url: String, listening: List<Forward>, offerable: Set<Int>): WebOpen {
    val port = runCatching { URI(url) }.getOrNull()?.let(::localhostPort) ?: return WebOpen.Now(url)
    if (listening.none { !it.udp && it.guestPort == port } && port in offerable) return WebOpen.AllowThenOpen(port, url)
    return WebOpen.Now(rewriteLocalhost(url, listening))
}

/** One row of a terminal buffer, and whether it wraps into the next. */
class BufferRow(val text: String, val wraps: Boolean)

/** A link and the cell it starts at: row 0 is the screen's first, scrollback's are negative. */
data class LinkAt(val url: String, val row: Int, val col: Int)

// Up to a character URLs never hold unescaped (RFC 3986), such as the backslash of a printf escape.
// Unbounded, so a run longer than MAX_URL_CHARS is dropped whole, not offered from its middle.
private val URL = Regex("""(?:https?|file)://[^\s<>"'`{}|\\^]+""")

/** The plain-text URLs in [rows], the buffer's rows from [firstRow] on, with wrapped rows read as one line. */
fun plainLinks(rows: List<BufferRow>, firstRow: Int): List<LinkAt> {
    val out = mutableListOf<LinkAt>()
    var i = 0
    while (i < rows.size) {
        val start = i
        val line = StringBuilder()
        val offsets = mutableListOf<Int>()
        while (true) {
            offsets += line.length
            line.append(rows[i].text)
            if (!rows[i].wraps || i == rows.lastIndex) break
            i++
        }
        i++
        for (m in URL.findAll(line)) {
            if (m.value.length > MAX_URL_CHARS) continue
            val url = trimUrl(m.value)
            if (url.endsWith("//")) continue
            // The row the match starts in: the last whose offset is at or before it.
            val k = offsets.binarySearch(m.range.first).let { if (it >= 0) it else -it - 2 }
            out += LinkAt(url, firstRow + start + k, m.range.first - offsets[k])
        }
    }
    return out
}

// Prose punctuation after a URL, and a closing bracket it didn't open; one pass, as guest output picks the length.
private fun trimUrl(s: String): String {
    var parens = s.count { it == '(' } - s.count { it == ')' }
    var brackets = s.count { it == '[' } - s.count { it == ']' }
    var end = s.length
    while (end > 0) {
        when (s[end - 1]) {
            '.', ',', ';', ':', '!', '?' -> {}
            ')' -> if (parens < 0) parens++ else break
            ']' -> if (brackets < 0) brackets++ else break
            else -> break
        }
        end--
    }
    return s.substring(0, end)
}

/**
 * The Open link… list: [links] newest (furthest down) first, each URL once,
 * at most [MAX_LINKS], leaving out any longer than [MAX_URL_CHARS].
 */
fun linkList(links: List<LinkAt>): List<String> = links.filter { it.url.length <= MAX_URL_CHARS }
    .sortedWith(compareByDescending<LinkAt> { it.row }.thenByDescending { it.col }).map { it.url }.distinct().take(MAX_LINKS)

/** [url] shortened in the middle to [MAX_LINK_LABEL] characters, for a menu entry. */
fun linkLabel(url: String): String = if (url.length <= MAX_LINK_LABEL) url else url.take(MAX_LINK_LABEL / 2) + "…" + url.takeLast(MAX_LINK_LABEL - MAX_LINK_LABEL / 2 - 1)

/** Paste: the phone's clipboard into the terminal, if it [can]. */
fun pasteEntry(can: Boolean, paste: () -> Unit) = MenuEntry(PASTE, PASTE, enabled = can) { guard("pasting") { paste() } }

/** Open link…, whose page has the [links] there are when it opens. */
fun linksEntry(links: () -> List<String>, open: (String) -> Unit) = MenuEntry(
    OPEN_LINK,
    OPEN_LINK,
    page = {
        links().map { url -> MenuEntry(url, linkLabel(url)) { guard("opening $url") { open(url) } } }
            .ifEmpty { listOf(MenuEntry(NO_LINKS, NO_LINKS, enabled = false)) }
    }
)

/** [TerminalModel.reset], which on some engines [erases] the text. */
fun resetEntry(erases: Boolean, reset: () -> Unit) = (if (erases) RESET_AND_CLEAR else RESET_TERMINAL).let { MenuEntry(it, it) { guard("resetting the terminal") { reset() } } }

/**
 * The terminal's context menu, of the entries above and, for an engine that offers it, [jumpToPrompt] by one prompt
 * back or on. Every action runs inside [guard]: a throw on the main thread would kill the app and the VM.
 */
fun terminalMenu(paste: MenuEntry, links: MenuEntry, reset: MenuEntry, jumpToPrompt: ((Int) -> Unit)? = null): List<MenuEntry> = buildList {
    add(paste)
    add(links)
    if (jumpToPrompt != null) {
        add(MenuEntry(PREVIOUS_PROMPT, PREVIOUS_PROMPT) { guard("jumping to the previous prompt") { jumpToPrompt(-1) } })
        add(MenuEntry(NEXT_PROMPT, NEXT_PROMPT) { guard("jumping to the next prompt") { jumpToPrompt(1) } })
    }
    add(reset)
}

/**
 * What a terminal that the person wants back waits for: [host], which is [connecting] or out of reach. One whose session
 * isn't [kept] isn't sure to come back with it: a VM that starts again gives a new shell to one terminal at most.
 */
internal fun waitsFor(host: String, connecting: Boolean, kept: Boolean): String = when {
    !kept -> "Waiting for $host."
    connecting -> "Connecting to $host. The terminal comes back with it."
    else -> "$host can't be reached. The terminal comes back once it can."
}

/** What the terminal's links and shares take from the app's other features. */
interface TerminalLinks {
    /** Opens web [url], offering only what's safe for a link. */
    fun openUrl(url: String)

    /** Opens the guest's document [path], offering only what's safe for a link. */
    fun openDocument(path: String)

    /** Shares [text], called [name] if it has to go as a file. */
    fun shareText(text: String, name: String)

    /** The forwards a localhost link may go through. */
    fun listening(): List<Forward>

    /** The guest ports a session forward may be allowed for. */
    fun offerable(): Set<Int>

    /** Allows a session forward of guest [port] and returns it once it listens, or throws. */
    suspend fun forward(port: Int): Forward
}

/** The terminal's link and share actions, on the main thread, where the model lives. */
class TerminalActions(
    private val context: Context,
    private val scope: CoroutineScope,
    private val control: ControlChannel,
    private val links: TerminalLinks,
    /** What the person calls the active guest. */
    private val hostName: () -> String = { TabSession.SOME_HOST }
) {
    /** How long the person gets to take something back: longer where Android's accessibility settings say so. */
    fun undoMs(): Long = context.getSystemService(AccessibilityManager::class.java)
        ?.getRecommendedTimeoutMillis(UNDO_MS, AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS)?.toLong() ?: UNDO_MS.toLong()

    /** Opens a link printed in a tab, if it is one Android may: see [classifyLink]. */
    fun open(url: String) = guard("opening $url") {
        when (val target = classifyLink(url, control.config.value?.hostname?.ifEmpty { null })) {
            is LinkTarget.Web -> when (val w = webOpen(target.url, links.listening(), links.offerable())) {
                is WebOpen.Now -> links.openUrl(w.url)

                is WebOpen.AllowThenOpen -> scope.launch {
                    val f = runSuspendCatching { links.forward(w.port) }
                        .onFailure { Log.w(TAG, "forwarding guest port ${w.port}: ${it.message}") }
                        .getOrElse {
                            toast("Can't open port ${w.port} of ${hostName()}: ${it.message}")
                            return@launch
                        }
                    guard("opening ${w.url}") { links.openUrl(rewriteLocalhost(w.url, listOf(f))) }
                }
            }

            is LinkTarget.GuestFile -> scope.launch {
                val rel = runSuspendCatching { resolve(target.path) }
                    .onFailure { Log.w(TAG, "resolving ${target.path}: ${it.message}") }
                    .getOrElse {
                        toast("Can't open ${target.path}: ${it.message}")
                        return@launch
                    }
                guard("opening ${target.path}") { links.openDocument(rel) }
            }

            is LinkTarget.OtherHost -> toast("$url is a file on ${target.host}, not on this machine")

            is LinkTarget.Refused -> toast("Not opening ${target.scheme.ifEmpty { "this" }} link")
        }
    }

    /**
     * [tab]'s Open link… list; inside a full-screen program, its screen's
     * links come first. It searches the whole scrollback. Empty when reading
     * the emulator fails.
     */
    fun links(tab: Tab): List<String> = guard("listing links", emptyList()) {
        val model = tab.model
        val screens = if (model.alternateScreen) listOf(TerminalModel.Screen.ACTIVE, TerminalModel.Screen.MAIN) else listOf(TerminalModel.Screen.MAIN)
        screens.flatMap { s -> linkList(plainLinks(model.rows(s), -model.scrollbackRows(s)) + model.hyperlinks(s)) }.distinct().take(MAX_LINKS)
    }

    /** Shares [text], which was selected in a terminal; nothing for a selection of blanks alone. */
    fun shareSelection(text: String) = guard("sharing the selection") { if (text.isNotBlank()) links.shareText(text, name = "selection") }

    /** Shares [tab]'s scrollback, the shell's even while a full-screen program shows. */
    fun shareTranscript(tab: Tab) = guard("sharing the transcript") {
        links.shareText(tab.model.transcript(TerminalModel.Screen.MAIN), name = "transcript")
    }

    // The agent's name for a guest path's document.
    private suspend fun resolve(path: String): String = control.call(JSONObject().put("type", Wire.TYPE_RESOLVE_PATH).put("path", path)).optString("path")

    /** Says what a terminal that the person wants back [waitsFor]. */
    fun waiting(connecting: Boolean, kept: Boolean) = guard("saying what the terminal waits for") { toast(waitsFor(hostName(), connecting, kept)) }

    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val TAG = "TerminalActions"
        const val UNDO_MS = 5_000
    }
}
