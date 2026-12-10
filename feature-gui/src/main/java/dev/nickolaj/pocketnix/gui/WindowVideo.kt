package dev.nickolaj.pocketnix.gui

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
import android.hardware.SyncFence
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import dev.nickolaj.pocketnix.core.guard
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** What the H.264 decoders of both backends share. */
internal object Avc {
    // The stream's matrix and range, but sRGB's transfer: the pixels were sRGB before a matrix alone converted them, and
    // SMPTE 170M's would have the compositor lift mid-greys (128 shows as 141).
    val DATASPACE = DataSpace.pack(DataSpace.STANDARD_BT601_525, DataSpace.TRANSFER_SRGB, DataSpace.RANGE_LIMITED)

    fun format(width: Int, height: Int): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        // Realtime; the desktop has no frame rate of its own, and this asks for no less than a display's.
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
        // A keyframe of noise is near the raw size, past what the codec assumes from the format.
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height * 3 / 2)
    }

    /** The decoder for [format]; a hardware one first, as `findDecoderForFormat` has them. */
    fun pick(format: MediaFormat): String = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format) ?: error("no decoder for $format")

    /** How many instances of the decoder [pick] chooses can run at once; 0 when there's none. */
    fun maxInstances(): Int = runCatching {
        val name = pick(format(PROBE_WIDTH, PROBE_HEIGHT))
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first { it.name == name }
            .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).maxSupportedInstances
    }.getOrDefault(0)

    private const val PROBE_WIDTH = 1920
    private const val PROBE_HEIGHT = 1080
}

/** A decoded picture: [buffer] may show once [fence] signals, and goes back through [release]. */
internal interface Picture {
    val buffer: HardwareBuffer
    val fence: SyncFence?

    /** Gives it back to its decoder once [released] signals: null when nothing showed it. */
    fun release(released: SyncFence?)
}

/** One surface's H.264 decoder. No call blocks on the codec. */
internal interface SurfaceDecoder {
    /** Queues commit [seq]'s [unit], which has passed [H264Unit]; false, taking nothing, when the decoder holds a [UnitBacklog]'s most. */
    fun queue(seq: Int, unit: ByteArray): Boolean

    fun release()
}

/** Makes [SurfaceDecoder]s: the seam per-window video's tests fake. */
internal interface SurfaceDecoders {
    /** How many decoders the platform runs at once; 0 for none. */
    val maxInstances: Int

    /**
     * A decoder for pictures of [width] × [height], even sides, that hands
     * [show] each picture and calls [died] at most once, both from its own
     * thread. Throws when none can be made.
     */
    fun create(width: Int, height: Int, show: (Picture) -> Unit, died: (String) -> Unit): SurfaceDecoder
}

/**
 * The decoders of the surfaces in video (gui-protocol.md, Video commits), at
 * most [limit] at once and [MAX_DECODED_PIXELS] between them. A surface it
 * can't decode (past either, a decoder that can't be made, falls behind or
 * dies, a `transform`) goes back to pixels through `video-pixels` and stays
 * there until it's forgotten or the connection ends, as the app sends no
 * `video-resume`. Its VIDEO commits are dropped, as they crossed the request.
 * Takes commits after [GuiState] has applied them: a unit that reaches a
 * decoder is one of a surface the state knows. Call it and [open] on the
 * link's thread; [reset] and [close] from any. Closed, or from another thread
 * than its opener's, it takes nothing and makes no decoder, as a link's thread
 * may still be inside a message when its session stops, or after the next
 * link connected. Never holds the session's lock.
 */
