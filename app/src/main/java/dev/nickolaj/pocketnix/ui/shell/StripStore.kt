package dev.nickolaj.pocketnix.ui.shell

import android.util.Log
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowKind
import dev.nickolaj.pocketnix.core.WindowList
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.gui.GuiWindow
import dev.nickolaj.pocketnix.terminal.Tab
import dev.nickolaj.pocketnix.terminal.Tabs
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The active guest's [Strip], which outlives the activity that shows it. It has the windows of [sources], goes where
 * [Tabs.picks] point, keeps the tabs' selection on its own focus, and keeps each guest's order in a [StripFile].
 * Main thread only.
 */
class StripStore(
    private val scope: CoroutineScope,
    /** The main thread, but always later: a switch of guests is then seen once every feature has followed it. */
    private val posted: CoroutineDispatcher,
    private val sources: List<StateFlow<WindowList>>,
    private val guest: StateFlow<GuestRecord>,
    /** Where a guest's files are, by its id; null once it's removed. Any thread. */
    private val folder: (host: String) -> File?,
    private val tabs: Tabs,
    /** The guest windows for the strip now. */
    private val guiWindows: () -> List<GuiWindow>,
    private val saveDelayMs: Long = SAVE_DELAY_MS
) {
    private val _strip = MutableStateFlow(Strip(""))
    val strip: StateFlow<Strip> = _strip.asStateFlow()

    private val _entries = MutableStateFlow<Map<WindowKey, WindowEntry>>(emptyMap())

    /** Every window that has a key in [strip], and at times one that is on its way in or out. */
    val entries: StateFlow<Map<WindowKey, WindowEntry>> = _entries.asStateFlow()

    private var running = false

    /** Sent before the strip was loaded, which would forget them. */
    private val early = ArrayList<StripEvent>()

    /** What [strip] last took of each of [sources]. */
    private val taken = arrayOfNulls<WindowList>(sources.size)

    /** The [dev.nickolaj.pocketnix.terminal.Pick.seq] last seen to. */
    private var picked = tabs.picks.value?.seq ?: 0

    /** A window the person picked before it was here: the strip forgets its own wish for another's. */
    private var awaited: Wish? = null

    /** The order as it was last handed to [unsaved], or read. */
    private var kept = SavedStrip()

    private class Unsaved(val host: String, val dir: File, val strip: SavedStrip)

    private val unsaved = AtomicReference<Unsaved?>()

    /** Held over a write, with what it writes taken inside it, so that who has it next finds the file up to date. */
    private val file = Any()
    private var saving: Job? = null

    init {
        scope.launch(posted) {
            guard("starting the strip", ::start)
            for (f in sources + listOf(guest, tabs.picks, tabs.selected, tabs.selectedWindow)) launch { f.collect { guard("the strip") { update() } } }
        }
    }

    /** Changes [strip] by [e]. */
    fun send(e: StripEvent) {
        guard("the strip") { if (running) update(e) else early += e }
    }

    /** Takes what the lists and picks have by now, which otherwise comes a moment later. */
    fun catchUp() {
        guard("the strip") { if (running) update() }
    }

    /** Writes an order that isn't saved yet, before it returns. */
    fun flush() {
        guard("saving the strip") { write() }
    }

    private fun start() {
        load()
        running = true
        early.forEach(::change)
        early.clear()
        update()
    }

    private fun update(e: StripEvent? = null) {
        // Before what's still to be taken, which would move the strip out of the hand that just took hold of it.
        if (e == StripEvent.Held) change(e)
        if (guest.value.id != _strip.value.host) load()
        take()
        takePick()
        if (e != null && e != StripEvent.Held) change(e)
        follow()
        save()
    }

    private fun change(e: StripEvent) {
        _strip.value = _strip.value.reduce(e)
    }

    /** Starts over with the active guest's strip. */
    private fun load() {
        flush()
        val host = guest.value.id
        val saved = folder(host)?.let { StripFile(it).read() }
        change(StripEvent.Load(host, saved))
        taken.fill(null)
        _entries.value = emptyMap()
        awaited = null
        kept = _strip.value.saved()
    }

    /** Takes the lists that changed. */
    private fun take() {
        val host = _strip.value.host
        val new = sources.mapIndexedNotNull { i, source -> source.value.takeIf { it.host == host && it !== taken[i] }?.also { taken[i] = it } }
        if (new.isEmpty()) return
        _entries.value += entriesOf(new)
        for (list in new) change(list.event())
        _entries.value = entriesOf(taken.filterNotNull())
        val w = awaited ?: return
        if (_strip.value.columnOf(w.key) == null) return
        awaited = null
        // The person's move was counted when they picked it.
        if (w.moves == _strip.value.moves) change(StripEvent.Go(Target.Window(w.key), By.GUEST))
    }

    private fun entriesOf(lists: List<WindowList>) = lists.flatMap { l -> l.entries.filter { it.key.host == l.host && it.key.kind in l.kinds } }.distinctBy { it.key }.associateBy { it.key }

    private fun takePick() {
        val pick = tabs.picks.value?.takeIf { it.seq != picked } ?: return
        picked = pick.seq
        val key = when (val id = pick.tab) {
            null -> guiWindows().firstOrNull { it.id == pick.window }?.key
            else -> tabs.all().firstOrNull { it.id == id }?.let(::keyOf)
        }
        if (key?.host != _strip.value.host) return
        change(StripEvent.Go(Target.Window(key), if (pick.byGuest) By.GUEST else By.USER))
        if (!pick.byGuest) awaited = Wish(key, _strip.value.moves).takeIf { _strip.value.columnOf(key) == null }
    }

    /** The terminals' feature makes its windows' keys the same way. The console has no session, so no guest of its own. */
    private fun keyOf(tab: Tab): WindowKey {
        val host = tab.host.ifEmpty { guest.value.id }
        return if (tab.kind == Tab.Kind.Console) WindowKey(host, WindowKind.CONSOLE, "console") else WindowKey(host, WindowKind.TERMINAL, "${tab.id}")
    }

    private fun tabOf(key: WindowKey): Tab? = tabs.all().firstOrNull { keyOf(it) == key }

    /** Keeps the tabs' selection, which moves by itself when a tab opens or closes, on the strip's focus. */
    private fun follow() {
        val focused = _strip.value.focusedKey
        val tab = focused?.let(::tabOf)?.id
        val window = guiWindows().firstOrNull { it.key == focused }?.id ?: 0
        if (tabs.selected.value != (tab ?: Tabs.NO_TAB) || tabs.selectedWindow.value != window) tabs.follow(tab, window)
    }

    private fun save() {
        val s = _strip.value
        val now = s.saved()
        if (now == kept) return
        kept = now
        unsaved.set(Unsaved(s.host, folder(s.host) ?: return, now))
        if (saving?.isActive == true) return
        saving = scope.launch(posted) {
            do {
                delay(saveDelayMs)
                val next = unsaved.get()
                val written = withContext(Dispatchers.IO) { write() }
                // A guest removed during the write would have files again.
                if (next != null && folder(next.host) == null) StripFile(next.dir).delete()
            } while (written && unsaved.get() != null)
        }
    }

    /** Writes what's [unsaved], if anything; false when it can't, which leaves it for the next time. Any thread. */
    private fun write(): Boolean = synchronized(file) {
        val u = unsaved.getAndSet(null) ?: return true
        if (folder(u.host) == null) return true
        try {
            StripFile(u.dir).write(u.strip)
            true
        } catch (e: IOException) {
            Log.w(TAG, "saving the strip of ${u.host}: ${e.message}")
            unsaved.compareAndSet(null, u)
            false
        }
    }

    private companion object {
        const val TAG = "StripStore"
        const val SAVE_DELAY_MS = 1_000L
    }
}
