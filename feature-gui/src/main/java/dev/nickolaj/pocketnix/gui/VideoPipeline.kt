package dev.nickolaj.pocketnix.gui

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.DataSpace
import android.hardware.HardwareBuffer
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
import android.view.SurfaceControl
import dev.nickolaj.pocketnix.core.guard
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * MediaCodec into an ImageReader, whose buffers go to a child layer with
 * [SurfaceControl.Transaction.setBuffer]: the decoder lives while a view shows
 * the picture, and the stream's flow goes by what reaches the layer.
 * Everything but [attach]'s layer runs on one thread: callers post, codec and
 * reader call back there.
 */
internal class VideoPipeline(private val send: (ByteArray) -> Unit, private val failed: (String) -> Unit) : VideoOutput {
    private val handler = Handler(HandlerThread("video-decode").apply { start() }.looper)
    private val onThread = Executor { r -> handler.post { guard("video: callback") { r.run() } } }

    // Waits out release fences, which the decoder's thread has better things to do than.
    private val releases = Executors.newSingleThreadExecutor { r -> Thread(r, "video-release").apply { isDaemon = true } }
    private val flow = VideoFlow(send)

    /** The layer's parent; main thread. */
    private var parent: SurfaceControl? = null

    // The decoder's thread from here on.
    private var layer: SurfaceControl? = null
    private var viewWidth = 0
    private var viewHeight = 0
    private var streamWidth = 0
    private var streamHeight = 0
    private var crop: Rect? = null

    private var decoder: Decoder? = null
    private var needKeyframe = true
    private var keyframeAsked = false
    private var failures = 0

    // A shown or dropped unit from before these changed is no one's.
    private var epoch = 0

    @Volatile private var described = "none"

    private fun post(what: String, block: () -> Unit) {
        handler.post { guard("video: $what", block) }
    }

    override fun streamStarted(width: Int, height: Int) = post("stream") {
        epoch++
        // Its `seq`s start over, and a decoder wants its timestamps to go up.
        stopDecoder()
        flow.newStream()
        streamWidth = width
        streamHeight = height
        needKeyframe = true
        keyframeAsked = false
    }

    override fun sizeChanged(width: Int, height: Int) = post("size") {
        streamWidth = width
        streamHeight = height
    }

    override fun streamEnded() = post("stream end") {
        epoch++
        stopDecoder()
        flow.newStream()
    }

    override fun unit(unit: VideoMessage.AccessUnit) = post("unit") {
        if (!flow.received(unit.seq)) return@post
        GuiStats.add("videoUnits")
        GuiStats.add("videoBytes", unit.data.size.toLong())
        if (unit.keyframe) GuiStats.add("videoKeyframes")
        if (layer == null) {
            flow.dropped(unit.seq)
            return@post
        }
        if (unit.keyframe) {
            keyframeAsked = false
            val d = decoder
            if (d == null || d.width != streamWidth || d.height != streamHeight) {
                stopDecoder()
                if (!startDecoder()) {
                    flow.dropped(unit.seq)
                    return@post
                }
            }
            needKeyframe = false
        }
        val d = decoder
        if (d == null || needKeyframe) {
            flow.dropped(unit.seq)
            GuiStats.add("videoDropped")
            askKeyframe()
            return@post
        }
        d.queue(unit)
    }

    private fun askKeyframe() {
        if (keyframeAsked || failures > MAX_FAILURES) return
        keyframeAsked = true
        send(Video.keyframe())
    }

    override fun attach(parent: SurfaceControl, width: Int, height: Int) {
        if (this.parent === parent) {
            post("resize") {
                viewWidth = width
                viewHeight = height
                layer?.let { l -> SurfaceControl.Transaction().also { place(it, l) }.apply() }
            }
            return
        }
        this.parent = parent
        // Here and not on the decoder's thread: the parent may be released as soon as the surface goes.
        val made = SurfaceControl.Builder().setName("gui-video").setParent(parent).setOpaque(true).build()
        post("attach") {
            releaseLayer()
            layer = made
            viewWidth = width
            viewHeight = height
            crop = null
            epoch++
            // A new layer has no picture, and an idle desktop sends none unless asked.
            flow.hide()
            flow.show()
        }
    }

