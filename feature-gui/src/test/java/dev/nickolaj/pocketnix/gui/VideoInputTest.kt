package dev.nickolaj.pocketnix.gui

import android.view.MotionEvent
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The touch modes' frames as the bridge gets them (docs/video-protocol.md, Input): in the stream's pixels, on its one window. */
class VideoInputTest {
    private val frames = ArrayList<String>()
    private var settling = false

    // A view of 1000 × 2000 over a stream of half that.
    private val send: (ByteArray) -> Unit = { f -> VideoInput.adapt(f, 0.5f, 0.5f, settling)?.let { frames += decode(it) } }
    private val zoom = Zoom().apply { layout(1000, 2000, 0, 0) }
    private val slop = TouchSlop(slop = 10f, longPressMs = 400, tapMs = 300, doubleTapMs = 300)
    private val noTimer = object : Timer {
        override fun schedule(delayMs: Long, r: Runnable) {}
        override fun cancel(r: Runnable) {}
    }

    private fun decode(f: ByteArray): String {
        val b = ByteBuffer.wrap(f)
        val type = b.get().toInt()
        b.getInt()
        assertEquals(Video.WINDOW, b.getInt())
        fun xy() = "${b.getFloat().toInt()},${b.getFloat().toInt()}"
        return when (type) {
            GuiWire.POINTER_MOTION -> "motion ${xy()}"

            GuiWire.POINTER_BUTTON -> {
                val at = xy()
                val button = if (b.getInt() == GuiWire.BTN_RIGHT) "right" else "left"
                "$button ${if (b.get().toInt() == 1) "down" else "up"} $at"
            }

            GuiWire.POINTER_AXIS -> {
                val at = xy()
                b.get()
                val stop = b.get().toInt()
                "axis $at stop=$stop ${xy()}"
            }

            else -> "type $type"
        }
    }

    private fun trackpad() = TrackpadGestures(Video.WINDOW, send, zoom, {}, noTimer, slop, { 1000 to 2000 }) {}

    private fun touch(action: Int, vararg points: Pair<Float, Float>, time: Long = 0, index: Int = 0) = Touches(action, index, IntArray(points.size) { it }, FloatArray(points.size) { points[it].first }, FloatArray(points.size) { points[it].second }, time)

    @Test
    fun aTrackpadTapClicksAtTheCursorInStreamPixels() {
        val t = trackpad()
        t.on(touch(MotionEvent.ACTION_DOWN, 100f to 100f))
        t.on(touch(MotionEvent.ACTION_UP, 100f to 100f))
        // The cursor starts at the view's centre, half of which is the stream's.
        assertEquals(listOf("motion 250,500", "left down 250,500", "left up 250,500"), frames)
    }

    @Test
    fun aTrackpadDragMovesTheCursorByTheScaledMotion() {
        val t = trackpad()
        t.on(touch(MotionEvent.ACTION_DOWN, 100f to 100f))
        frames.clear()
        t.on(touch(MotionEvent.ACTION_MOVE, 200f to 100f))
        // 100 finger pixels at the mode's 1.5 from the centre, 500: 650 view pixels, 325 of the stream's.
        assertEquals(listOf("motion 325,500"), frames)
    }

    @Test
    fun twoFingersScrollByTheStreamsPixels() {
        val t = trackpad()
        t.on(touch(MotionEvent.ACTION_DOWN, 100f to 100f))
        t.on(touch(MotionEvent.ACTION_POINTER_DOWN, 100f to 100f, 200f to 100f, time = 10, index = 1))
        frames.clear()
        t.on(touch(MotionEvent.ACTION_MOVE, 100f to 300f, 200f to 300f, time = 20))
        // The fingers went 200 down, which scrolls up by 200 view pixels.
        assertEquals(listOf("axis 250,500 stop=0 0,-100"), frames)
    }

    @Test
    fun whileSettlingPositionsDropAndReleasesGo() {
        val at = Gui.pointerMotion(Video.WINDOW, 10f, 10f)
        assertNull(VideoInput.adapt(at, 1f, 1f, settling = true))
        assertNull(VideoInput.adapt(Gui.pointerButton(Video.WINDOW, 10f, 10f, GuiWire.BTN_LEFT, true), 1f, 1f, settling = true))
        assertNull(VideoInput.adapt(Gui.pointerAxis(Video.WINDOW, 10f, 10f, GuiWire.AXIS_FINGER, 0, 1f, 1f, 0, 0), 1f, 1f, settling = true))
        assertNull(VideoInput.adapt(Gui.touchDown(Video.WINDOW, 0, 10f, 10f), 1f, 1f, settling = true))

        assertNotNull(VideoInput.adapt(Gui.pointerButton(Video.WINDOW, 10f, 10f, GuiWire.BTN_LEFT, false), 1f, 1f, settling = true))
        assertNotNull(VideoInput.adapt(Gui.pointerAxis(Video.WINDOW, 10f, 10f, GuiWire.AXIS_FINGER, 3, 0f, 0f, 0, 0), 1f, 1f, settling = true))
        assertNotNull(VideoInput.adapt(Gui.touchUp(Video.WINDOW, 0), 1f, 1f, settling = true))
        assertNotNull(VideoInput.adapt(Gui.key(Video.WINDOW, 30, true), 1f, 1f, settling = true))
    }

    @Test
    fun touchPositionsScale() {
        val f = VideoInput.adapt(Gui.touchDown(Video.WINDOW, 3, 100f, 200f), 0.5f, 0.25f, settling = false)!!
        val b = ByteBuffer.wrap(f)
        assertEquals(3, b.getInt(9))
        assertEquals(50f, b.getFloat(13))
        assertEquals(50f, b.getFloat(17))
    }

    @Test
    fun aStreamIsHalfTheViewEvenWithADesktopPixelOfTheSameLogicalSize() {
        assertEquals(StreamAsk(1122, 504, 1.3125f), StreamAsk.of(2244, 1008, 2.625f))
        // 1081 / 2 is 540; 1921 / 2 rounds down to 960, already even.
        val odd = StreamAsk.of(1081, 1921, 2f)
        assertEquals(540, odd.width)
        assertEquals(960, odd.height)
    }
}