internal class WindowVideo(
    private val decoders: SurfaceDecoders,
    private val send: (ByteArray) -> Unit,
    /**
     * A picture for [surface] from [decoder], decoded since it entered video
     * at [epoch] ([SurfaceContent.videoEpoch]); it may show while [shows] says so.
     */
    private val show: (surface: Int, epoch: Long, decoder: Long, Picture) -> Unit
) {
    /** What the hello offers: how many surfaces decode at once. */
    val limit: Int by lazy { minOf(MAX_DECODERS, decoders.maxInstances).coerceAtLeast(0) }

    private class Live(val id: Long, val width: Int, val height: Int) {
        lateinit var decoder: SurfaceDecoder
    }

    // Changed under this object's lock; [shows] reads it without.
    private val live = ConcurrentHashMap<Int, Live>()
    private var lastId = 0L

    // Asked for pixels: their VIDEO commits never reach a decoder.
    private val refused = HashSet<Int>()

    // Of those, the ones whose pixels haven't come since.
    private val waiting = HashSet<Int>()

    // Under this object's lock.
    private var open = true

    // Under this object's lock. The thread that opened this, the only one taken from: a link's thread
    // that a stop found inside a message outlives its connection. Null until a first [open].
    private var opener: Thread? = null

    /** Commit [c], applied, which left its surface's content at [epoch]. */
    fun applied(c: Commit, epoch: Long) {
        val stale = ArrayList<Live>(1)
        try {
            synchronized(this) { if (open && (opener == null || opener === Thread.currentThread())) take(c, epoch, stale) }
        } finally {
            for (l in stale) l.decoder.release()
        }
    }

    private fun take(c: Commit, epoch: Long, stale: MutableList<Live>) {
        val s = c.surface
        if (!c.video) {
            if (c.buffer || c.hidden) live.remove(s)?.let(stale::add)
            if (c.buffer) waiting -= s
            return
        }
        if (s in refused) {
            dropped()
            // The compositor may have sent this before it read the request: a pixel commit can't be told from one it chose.
            if (c.full && waiting.add(s)) answer(s)
            return
        }
        // A transformed decoder buffer would turn its alignment padding into the picture.
        if (c.transform != 0) {
            live.remove(s)?.let(stale::add)
            return fallBack(s)
        }
        var l = live[s]
        if (c.full) {
            val w = even(c.width)
            val h = even(c.height)
            if (l != null && (l.width != w || l.height != h)) {
                live.remove(s)
                // Before the next is made, which the hardware's instance cap may count it against.
                l.decoder.release()
                l = null
            }
            if (l == null) l = start(s, w, h, epoch) ?: return fallBack(s)
        }
        // Its decoder was lost without a request for pixels.
        if (l == null) return fallBack(s)
        if (!l.decoder.queue(c.seq, c.data)) {
            Log.w(TAG, "surface ${s.u}: its decoder fell behind")
            live.remove(s)
            stale += l
            fallBack(s)
        }
    }

    private fun start(surface: Int, width: Int, height: Int, epoch: Long): Live? {
        if (live.size >= limit) return null
        val pixels = width.toLong() * height
        if (live.values.sumOf { it.width.toLong() * it.height } + pixels > MAX_DECODED_PIXELS) return null
        val l = Live(++lastId, width, height)
        l.decoder = try {
            decoders.create(width, height, { picture(surface, epoch, l, it) }, { why -> died(surface, l, why) })
        } catch (e: Throwable) {
            // Whatever it throws, the link's thread must outlive it: an app crash is a hard power-off of the guest.
            Log.w(TAG, "surface ${surface.u}: no decoder", e)
            return null
        }
        live[surface] = l
        return l
    }

    private fun picture(surface: Int, epoch: Long, l: Live, p: Picture) {
        if (live[surface] === l) show(surface, epoch, l.id, p) else p.release(null)
    }

    /** Whether [decoder] is still [surface]'s, and decodes its [width] × [height]: call it as its picture shows. */
    fun shows(surface: Int, decoder: Long, width: Int, height: Int): Boolean = live[surface]?.let { it.id == decoder && it.width == even(width) && it.height == even(height) } == true

    private fun died(surface: Int, l: Live, why: String) {
        synchronized(this) {
            if (live[surface] !== l) return
            live.remove(surface)
            Log.w(TAG, "surface ${surface.u}: its decoder failed: $why")
            fallBack(surface)
        }
        l.decoder.release()
    }

    private fun fallBack(surface: Int) {
        refused += surface
        waiting += surface
        answer(surface)
    }

    private fun answer(surface: Int) {
        GuiStats.add("videoFallbacks")
        send(Gui.videoPixels(surface))
    }

    private fun dropped() = GuiStats.add("videoCommitsDropped")

    /** [surfaces] are gone. */
    fun forget(surfaces: Collection<Int>) {
        if (surfaces.isEmpty()) return
        val stale = synchronized(this) {
            refused -= surfaces.toSet()
            waiting -= surfaces.toSet()
            surfaces.mapNotNull { live.remove(it) }
        }
        for (l in stale) l.decoder.release()
    }

    /** Ends every decoder: the connection ended, or another starts over. */
    fun reset() = end(null)

    /** Ends every decoder, and takes commits again, from this thread alone: a connection starts. */
    fun open() = end(true)

    /** Ends every decoder, and takes nothing until [open]: its session stopped. */
    fun close() = end(false)

    private fun end(opens: Boolean?) {
        val stale = synchronized(this) {
            if (opens != null) open = opens
            if (opens == true) opener = Thread.currentThread()
            refused.clear()
            waiting.clear()
            live.values.toList().also { live.clear() }
        }
        for (l in stale) l.decoder.release()
    }

    /** How many decoders run; for tests and dumps. */
    val running: Int get() = synchronized(this) { live.size }

    private companion object {
        const val TAG = "WindowVideo"

        // The Pixel offers 16 instances at about 95 MiB each, beside the VM.
        const val MAX_DECODERS = 4

        // Four 1080p pictures, in macroblocks: what a decoder's buffers scale with. Two full-screen windows on the Pixel.
        const val MAX_DECODED_PIXELS = 4L * 1920 * 1088
    }
}

