package dev.nickolaj.pocketnix.gui

import dev.nickolaj.pocketnix.agent.Frames
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoReaderTest {
    private val out = ByteArrayOutputStream()

    private fun unit(seq: Long, size: Int, data: ByteArray, keyframe: Boolean = false) = apply {
        val p = ByteBuffer.allocate(21 + data.size).putLong(seq).putLong(seq * 1000).put(if (keyframe) 1 else 0).putInt(size).put(data).array()
        Frames.write(out, VideoWire.UNIT, p)
    }

    private fun more(seq: Long, data: ByteArray) = apply {
        Frames.write(out, VideoWire.UNIT_DATA, ByteBuffer.allocate(8 + data.size).putLong(seq).put(data).array())
    }

    private fun json(text: String) = apply { Frames.write(out, GuiWire.JSON, text.toByteArray()) }

    private val delta = H264Forge.delta()

    private fun reader() = VideoReader(ByteArrayInputStream(out.toByteArray()), 16, 16)

    @Test
    fun aUnitComesWholeFromItsFrames() {
        val whole = H264Forge.keyframe(16, 16)
        unit(1, whole.size, whole.copyOfRange(0, 5), keyframe = true).more(1, whole.copyOfRange(5, 9)).more(1, whole.copyOfRange(9, whole.size))
        val u = reader().next() as VideoMessage.AccessUnit
        assertEquals(1L, u.seq)
        assertEquals(1000L, u.pts)
        assertTrue(u.keyframe)
        assertArrayEquals(whole, u.data)
    }

    @Test
    fun aNonKeyframeSaysSo() {
        unit(1, delta.size, delta)
        assertFalse((reader().next() as VideoMessage.AccessUnit).keyframe)
    }

    @Test
    fun aKeyframeOfAnotherSizeIsAViolation() {
        val wrong = H264Forge.keyframe(32, 32)
        unit(1, wrong.size, wrong, keyframe = true)
        violates()
    }

    @Test
    fun anOutputSetsTheSizeUnitsAreCheckedBy() {
        val next = H264Forge.keyframe(32, 32)
        json("""{"type":"output","width":32,"height":32,"scale":1}""")
        unit(1, next.size, next, keyframe = true)
        val r = reader()
        r.next()
        assertTrue((r.next() as VideoMessage.AccessUnit).keyframe)
    }

    @Test
    fun aParameterSetInAnotherUnitIsAViolation() {
        val forged = H264Forge.keyframe(16, 16)
        unit(1, forged.size, forged)
        violates()
    }

    @Test
    fun aKeyframeWithoutItsParameterSetsIsAViolation() {
        unit(1, delta.size, delta, keyframe = true)
        violates()
    }

    @Test
    fun theBridgesMessagesAreRead() {
        json("""{"type":"output","width":504,"height":1122,"scale":1.5,"later":true}""")
        json("""{"type":"text-input","window":1,"session":2,"text":"hi","cursorRect":null}""")
        json("""{"type":"ended"}""")
        val r = reader()
        assertEquals(VideoMessage.Output(504, 1122, 1.5f), r.next())
        val t = (r.next() as VideoMessage.TextInput).state
        assertEquals(2, t.session)
        assertNull(t.cursorRect)
        assertEquals(VideoMessage.Ended, r.next())
        assertNull(r.next())
    }

    @Test
    fun unknownFramesAndMessagesAreSkipped() {
        Frames.write(out, 0x7f, byteArrayOf(1, 2, 3))
        json("""{"type":"something-new"}""")
        unit(1, delta.size, delta)
        assertEquals(1L, (reader().next() as VideoMessage.AccessUnit).seq)
    }

    private fun violates() {
        assertThrows(VideoProtocolException::class.java) {
            val r = reader()
            while (r.next() != null) Unit
        }
    }

    @Test
    fun anotherFrameInsideAUnitIsAViolation() {
        unit(1, 2, byteArrayOf(1)).json("""{"type":"ended"}""")
        violates()
    }

    @Test
    fun evenAnUnknownFrameInsideAUnitIsAViolation() {
        unit(1, 2, byteArrayOf(1))
        Frames.write(out, 0x7f, byteArrayOf())
        violates()
    }

    @Test
    fun moreThanItsSizeIsAViolation() {
        unit(1, 2, byteArrayOf(1)).more(1, byteArrayOf(2, 3))
        violates()
    }

    @Test
    fun aFirstFramePastItsSizeIsAViolation() {
        unit(1, 1, byteArrayOf(1, 2))
        violates()
    }

    @Test
    fun aSizeOverTheLimitIsAViolation() {
        unit(1, VideoWire.MAX_UNIT + 1, byteArrayOf(1))
        violates()
    }

    @Test
    fun aGapInSeqIsAViolation() {
        unit(1, delta.size, delta).unit(3, delta.size, delta)
        violates()
    }

    @Test
    fun anotherUnitsDataIsAViolation() {
        unit(1, 2, byteArrayOf(1)).more(2, byteArrayOf(2))
        violates()
    }

    @Test
    fun dataOutsideAUnitIsAViolation() {
        more(1, byteArrayOf(2))
        violates()
    }

    @Test
    fun brokenJsonIsAViolation() {
        json("{")
        violates()
    }

    @Test
    fun aStreamEndingInsideAUnitIsNoCleanEnd() {
        unit(1, 2, byteArrayOf(1))
        assertThrows(EOFException::class.java) { reader().next() }
    }

    @Test
    fun anAnswerMustBeUsable() {
        fun answer(extra: String) = JSONObject("""{"width":504,"height":1122,"scale":1.5,"codec":"h264","instance":"i"$extra}""")
        assertEquals(VideoAnswer(504, 1122, 1.5f, "h264", false, "i"), VideoAnswer.parse(answer("")))
        assertTrue(VideoAnswer.parse(answer(""","touch":true""")).touch)
        assertThrows(VideoProtocolException::class.java) { VideoAnswer.parse(JSONObject("""{"width":504,"height":1122,"scale":1.5,"codec":"vp9"}""")) }
        assertThrows(VideoProtocolException::class.java) { VideoAnswer.parse(JSONObject("""{"width":0,"height":1122,"scale":1.5,"codec":"h264"}""")) }
    }
}
