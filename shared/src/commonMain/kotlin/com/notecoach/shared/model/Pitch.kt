package com.notecoach.shared.model

import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** Frequency <-> MIDI note helpers with equal temperament (A4 = 440 Hz). */
object Pitch {
    const val A4_HZ = 440.0

    fun hzToMidi(hz: Double): Double = 69.0 + 12.0 * ln(hz / A4_HZ) / ln(2.0)

    fun midiToHz(midi: Double): Double = A4_HZ * 2.0.pow((midi - 69.0) / 12.0)

    fun midiClamp(midi: Int): Int = midi.coerceIn(0, 127)

    private val NAMES = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

    fun noteName(midi: Int): String {
        val m = midiClamp(midi)
        val pc = m % 12
        val octave = m / 12 - 1
        return NAMES[pc] + octave
    }

    fun solfege(midi: Int): String = listOf("Do", "Di", "Re", "Ri", "Mi", "Fa", "Fi", "Sol", "Si", "La", "Li", "Ti")[midiClamp(midi) % 12]

    /**
     * True if the played note is within +-tolerance cents of the target.
     * MIDI steps are exact semitones, so the cents distance is 100 per step —
     * taking the log of the note *numbers* (as this once did) is wrong.
     */
    fun inTolerance(playedMidi: Int, expectedMidi: Int, toleranceCents: Int = 45): Boolean =
        kotlin.math.abs(100.0 * (playedMidi - expectedMidi)) <= toleranceCents

    /** Nearest integer MIDI for a (possibly fractional) MIDI value. */
    fun nearestMidi(midiF: Double): Int = midiF.roundToInt()
}