/**
 * The units a decoder holds before its codec takes them: at most [MAX_UNITS]
 * and [MAX_BYTES], as a guest that sends faster than the codec takes them
 * would fill the heap. [admit] on the caller's thread, [done] on any.
 */
internal class UnitBacklog {
    private var units = 0
    private var bytes = 0L

    /** Counts a unit of [size] bytes in; false, counting nothing, past either bound. */
    @Synchronized
    fun admit(size: Int): Boolean {
        if (units >= MAX_UNITS || bytes + size > MAX_BYTES) return false
        units++
        bytes += size
        return true
    }

    /** A unit of [size] bytes [admit] counted is gone. */
    @Synchronized
    fun done(size: Int) {
        units--
        bytes -= size
    }

    companion object {
        // Half a second at a display's rate: a decoder further behind than that is no use.
        const val MAX_UNITS = 30

        // Any one unit fits alone.
        const val MAX_BYTES = GuiWire.MAX_VIDEO_COMMIT.toLong()
    }
}

/** MediaCodec into an ImageReader per surface, every decoder's callbacks on one thread. */
internal object MediaCodecDecoders : SurfaceDecoders {
    private const val TAG = "MediaCodecDecoders"

    // The buffers the display and the decoder share, as VideoPipeline's.
    private const val MAX_IMAGES = 6
    private val RELEASE_WAIT: Duration = Duration.ofMillis(200)

    private val handler by lazy { Handler(HandlerThread("gui-video").apply { start() }.looper) }

    // Waits out release fences, which the decoders' thread has better things to do than.
    private val releases = Executors.newSingleThreadExecutor { r -> Thread(r, "gui-video-release").apply { isDaemon = true } }

    override val maxInstances: Int by lazy { Avc.maxInstances() }

    override fun create(width: Int, height: Int, show: (Picture) -> Unit, died: (String) -> Unit): SurfaceDecoder = Decoder(width, height, show, died)

    private class ImagePicture(private val image: Image, override val buffer: HardwareBuffer, override val fence: SyncFence?) : Picture {
        private val released = AtomicBoolean()

        override fun release(released: SyncFence?) {
            // A transaction that failed after it took the picture gives it back beside its caller.
            if (!this.released.compareAndSet(false, true)) {
                released?.close()
                return
            }
            releases.execute {
                guard("gui video: release") {
                    // The decoder mustn't write into a buffer the display may still be reading.
                    if (released != null && released.isValid) released.await(RELEASE_WAIT)
                    released?.close()
                    image.close()
                    buffer.close()
                }
            }
        }
    }

