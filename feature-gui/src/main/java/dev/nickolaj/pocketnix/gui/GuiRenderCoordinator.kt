package dev.nickolaj.pocketnix.gui

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import android.view.SurfaceControl
import dev.nickolaj.pocketnix.core.guard
import java.util.concurrent.Executors

/**
 * Owns the GUI render thread, commit unpacking/hashing, frame hints, video decoding coordinator, and still capture.
 * Shares [lock] with [GuiSession] and [GuiState].
 */
internal class GuiRenderCoordinator(
    app: Context,
    private val lock: Any,
    private val state: GuiState,
    private val decoders: SurfaceDecoders,
    private val unpackerProvider: () -> Unpacker,
    private val stillCanvas: (Int, Int) -> StillCanvas,
    private val send: (ByteArray) -> Unit,
    private val frameNs: () -> Long,
    private val rendererOf: (Int) -> WindowRenderer?,
    private val windowIdOfRenderer: (WindowRenderer) -> Int?,
    private val isWindowHostBound: (Int, WindowHost) -> Boolean,
    private val onMain: (String, () -> Unit) -> Unit
) {
    private val unpacker by lazy(unpackerProvider)
    val video: WindowVideo = WindowVideo(decoders, send, ::showVideo)
    val hints = FrameHints(app)

    // Draws outside the link's thread: a window's first frame, and frames that waited for a buffer.
    private val renderThread = Executors.newSingleThreadExecutor { r -> Thread(r, "gui-render").apply { isDaemon = true } }

    @Volatile var hashesOk = 0L
        private set

    @Volatile var hashesBad = 0L
        private set

    init {
        state.onHash = { surface, seq, expected, actual ->
            if (expected == actual) {
                hashesOk++
            } else {
                hashesBad++
                Log.e(TAG, "hash mismatch surface=${surface.u} seq=${seq.u}: compositor %016x, app %016x".format(expected, actual))
            }
        }
    }

    fun applyGroup(msg: GuiMessage.Group) {
        val start = System.nanoTime()
        // Decoding is the slow part, and needs no state: keep it out of the lock.
        val g = GuiMessage.Group(msg.commits.map { c -> c.unpacked(unpacker) { send(Gui.released(it)) } })
        val unpacked = System.nanoTime()
        val epochs = synchronized(lock) {
            val locked = System.nanoTime()
            state.apply(g)
            val applied = System.nanoTime()
            render(g, start)
            GuiStats.add("lockWaitNs", locked - unpacked)
            GuiStats.add("applyNs", applied - locked)
            GuiStats.add("renderNs", System.nanoTime() - applied)
            g.commits.map { state.surfaces[it.surface]?.content?.videoEpoch ?: 0L }
        }
        // Once the state has checked them, and outside the lock, which a buffer's release takes.
        for ((i, c) in g.commits.withIndex()) video.applied(c, epochs[i])
        val work = System.nanoTime() - start
        GuiStats.add("groups")
        GuiStats.add("commits", msg.commits.size.toLong())
        GuiStats.add("decodeNs", unpacked - start)
        GuiStats.add("wireBytes", msg.commits.sumOf { it.data.size.toLong() })
        GuiStats.add("pixelBytes", msg.commits.filter { it.buffer && !it.video }.sumOf { it.pixelBytes })
        countEncodings(msg.commits)
        GuiStats.record("groupWork", work)
        hints.report(work, frameNs(), unpacker.helpers())
    }

    /** Under [lock]: one group, received at [receivedNs], into one transaction, acknowledged per window once shown. */
    private fun render(group: GuiMessage.Group, receivedNs: Long) {
        var t: SurfaceControl.Transaction? = null
        for (window in group.commits.map { it.window }.distinct()) {
            val r = rendererOf(window) ?: continue
            val tx = t ?: SurfaceControl.Transaction().also { t = it }
            val surfaces = group.commits.filter { it.window == window }.mapNotNull { state.surfaces[it.surface] }
            // A renderer failing is no reason to drop the connection, and so every window's content.
            guard("window ${window.u}: render") { r.render(tx, surfaces, state.windows[window]?.lastSeq ?: 0, receivedNs) }
        }
        t?.apply()
    }

    /** On a decoder's thread: [p] shows on [surface]'s layer, if it's still the surface's picture at [epoch] from [decoder]. */
    private fun showVideo(surface: Int, epoch: Long, decoder: Long, p: Picture) = guard("surface ${surface.u}: picture") {
        var taken = false
        try {
            taken = showTaken(surface, epoch, decoder, p)
        } finally {
            // A transaction that took the picture gives it back itself.
            if (!taken) p.release(null)
        }
    }

    private fun showTaken(surface: Int, epoch: Long, decoder: Long, p: Picture): Boolean = synchronized(lock) {
        // The state applies a commit before its decoder changes: the size tells a picture of the one before.
        val s = state.surfaces[surface]?.takeIf {
            it.content.video && it.content.videoEpoch == epoch && video.shows(surface, decoder, it.content.width, it.content.height)
        }
        val r = s?.let { rendererOf(it.window) }
        if (s == null || r == null) return@synchronized false
        val t = SurfaceControl.Transaction()
        r.showVideo(t, s, p)
        t.apply()
        true
    }

    /** Draws every surface of the window [r] shows, on the render thread. */
    fun redraw(r: WindowRenderer, first: Boolean) = renderThread.execute {
        guard("redraw") {
            synchronized(lock) {
                val windowId = windowIdOfRenderer(r) ?: return@guard
                if (!first && !r.behind) return@guard
                val t = SurfaceControl.Transaction()
                r.render(t, state.surfaces.values.filter { it.window == windowId }, if (first) state.windows[windowId]?.lastSeq ?: 0 else 0)
                t.apply()
            }
        }
    }

    fun still(h: WindowHost, scale: Float, done: (Bitmap?) -> Unit) {
        val id = h.windowId
        val asked = isWindowHostBound(id, h) && guard("window ${id.u}: still", false) {
            renderThread.execute {
                val picture = guard("window ${id.u}: still", null) {
                    synchronized(lock) { stillOf(id, scale) }?.let { s ->
                        try {
                            s.draw(stillCanvas)
                        } finally {
                            synchronized(lock) { s.giveBack() }
                        }
                    }
                }
                onMain("window ${id.u}: still") { done(picture) }
            }
            true
        }
        if (!asked) done(null)
    }

    /** Under [lock], as giving it back is. */
    fun stillOf(id: Int, scale: Float): Still? {
        val t = state.windows[id]?.toplevel ?: return null
        return Still.of(t.width, t.height, state.surfaces.values.filter { it.window == id }, scale)
    }

    private fun countEncodings(commits: List<Commit>) {
        var raw = 0L
        var zstd = 0L
        var pages = 0L
        var h264 = 0L
        for (c in commits) {
            if (!c.buffer) continue
            when (c.encoding) {
                GuiWire.ENCODING_VIDEO -> h264++
                GuiWire.ENCODING_PAGES -> pages++
                GuiWire.ENCODING_ZSTD -> zstd++
                else -> raw++
            }
        }
        if (raw > 0) GuiStats.add("rawCommits", raw)
        if (zstd > 0) GuiStats.add("zstdCommits", zstd)
        if (pages > 0) GuiStats.add("pagesCommits", pages)
        if (h264 > 0) GuiStats.add("videoCommits", h264)
    }

    fun shutdown() {
        renderThread.shutdownNow()
    }

    private companion object {
        const val TAG = "GuiRenderCoordinator"
    }
}
