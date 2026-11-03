package dev.nickolaj.pocketnix.gui

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoFlowTest {
    private val sent = ArrayList<String>()
    private val flow = VideoFlow { f ->
        sent += when (f[0].toInt()) {
            VideoWire.KEYFRAME -> "key"
            VideoWire.PRESENTED -> "p${ByteBuffer.wrap(f, 5, 8).long}"
            else -> error("frame ${f[0]}")
        }
    }

    private fun shownView() {
        flow.show()
        sent.clear()
    }

    /** The bridge's limit against a decoder that holds [lag] units until more come: how many units get through [units] tries. */
    private fun throughHoldingDecoder(lag: Int, units: Int): Long {
        shownView()
        val inDecoder = ArrayDeque<Long>()
        var answered = 0L
        var next = 1L
        repeat(units) {
            // What the bridge may send now.
            if (next - 1 - answered >= VideoWire.MAX_UNANSWERED) return@repeat
            val seq = next++
            flow.received(seq)
            flow.wentIn(seq)
            inDecoder.addLast(seq)
            if (inDecoder.size > lag) {
                val out = inDecoder.removeFirst()
                flow.output(out)
                flow.shown(out)
            }
            sent.lastOrNull { it.startsWith("p") }?.let { answered = it.drop(1).toLong() }
        }
        return next - 1
    }

    @Test
    fun aDecoderHoldingThreeUnitsNeverStalls() {
        assertEquals(200L, throughHoldingDecoder(lag = 3, units = 200))
    }

    @Test
    fun aDecoderHoldingFiveUnitsNeverStalls() {
        assertEquals(200L, throughHoldingDecoder(lag = 5, units = 200))
    }

    @Test
    fun aPromptDecoderIsAnsweredWhenShown() {
        shownView()
        flow.received(1)
        flow.wentIn(1)
        flow.output(1)
        flow.shown(1)
        sent.clear()

        flow.received(2)
        flow.wentIn(2)
        assertEquals("no answer before it's shown", emptyList<String>(), sent)
        flow.output(2)
        assertEquals(emptyList<String>(), sent)
        flow.shown(2)
        assertEquals(listOf("p2"), sent)
    }

    @Test
    fun aSlowDecoderIsNotAnsweredWithoutEnd() {
        shownView()
        flow.received(1)
        flow.wentIn(1)
        flow.output(1)
        flow.shown(1)
        sent.clear()
        // It has given outputs back, and is far behind.
        for (seq in 2L..30L) {
            flow.received(seq)
            flow.wentIn(seq)
        }
        assertEquals("p9", sent.last())
    }

    @Test
    fun aHiddenViewAnswersNothing() {
        shownView()
        flow.hide()
        assertEquals(false, flow.received(1))
        flow.dropped(1)
        flow.shown(1)
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun onReturnKeyframeComesBeforeTheLastSeq() {
        shownView()
        flow.hide()
        flow.received(1)
        flow.received(2)
        flow.received(3)
        flow.show()
        assertEquals(listOf("key", "p3"), sent)
    }

    @Test
    fun aDecoderThatGoesAnswersWhatItHeld() {
        shownView()
        flow.received(1)
        flow.wentIn(1)
        flow.output(1)
        flow.shown(1)
        flow.received(2)
        flow.wentIn(2)
        sent.clear()
        flow.decoderStarted()
        assertEquals(listOf("p2"), sent)
    }

    @Test
    fun anAnswerIsSentOnce() {
        shownView()
        flow.received(1)
        flow.wentIn(1)
        flow.output(1)
        flow.shown(1)
        assertEquals(listOf("p1"), sent)
    }

    @Test
    fun aNewStreamStartsItsSeqsOver() {
        shownView()
        flow.received(5)
        flow.dropped(5)
        flow.newStream()
        sent.clear()
        assertTrue(flow.received(1))
        flow.dropped(1)
        assertEquals(listOf("p1"), sent)
    }
}