    private class Decoder(val width: Int, val height: Int, private val show: (Picture) -> Unit, private val died: (String) -> Unit) : SurfaceDecoder {
        private val format = Avc.format(width, height)
        private val codec: MediaCodec = MediaCodec.createByCodecName(Avc.pick(format))
        private val reader: ImageReader = try {
            ImageReader.Builder(width, height)
                .setImageFormat(ImageFormat.PRIVATE)
                .setUsage(HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_COMPOSER_OVERLAY)
                .setMaxImages(MAX_IMAGES)
                .build()
        } catch (e: Throwable) {
            codec.release()
            throw e
        }
        private val surface: Surface = reader.surface
        private val backlog = UnitBacklog()

        // The handler's thread's alone.
        private val pending = ArrayDeque<Pair<Long, ByteArray>>()
        private val freeInputs = ArrayDeque<Int>()

        @Volatile private var released = false
        private var failed = false

        init {
            // What's made so far is released on any failure: the codec holds one of the hardware's instances.
            try {
                val type = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                if (type.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                reader.setOnImageAvailableListener({ r -> guard("gui video: image") { if (!released) r.acquireLatestImage()?.let(::output) } }, handler)
                codec.setCallback(callback, handler)
                codec.configure(format, surface, null, 0)
                codec.start()
            } catch (e: Throwable) {
                release()
                throw e
            }
        }

        private val callback get() = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) = guard("gui video: input") {
                if (released) return@guard
                freeInputs.addLast(index)
                feed()
            }

            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guard("gui video: output") {
                if (!released) c.releaseOutputBuffer(index, true)
            }

            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) = guard("gui video: codec error") { fail(e.message ?: "codec error") }

            override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
                Log.i(TAG, "output format: $format")
            }
        }

        private fun output(image: Image) {
            // The unit's SPS passed, yet slice data got to the decoder unread: its output is checked too.
            if (image.cropRect != Rect(0, 0, width, height)) {
                Log.w(TAG, "an output of ${image.cropRect} from ${width}x$height")
                GuiStats.add("videoWrongSize")
                image.close()
                return
            }
            val buffer = image.hardwareBuffer ?: return image.close()
            val fence = runCatching { image.fence }.getOrNull()?.takeIf { it.isValid }
            GuiStats.add("videoPictures")
            show(ImagePicture(image, buffer, fence))
        }

        override fun queue(seq: Int, unit: ByteArray): Boolean {
            if (!backlog.admit(unit.size)) return false
            // The seq is the unit's timestamp: it rises for as long as a connection, which outlives no decoder.
            val at = seq.toLong() and 0xffffffffL
            handler.post {
                guard("gui video: queue") {
                    if (released) return@guard backlog.done(unit.size)
                    pending.addLast(at to unit)
                    feed()
                }
            }
            return true
        }

        private fun feed() {
            try {
                while (pending.isNotEmpty() && freeInputs.isNotEmpty()) {
                    val (at, unit) = pending.removeFirst()
                    val index = freeInputs.removeFirst()
                    val b = codec.getInputBuffer(index) ?: error("no input buffer $index")
                    check(unit.size <= b.capacity()) { "a unit of ${unit.size} bytes for ${b.capacity()}" }
                    b.clear()
                    b.put(unit)
                    codec.queueInputBuffer(index, 0, unit.size, at, 0)
                    backlog.done(unit.size)
                }
            } catch (e: Exception) {
                if (!released) fail(e.message ?: e.javaClass.simpleName)
            }
        }

        private fun fail(why: String) {
            if (released || failed) return
            failed = true
            died(why)
        }

        override fun release() {
            if (released) return
            released = true
            runCatching { codec.release() }.onFailure { Log.w(TAG, "releasing a decoder", it) }
            runCatching { reader.close() }
            runCatching { surface.release() }
        }
    }
}
