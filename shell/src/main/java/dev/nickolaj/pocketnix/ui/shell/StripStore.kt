package dev.nickolaj.pocketnix.ui.shell

import android.util.Log
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.WindowEntry
import dev.nickolaj.pocketnix.core.WindowFocusRequest
import dev.nickolaj.pocketnix.core.WindowKey
import dev.nickolaj.pocketnix.core.WindowList
import dev.nickolaj.pocketnix.core.guard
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The active guest's [Strip], which outlives the activity that shows it. It has the windows of [sources], follows
 * [focusRequests], reports focus changes via [onFocused], and keeps each guest's order in a [StripFile].
 * Main thread only.
 */
class StripStore(
    private val scope: CoroutineScope,
    /** The main thread, but always later: a switch of guests is then seen once every feature has followed it. */
    private val posted: CoroutineDispatcher,
    private val sources: List<StateFlow<WindowList>>,
    private val focusRequests: List<StateFlow<WindowFocusRequest?>>,
    private val guest: StateFlow<GuestRecord>,
    /** Where a guest's files are, by its id; null once it's removed. Any thread. */
    private val folder: (host: String) -> File?,
    private val onFocused: (WindowKey?) -> Unit = {},
    private val saveDelayMs: Long = SAVE_DELAY_MS
) {
    /** The guest's id, which [strip] has only once it's loaded. */
    val host: String get() = guest.value.id

    private val _strip = MutableStateFlow(Strip(""))
    val strip: StateFlow<Strip> = _strip.asStateFlow()

    private val _entries = MutableStateFlow<Map<WindowKey, WindowEntry>>(emptyMap())

    /** Every window that has a key in [strip], and at times one that is on its way in or out. */
    val entries: StateFlow<Map<WindowKey, WindowEntry>> = _entries.asStateFlow()

    private val _userFocusSeq = MutableStateFlow(0L)

    /** Bumped when a user-initiated [WindowFocusRequest] is consumed, so the shell can close the overview. */
    val userFocusSeq: StateFlow<Long> = _userFocusSeq.asStateFlow()

    private var running = false

    /** Sent before the strip was loaded, which would forget them. */
    private val early = ArrayList<StripEvent>()

    /** What [strip] last took of each of [sources]. */
    private val taken = arrayOfNulls<WindowList>(sources.size)

    /** The [WindowFocusRequest.seq] last seen on each of [focusRequests]. */
    private val seenRequests = LongArray(focusRequests.size) { i -> focusRequests[i].value?.seq ?: 0L }

    /** The focused window last reported to [onFocused]. */
    private var lastFocused: WindowKey? = null

    /** A window the person picked before it was here: the strip forgets its own wish for another's. */
    private var awaited: Wish? = null

    /** The window the person is about to type in, until the strip has landed on it or they move on. */
    private var typesIn: Wish? = null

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
            for (f in sources + focusRequests + listOf(guest)) launch { f.collect { guard("the strip") { update() } } }
        }
    }

    /** Changes [strip] by [e]. */
    fun send(e: StripEvent) {
        guard("the strip") { if (running) update(e) else early += e }
    }

    /** The strip rests on [at] at full size: [StripEvent.Landed]. Whether the person asked for what's there to type in it, once for each time. */
    fun landed(at: Focus): Boolean {
        send(StripEvent.Landed(at))
        val w = typesIn ?: return false
        val here = w.key == _strip.value.keyAt(at)
        if (here || w.moves != _strip.value.moves) typesIn = null
        return here && w.moves == _strip.value.moves
    }

    /** Takes what the lists and focus requests have by now, which otherwise comes a moment later. */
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
        takeFocusRequests()
        if (e != null && e != StripEvent.Held) change(e)
        reportFocus()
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
        typesIn = null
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

    private fun takeFocusRequests() {
        for (i in focusRequests.indices) {
            val req = focusRequests[i].value ?: continue
            if (req.seq == seenRequests[i]) continue
            seenRequests[i] = req.seq
            if (req.key.host != _strip.value.host) continue
            if (req.fromLauncher && _strip.value.focus != Focus.Launcher) continue
            // Whoever works a window on a monitor from its page here keeps the keys.
            val stays = req.byGuest && _strip.value.focusedKey?.let(_entries.value::get)?.onMonitor == true
            change(if (stays) StripEvent.Mark(req.key) else StripEvent.Go(Target.Window(req.key), if (req.byGuest) By.GUEST else By.USER))
            if (!req.byGuest) {
                awaited = Wish(req.key, _strip.value.moves).takeIf { _strip.value.columnOf(req.key) == null }
                typesIn = Wish(req.key, _strip.value.moves).takeIf { req.types }
                _userFocusSeq.update { it + 1 }
            }
        }
    }

    private fun reportFocus() {
        val focused = _strip.value.focusedKey
        if (focused != lastFocused) {
            lastFocused = focused
            onFocused(focused)
        }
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
