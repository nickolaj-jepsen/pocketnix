package dev.nickolaj.pocketnix.gui

/**
 * The stream's flow (docs/video-protocol.md, Flow): when a unit gets its
 * PRESENTED. A view that isn't showing answers nothing, which stops the
 * encoder. Confined to one thread, the decoder's.
 */
internal class VideoFlow(private val send: (ByteArray) -> Unit) {
    private var hidden = true

    /** The newest unit received, and the newest answered: both 0 before a stream's first. */
    private var received = 0L
    private var answered = 0L

    /** Units in the decoder, oldest first, and whether it has given any back since it started. */
    private val decoding = ArrayDeque<Long>()
    private var hasOutput = false

    /** A new stream started: its `seq`s start over. */
    fun newStream() {
        received = 0
        answered = 0
        decoderStarted()
    }

    /** A decoder with nothing in it takes over: what the last one held is dropped. */
    fun decoderStarted() {
        decoding.lastOrNull()?.let(::answer)
        decoding.clear()
        hasOutput = false
    }

    /** Unit [seq] arrived; false when it's not to be decoded, as the view is hidden. */
    fun received(seq: Long): Boolean {
        received = seq
        return !hidden
    }

    /**
     * Unit [seq] went into the decoder. A decoder may hold units until more
     * come, which the limit would stop: until its first output, or with
     * [VideoWire.MAX_UNANSWERED] in it, each is answered as it goes in. Past
     * [MAX_HELD], a decoder is slow rather than holding, and waits for its outputs.
     */
    fun wentIn(seq: Long) {
        decoding.addLast(seq)
        val holding = !hasOutput || decoding.size >= VideoWire.MAX_UNANSWERED
        if (holding && decoding.size <= MAX_HELD) answer(seq)
    }

    /** The decoder finished unit [seq]; a later one means it won't return those before it. */
    fun output(seq: Long) {
        hasOutput = true
        while (decoding.isNotEmpty() && decoding.first() <= seq) decoding.removeFirst()
    }

    /** Unit [seq] reached the display. */
    fun shown(seq: Long) = answer(seq)

    /** Unit [seq] won't reach the display. */
    fun dropped(seq: Long) = answer(seq)

    fun hide() {
        hidden = true
        decoding.clear()
        hasOutput = false
    }

    /**
     * The view shows again: KEYFRAME before PRESENTED, so that the unit the
     * answer lifts the limit for is a keyframe, as a hidden view keeps no
     * references.
     */
    fun show() {
        if (!hidden) return
        hidden = false
        send(Video.keyframe())
        answer(received)
    }

    private fun answer(seq: Long) {
        if (hidden || seq <= answered) return
        answered = seq
        send(Video.presented(seq))
    }

    private companion object {
        // A slow decoder gets this far behind at worst. H.264 has no use for more without B-frames.
        const val MAX_HELD = 8
    }
}
