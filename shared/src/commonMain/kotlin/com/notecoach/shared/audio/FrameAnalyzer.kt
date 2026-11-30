package com.notecoach.shared.audio

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The shared, per-window audio brain: one FFT feeds both the sustained melody
 * reading and the flux strike detector. Platform capture code hands it a raw
 * sample window and gets back a fully analysed [PitchFrame] — Android's
 * AudioRecord loop and iOS's AVAudioEngine tap both call exactly this.
 *
 * [prefer] is the score follower's currently expected note, enabling the
 * score-informed rescue of a melody buried under a loud bass or pedal bed.
 */
class FrameAnalyzer(
    private val sampleRate: Int,
    private val bufSize: Int,
    private val tuning: TuningProfile? = null,
) {
    private val poly = PolyPitchDetector(sampleRate, bufSize)
    private val flux = FluxStrikeDetector(sampleRate, bufSize)

    /** Between sessions: the strike gate re-calibrates to the room afresh. */
    fun reset() = flux.reset()

    fun process(window: FloatArray, tsMs: Long, prefer: Int?): PitchFrame {
        val mag = poly.magnitudeSpectrum(window, 0)
        val centsAt = tuning?.let { t -> { m: Double -> t.centsAt(m) } }
        val sustained = poly.melodyWithClarityFromMag(mag, centsAt, prefer = null)
        var rms = 0.0
        for (s in window) rms += s.toDouble() * s
        val rmsVal = sqrt(rms / window.size)
        val strike = flux.process(mag, tsMs, rmsVal, prefer)
        return if (sustained != null) {
            val midi = sustained.midi.toDouble()
            PitchFrame(
                tsMs = tsMs,
                rms = rmsVal,
                midi = midi,
                cents = (midi - midi.roundToInt()) * 100.0,
                clarity = sustained.clarity,
                strikeMidi = strike,
            )
        } else {
            PitchFrame(tsMs = tsMs, rms = rmsVal, midi = null, cents = 0.0, clarity = 0.0, strikeMidi = strike)
        }
    }
}