    override fun detach() {
        parent = null
        post("detach") {
            epoch++
            flow.hide()
            stopDecoder()
            needKeyframe = true
            keyframeAsked = false
            releaseLayer()
        }
    }

    private fun releaseLayer() {
        val l = layer ?: return
        layer = null
        SurfaceControl.Transaction().reparent(l, null).apply()
        l.release()
    }

    private fun startDecoder(): Boolean = try {
        val d = Decoder(streamWidth, streamHeight)
        decoder = d
        described = "${d.name} ${d.width}x${d.height}"
        flow.decoderStarted()
        needKeyframe = true
        true
    } catch (e: Exception) {
        fail(e)
        false
    }

    private fun stopDecoder() {
        val d = decoder ?: return
        decoder = null
        described = "none"
        d.release()
    }

    /** A decoder failed: another starts at a keyframe, until too many have. */
    private fun fail(why: Exception) {
        Log.w(TAG, "the decoder failed", why)
        GuiStats.add("videoDecoderFailures")
        stopDecoder()
        flow.decoderStarted()
        needKeyframe = true
        failures++
        if (failures > MAX_FAILURES) failed(why.message ?: why.javaClass.simpleName) else askKeyframe()
    }

    private fun show(image: Image) {
        val seq = image.timestamp / NS_PER_US
        val l = layer
        if (l == null) {
            image.close()
            flow.dropped(seq)
            return
        }
        val shape = image.cropRect
        // The unit's SPS passed, yet slice data got to the decoder unread: its output is checked too.
        val d = decoder
        if (d == null || shape.width() != d.width || shape.height() != d.height) {
            Log.w(TAG, "an output of ${shape.width()}x${shape.height()} from ${d?.width}x${d?.height}")
            GuiStats.add("videoWrongSize")
            image.close()
            flow.dropped(seq)
            return
        }
        val buffer: HardwareBuffer? = image.hardwareBuffer
        if (buffer == null) {
            image.close()
            flow.dropped(seq)
            return
        }
        val acquire = runCatching { image.fence }.getOrNull()?.takeIf { it.isValid }
        val t = SurfaceControl.Transaction()
        t.setBuffer(l, buffer, acquire) { fence ->
            releases.execute {
                guard("video: release") {
                    // The decoder mustn't write into a buffer the display may still be reading.
                    if (fence.isValid) fence.await(RELEASE_WAIT)
                    image.close()
                    buffer.close()
                }
            }
        }
        t.setDataSpace(l, STREAM_DATASPACE)
        crop = Rect(image.cropRect)
        place(t, l)
        val e = epoch
        val queued = decoder?.queuedAt(seq) ?: 0L
        t.addTransactionCommittedListener(onThread) {
            if (e == epoch) {
                failures = 0
                flow.shown(seq)
            }
            if (queued != 0L) {
                GuiStats.record("videoPresent", System.nanoTime() - queued)
                GuiStats.shown(Video.WINDOW, queued)
            }
        }
        t.apply()
        GuiStats.add("videoShown")
    }

    /** Scales the picture over the view, stretched until a stream of the view's shape arrives. */
    private fun place(t: SurfaceControl.Transaction, l: SurfaceControl) {
        val c = crop ?: return
        if (c.isEmpty || viewWidth <= 0 || viewHeight <= 0) return
        val sx = viewWidth.toFloat() / c.width()
        val sy = viewHeight.toFloat() / c.height()
        t.setCrop(l, c)
        t.setScale(l, sx, sy)
        t.setPosition(l, -c.left * sx, -c.top * sy)
        t.setVisibility(l, true)
    }

    override fun describe(): String = described

