package com.notecoach.app.audio

import com.notecoach.shared.audio.recorderBufferSizeBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderBufferSizeTest {

    @Test
    fun `sub-floor and invalid min sizes are frame aligned at 22050 hz`() {
        // The regression: min buffer below 2205 made rate/10 win as an odd size
        // and AudioRecord threw "Invalid audio buffer size 2205 (frame size 2)".
        assertEquals(2206, recorderBufferSizeBytes(2048, 22050))
        assertEquals(2206, recorderBufferSizeBytes(1280, 22050))
        assertEquals(4410, recorderBufferSizeBytes(0, 22050))
    }

    @Test
    fun `device min buffer larger than the floor is kept and aligned`() {
        assertEquals(4410, recorderBufferSizeBytes(4410, 22050))
        assertEquals(4412, recorderBufferSizeBytes(4411, 22050))
    }

    @Test
    fun `invalid min buffer falls back to rate over five`() {
        assertEquals(4410, recorderBufferSizeBytes(-1, 22050))
        assertEquals(4410, recorderBufferSizeBytes(-3, 22050))
    }

    @Test
    fun `other rates stay frame aligned`() {
        assertEquals(1600, recorderBufferSizeBytes(512, 16000))
        assertEquals(8822, recorderBufferSizeBytes(8821, 44100))
        assertEquals(1600, recorderBufferSizeBytes(-1, 8000))
    }

    @Test
    fun `always at least min size at least 100ms and frame aligned`() {
        val rates = intArrayOf(8000, 16000, 22050, 44100, 48000, 96000)
        val mins = intArrayOf(-3, 0, 1, 640, 1024, 2048, 2205, 4096, 8820, 12345)
        for (rate in rates) {
            for (min in mins) {
                val size = recorderBufferSizeBytes(min, rate)
                assertTrue("size $size for rate=$rate min=$min is not frame aligned", size % 2 == 0)
                if (min > 0) assertTrue("size $size < min $min (rate=$rate)", size >= min)
                assertTrue("size $size < 100ms of rate=$rate", size >= rate / 10)
            }
        }
    }
}
