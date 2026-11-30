package com.notecoach.shared.audio

/**
 * Buffer size in bytes for a 16-bit mono [android.media.AudioRecord].
 *
 * The size must be (a) at least the device's reported min buffer size,
 * (b) at least ~100 ms of [rate], and (c) a whole number of 2-byte frames —
 * Android's AudioRecord constructor rejects anything else with
 * `IllegalArgumentException("Invalid audio buffer size N (frame size 2)")`.
 *
 * The old `maxOf(minBufferSize, rate / 10)` floor produced 2205 bytes (odd)
 * at 22050 Hz on devices whose min buffer is below 2205 bytes, which crashed
 * recording on Recite/Take with exactly that message.
 */
fun recorderBufferSizeBytes(minBufferSize: Int, rate: Int): Int {
    val frameBytes = 2
    var size = if (minBufferSize > 0) minBufferSize else rate / 5
    val floor = rate / 10
    if (size < floor) size = floor
    val rem = size % frameBytes
    if (rem != 0) size += frameBytes - rem
    return size
}