    /** One MediaCodec and its ImageReader, for one size. A stale callback is told by [decoder]. */
    private inner class Decoder(val width: Int, val height: Int) {
        private val format = format(width, height)
        val name: String = pick(format)
        private val codec: MediaCodec = MediaCodec.createByCodecName(name)
        private val reader = ImageReader.Builder(width, height)
            .setImageFormat(ImageFormat.PRIVATE)
            .setUsage(HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_COMPOSER_OVERLAY)
            .setMaxImages(MAX_IMAGES)
            .build()
        private val surface: Surface = reader.surface
        private val pending = ArrayDeque<VideoMessage.AccessUnit>()
        private val freeInputs = ArrayDeque<Int>()

        // When each unit in the decoder went in, by `seq`.
        private val queued = HashMap<Long, Long>()
        private var released = false

        init {
            try {
                val type = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                if (type.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                reader.setOnImageAvailableListener(
                    { r ->
                        guard("video: image") {
                            if (!released) r.acquireLatestImage()?.let(::show)
                        }
                    },
                    handler
                )
                codec.setCallback(callback, handler)
                codec.configure(format, surface, null, 0)
                codec.start()
            } catch (e: Exception) {
                release()
                throw e
            }
        }

        private val callback get() = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) = guard("video: input") {
                if (released) return@guard
                freeInputs.addLast(index)
                feed()
            }

            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guard("video: output") {
                if (released) return@guard
                val seq = info.presentationTimeUs
                flow.output(seq)
                GuiStats.add("videoDecoded")
                queued[seq]?.let { GuiStats.record("videoDecode", System.nanoTime() - it) }
                queued.keys.removeAll { it < seq }
                val shown = layer != null
                c.releaseOutputBuffer(index, shown)
                if (!shown) flow.dropped(seq)
            }

            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) = guard("video: codec error") {
                if (!released && decoder === this@Decoder) fail(e)
            }

            override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
                Log.i(TAG, "output format: $format")
            }
        }

        /** The time unit [seq] went in; 0 if that's forgotten. */
        fun queuedAt(seq: Long): Long = queued.remove(seq) ?: 0L

        fun queue(unit: VideoMessage.AccessUnit) {
            pending.addLast(unit)
            feed()
        }

        private fun feed() {
            try {
                while (pending.isNotEmpty() && freeInputs.isNotEmpty()) {
                    val unit = pending.removeFirst()
                    val index = freeInputs.removeFirst()
                    val b = codec.getInputBuffer(index) ?: error("no input buffer $index")
                    check(unit.data.size <= b.capacity()) { "a unit of ${unit.data.size} bytes for ${b.capacity()}" }
                    b.clear()
                    b.put(unit.data)
                    queued[unit.seq] = System.nanoTime()
                    // The seq is how its output is told: [show] reads it back from the image's timestamp.
                    codec.queueInputBuffer(index, 0, unit.data.size, unit.seq, 0)
                    flow.wentIn(unit.seq)
                }
            } catch (e: Exception) {
                if (decoder === this) fail(e)
            }
        }

        fun release() {
            released = true
            runCatching { codec.release() }.onFailure { Log.w(TAG, "releasing the decoder", it) }
            runCatching { reader.close() }
            surface.release()
        }
    }

    private companion object {
        const val TAG = "VideoPipeline"
        const val NS_PER_US = 1_000L
        const val MAX_FAILURES = 5

        // The buffers the display and the decoder share. SV2's choice, with the display holding a few.
        const val MAX_IMAGES = 6
        val RELEASE_WAIT: Duration = Duration.ofMillis(200)

        // The stream's matrix and range, but sRGB's transfer: the bridge converts a desktop's sRGB pixels with a matrix alone, and
        // SMPTE 170M's would have the compositor lift mid-greys (128 shows as 141).
        val STREAM_DATASPACE = DataSpace.pack(DataSpace.STANDARD_BT601_525, DataSpace.TRANSFER_SRGB, DataSpace.RANGE_LIMITED)

        fun format(width: Int, height: Int): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            // Realtime; the desktop has no frame rate of its own, and this asks for no less than a display's.
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
            // A keyframe of noise is near the raw size, past what the codec assumes from the format.
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height * 3 / 2)
        }

        /** The decoder for [format]; a hardware one first, as `findDecoderForFormat` has them. */
        fun pick(format: MediaFormat): String = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format) ?: error("no decoder for $format")
    }
}
