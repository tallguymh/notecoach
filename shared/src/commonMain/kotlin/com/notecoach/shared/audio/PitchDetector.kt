package com.notecoach.shared.audio

import kotlin.math.sqrt

/**
 * McLeod Pitch Method (MPM) monophonic pitch detector, pure Kotlin.
 * Suitable for a single note at a time (a piano melody line).
 */
class PitchDetector(private val sampleRate: Int, private val bufSize: Int = 4096) {

    data class Detection(val freqHz: Double, val clarity: Double)

    private val tauMax = bufSize / 2
    private val nsdf = FloatArray(tauMax)

    /**
     * Find the pitch of the frame centred at [offset] inside [input].
     * Returns null when the frame is silent or the result is too hazy.
     */
    fun determine(input: FloatArray, offset: Int, minClarity: Float = 0.8f): Detection? {
        val end = offset + bufSize
        if (end > input.size) return null

        // Root-mean-square gate.
        var sum = 0.0
        for (i in offset until end) sum += input[i].toDouble() * input[i]
        val rms = sqrt(sum / bufSize)
        if (rms < 1e-3) return null

        // Normalized square difference function: nsdf[tau] for tau in [0, tauMax).
        for (tau in 0 until tauMax) {
            var buffer1 = input[offset + tau]
            var buffer2 = input[offset]
            var acf = buffer1 * buffer2
            for (i in 1 until tauMax) {
                buffer1 = input[offset + i + tau]
                buffer2 = input[offset + i]
                acf += buffer1 * buffer2
            }
            var a = 0.0
            var b = 0.0
            for (i in 0 until tauMax) {
                a += input[offset + i].toDouble() * input[offset + i]
                b += input[offset + i + tau].toDouble() * input[offset + i + tau]
            }
            val denom = a + b
            nsdf[tau] = if (denom == 0.0) 0f else ((2.0 * acf) / denom).toFloat()
        }

        return pickPeak(nsdf, minClarity)?.let { peak ->
            // Parabolic interpolation around the integer peak index.
            val y1 = nsdf[peak - 1].toDouble()
            val y2 = nsdf[peak].toDouble()
            val y3 = nsdf[peak + 1].toDouble()
            val denom = y1 - 2 * y2 + y3
            val shift = if (denom != 0.0) (y1 - y3) / (2.0 * denom) else 0.0
            val tau = peak + shift
            if (tau < 1.0) return@let null
            val freq = sampleRate / tau
            if (!freq.isFinite() || freq < 30.0) null else Detection(freq, y2)
        }
    }

    private fun pickPeak(nsdf: FloatArray, minClarity: Float): Int? {
        var maxClarity = 0f
        for (i in 1 until tauMax) if (nsdf[i] > maxClarity) maxClarity = nsdf[i]
        if (maxClarity < 1e-6f) return null
        val cutoff = 0.9f * maxClarity

        // First local maximum at or above the cutoff corresponds to one full period.
        var i = 2
        while (i < tauMax - 2) {
            if (nsdf[i] > nsdf[i - 1] && nsdf[i] >= nsdf[i + 1]) {
                if (nsdf[i] >= cutoff) return i
                // Below cutoff: skip to the next point past this local max.
                while (i < tauMax - 2 && nsdf[i] <= nsdf[i + 1]) i++
            }
            i++
        }
        return null
    }
}