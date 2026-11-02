package dev.nickolaj.pocketnix.audio

import dev.nickolaj.pocketnix.agent.Wire
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioFormatTest {
    // AudioTrackOutput says these in Android's constants, which a new format has to change.
    @Test
    fun theStreamIsWhatAudioTrackOutputPlays() {
        assertEquals("S16LE", Wire.AUDIO_FORMAT)
        assertEquals(2, Wire.AUDIO_CHANNELS)
    }
}
