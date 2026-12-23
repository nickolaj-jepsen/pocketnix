package dev.nickolaj.pocketnix.gui

import android.graphics.Rect
import android.graphics.Region
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.util.Log
import android.view.SurfaceControl
import dev.nickolaj.pocketnix.core.guard
import java.time.Duration
import java.util.function.Consumer

/** Tells [drawn], once, that the first transaction with a picture in it is on screen. */
internal class FirstPicture(private val drawn: () -> Unit) {
    private var put = false
    private var told = false

    /** The transaction being built has a picture. */
    fun put() {
        put = true
    }

    /** The transaction is about to be applied: [onCommitted] adds a listener to it, if it's the first with a picture. */
    fun sent(onCommitted: (SurfaceControl.TransactionCommittedListener) -> Unit) {
        if (!put || told) return
        told = true
        onCommitted { drawn() }
    }
}

/**
 * One window on screen: a root layer under the window's SurfaceView, and a
 * child layer per guest surface, fed from a few HardwareBuffers each, or a
 * decoder's pictures while the surface is in video.
 * Exists while the window's surface does. Every method runs under the
 * session's lock; [onReleased] reaches it from SurfaceFlinger's threads.
 */
internal class WindowRenderer(
    val parent: SurfaceControl,
    private val window: Int,
    private val lock: Any,
    /** The window's commits up to a seq are on screen. */
    private val presented: (window: Int, seq: Int) -> Unit,
    /** A buffer came free while [behind]: render every surface again. */
    private val onReleased: (WindowRenderer) -> Unit,
    /** The window's first picture here is on screen; from SurfaceFlinger's threads too. */
    drawn: (WindowRenderer) -> Unit
) {
    private val first = FirstPicture { guard("window ${window.u}: drawn") { drawn(this) } }
    private val root = SurfaceControl.Builder().setName("gui-window-${window.u}").setParent(parent).build()
    private val layers = HashMap<Int, Layer>()
    private var destroyed = false

    /** Surfaces whose newest content waits for a free buffer. */
    private val starved = HashSet<Int>()

    /** The seq to acknowledge once no surface is starved. */
    private var deferred = 0

    /** When the oldest group [deferred] covers was received; 0 for unknown. */
    private var deferredReceived = 0L

    /** Bumped by [forgetAcks]; an ack committed under an older one is dropped. */
    private var epoch = 0

    /** Whether a surface shows older content than it has, for want of a buffer. */
    val behind: Boolean get() = starved.isNotEmpty()

    private class Layer(val sc: SurfaceControl) {
        val slots = ArrayList<Slot>()

        /** The content version its current buffer shows; 0 for none. */
        var shown = 0L

        /** Shows a decoder's pictures, in their dataspace, rather than [slots]. */
        var video = false
    }

    private class Slot(val buffer: HardwareBuffer) {
        /** The content version it holds; 0 for none. */
        var serial = 0L
        var busy = false
        var fence: SyncFence? = null
        var stale = false

        /** Frees it now, or once SurfaceFlinger releases it. */
        fun discard() {
            if (busy) {
                stale = true
                return
            }
            fence?.close()
            fence = null
            buffer.close()
        }
    }

    /** Sizes the root to the window's [width] × [height]. */
    fun resize(t: SurfaceControl.Transaction, width: Int, height: Int) {
        t.setCrop(root, Rect(0, 0, width, height))
        t.setVisibility(root, true)
    }

    /**
     * Puts [surfaces] (every surface of the window, or those a group
     * touched) into [t], and acknowledges [seq] once SurfaceFlinger has
     * committed it; 0 acknowledges nothing. While any surface of the window
     * is starved, nothing is acknowledged: an ack covers every surface.
     * [receivedNs] is when the group arrived, for [GuiStats]; 0 for unknown.
     */
    fun render(t: SurfaceControl.Transaction, surfaces: Collection<GuiState.Surface>, seq: Int, receivedNs: Long = 0L) {
        if (destroyed) return
        for (s in surfaces) if (update(t, s)) starved -= s.id else starved += s.id
        if (seq != 0) {
            deferred = seq
            if (deferredReceived == 0L) deferredReceived = receivedNs
        }
        first.sent { t.addTransactionCommittedListener(Runnable::run, it) }
        acknowledge(t)
    }

    /** Drops a surface's layer. */
    fun remove(t: SurfaceControl.Transaction, surface: Int) {
        starved -= surface
        val l = layers.remove(surface) ?: return
        t.reparent(l.sc, null)
        drop(l)
        // It may have been the one holding the window's ack back.
        if (!destroyed) acknowledge(t)
    }

    /** Drops the seq it holds back and the acks still on their way: seqs belong to a connection that ended. */
    fun forgetAcks() {
        deferred = 0
        deferredReceived = 0L
        epoch++
    }

    private fun acknowledge(t: SurfaceControl.Transaction) {
        val ack = deferred
        if (ack == 0 || starved.isNotEmpty()) return
        deferred = 0
        val received = deferredReceived
        deferredReceived = 0L
        val e = epoch
        // A change of its own, so the transaction is never empty and always reports its commit.
        t.setVisibility(root, true)
        val applied = System.nanoTime()
        t.addTransactionCommittedListener(Runnable::run) {
            val now = System.nanoTime()
            GuiStats.record("applyToCommitted", now - applied)
            if (received != 0L) {
                GuiStats.record("receivedToCommitted", now - received)
                GuiStats.shown(window, received)
            }
            synchronized(lock) { if (epoch == e) presented(window, ack) }
        }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        SurfaceControl.Transaction().reparent(root, null).apply()
        for (l in layers.values) drop(l)
        layers.clear()
        root.release()
    }

    /** Puts decoded picture [p] on surface [s]'s layer, placed as [s] is now. */
    fun showVideo(t: SurfaceControl.Transaction, s: GuiState.Surface, p: Picture) {
        val l = layer(s)
        toVideo(l, s)
        t.setBuffer(l.sc, p.buffer, p.fence) { fence -> p.release(fence) }
        t.setDataSpace(l.sc, Avc.DATASPACE)
        t.setOpaque(l.sc, true)
        place(t, l, s)
        first.put()
        first.sent { t.addTransactionCommittedListener(Runnable::run, it) }
    }

    private fun layer(s: GuiState.Surface): Layer = layers.getOrPut(s.id) { Layer(SurfaceControl.Builder().setName("gui-surface-${s.id.u}").setParent(root).build()) }

    /** [l] shows pictures from here on: the buffers its pixels needed go, the one on screen once its picture replaces it. */
    private fun toVideo(l: Layer, s: GuiState.Surface) {
        l.shown = s.damage.serial
        if (l.video) return
        l.video = true
        for (slot in l.slots) slot.discard()
        l.slots.clear()
    }

    /** False when it couldn't show the surface's newest content for want of a buffer. */
    private fun update(t: SurfaceControl.Transaction, s: GuiState.Surface): Boolean {
        val pixels = s.content.pixels
        // In video there's no reference copy: what shows is the decoder's.
        if (s.content.video) {
            val l = layer(s)
            toVideo(l, s)
            place(t, l, s)
            return true
        }
        if (pixels == null) {
            layers[s.id]?.let { t.setVisibility(it.sc, false) }
            return true
        }
        val l = layer(s)
        if (l.video) {
            l.video = false
            l.shown = 0
            t.setDataSpace(l.sc, DataSpace.DATASPACE_UNKNOWN)
        }
        val current = s.damage.serial
        if (l.shown != current) {
            val slot = freeSlot(l, s.content) ?: return false.also { GuiStats.add("starved") }
            val copy = s.damage.since(slot.serial)
            slot.fence?.let {
                val waiting = System.nanoTime()
                // Released means SurfaceFlinger is done with it once this signals.
                if (!it.await(Duration.ofMillis(FENCE_WAIT_MS))) Log.w(TAG, "surface ${s.id.u}: release fence still pending")
                it.close()
                GuiStats.add("fenceWaitNs", System.nanoTime() - waiting)
            }
            slot.fence = null
            val copying = System.nanoTime()
            val err = GuiNative.copyRects(slot.buffer, pixels, s.content.width, copy, (copy?.size ?: 0) / 4)
            GuiStats.add("copyNs", System.nanoTime() - copying)
            GuiStats.add("copiedBytes", copiedBytes(copy, s.content.width, s.content.height))
            if (err != 0) {
                Log.w(TAG, "surface ${s.id.u}: copy into its buffer failed ($err)")
                return true
            }
            slot.serial = current
            slot.busy = true
            t.setBuffer(l.sc, slot.buffer, null, Consumer { fence -> released(slot, fence) })
            t.setDamageRegion(l.sc, region(s.damage.since(l.shown), s.content.width, s.content.height))
            t.setOpaque(l.sc, s.content.format == GuiWire.FORMAT_RGBX8888)
            l.shown = current
            first.put()
        }
        place(t, l, s)
        return true
    }

    /** Places [l] as [s]'s last commit says, and shows it. */
    private fun place(t: SurfaceControl.Transaction, l: Layer, s: GuiState.Surface) {
        val srcW = if (s.srcWidth > 0) s.srcWidth else s.content.width
        val srcH = if (s.srcHeight > 0) s.srcHeight else s.content.height
        val sx = if (s.dstWidth > 0) s.dstWidth.toFloat() / srcW else 1f
        val sy = if (s.dstHeight > 0) s.dstHeight.toFloat() / srcH else 1f
        t.setLayer(l.sc, s.z)
        t.setBufferTransform(l.sc, bufferTransform(s.transform))
        t.setCrop(l.sc, Rect(s.srcX, s.srcY, s.srcX + srcW, s.srcY + srcH))
        t.setScale(l.sc, sx, sy)
        // The crop doesn't move the layer: place the buffer so the crop's corner lands at (x, y).
        t.setPosition(l.sc, s.x - s.srcX * sx, s.y - s.srcY * sy)
        t.setVisibility(l.sc, true)
    }

    /** The bytes `copyRects` copies for [rects] (null: the whole buffer). */
    private fun copiedBytes(rects: IntArray?, width: Int, height: Int): Long {
        if (rects == null) return width.toLong() * height * 4
        var n = 0L
        for (i in 0 until rects.size / 4) n += rects[i * 4 + 2].toLong() * rects[i * 4 + 3] * 4
        return n
    }

    /** A free buffer of the content's size and format, the one needing the least copying; null when all are with SurfaceFlinger. */
    private fun freeSlot(l: Layer, c: SurfaceContent): Slot? {
        val it = l.slots.iterator()
        while (it.hasNext()) {
            val s = it.next()
            if (s.buffer.width != c.width || s.buffer.height != c.height || s.buffer.format != c.format) {
                it.remove()
                s.discard()
            }
        }
        l.slots.filter { !it.busy }.maxByOrNull { it.serial }?.let { return it }
        if (l.slots.size >= MAX_SLOTS) return null
        val b = HardwareBuffer.create(c.width, c.height, c.format, 1, USAGE)
        return Slot(b).also { l.slots += it }
    }

    private fun released(slot: Slot, fence: SyncFence) = guard("surface buffer release") {
        val retry = synchronized(lock) {
            if (slot.stale || destroyed) {
                fence.close()
                slot.buffer.close()
                return@guard
            }
            slot.fence?.close()
            slot.fence = fence
            slot.busy = false
            starved.isNotEmpty()
        }
        if (retry) onReleased(this)
    }

    private fun drop(l: Layer) {
        l.sc.release()
        for (s in l.slots) s.discard()
        l.slots.clear()
    }

    private companion object {
        const val TAG = "GuiRenderer"
        const val MAX_SLOTS = 3
        const val FENCE_WAIT_MS = 100L
        const val USAGE = HardwareBuffer.USAGE_CPU_WRITE_OFTEN or HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_COMPOSER_OVERLAY

        fun region(rects: IntArray?, width: Int, height: Int): Region {
            if (rects == null) return Region(0, 0, width, height)
            val r = Region()
            for (i in 0 until rects.size / 4) {
                r.op(rects[i * 4], rects[i * 4 + 1], rects[i * 4] + rects[i * 4 + 2], rects[i * 4 + 1] + rects[i * 4 + 3], Region.Op.UNION)
            }
            return r
        }

        /**
         * wl_output.transform (what the client applied) as the transform
         * SurfaceFlinger applies to show it: the inverse rotation.
         */
        fun bufferTransform(wl: Int): Int = when (wl) {
            1 -> SurfaceControl.BUFFER_TRANSFORM_ROTATE_90
            2 -> SurfaceControl.BUFFER_TRANSFORM_ROTATE_180
            3 -> SurfaceControl.BUFFER_TRANSFORM_ROTATE_270
            4 -> SurfaceControl.BUFFER_TRANSFORM_MIRROR_HORIZONTAL
            5 -> SurfaceControl.BUFFER_TRANSFORM_MIRROR_VERTICAL or SurfaceControl.BUFFER_TRANSFORM_ROTATE_90
            6 -> SurfaceControl.BUFFER_TRANSFORM_MIRROR_VERTICAL
            7 -> SurfaceControl.BUFFER_TRANSFORM_MIRROR_HORIZONTAL or SurfaceControl.BUFFER_TRANSFORM_ROTATE_90
            else -> SurfaceControl.BUFFER_TRANSFORM_IDENTITY
        }
    }
}
