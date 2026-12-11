package org.example.suiji

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class VoiceWavTest {
    @Test fun encodesSignedSamplesInA16KhzMonoWav() {
        val expected = ("524946462800000057415645666d74201000000001000100803e0000007d000002001000" +
            "64617461040000000080ff7f").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected, OfflineSpeech.wav(shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE)))
    }
}
