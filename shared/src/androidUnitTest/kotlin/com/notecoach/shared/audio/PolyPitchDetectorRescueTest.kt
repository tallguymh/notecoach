package com.notecoach.shared.audio

import com.notecoach.shared.model.Pitch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Score-informed rescue: with [PolyPitchDetector.melodyWithClarity]'s `prefer`
 * (the note the follower waits for), a melody drowned by a loud bass or a
 * still-ringing higher note is still read — the situations that made
 * two-handed, pedalled playing feel like the app "wasn't hearing me".
 * Wrong notes must NOT be rescued: that would silently grade mistakes as
 * correct. The thresholds here mirror the measurements behind
 * [PolyPitchDetector.RESCUE_FRACTION].
 */
class PolyPitchDetectorRescueTest {

    private val sr = 44100
    private val frame = 4096
    private val amps = doubleArrayOf(1.0, 0.52, 0.30, 0.17, 0.10, 0.06, 0.035)

    /** Additive piano-ish tone per (midi, gain); several notes sound together. */
    private fun synth(notes: List<Pair<Int, Double>>): FloatArray {
        val out = DoubleArray(frame)
        for ((midi, gain) in notes) {
            val f0 = Pitch.midiToHz(midi.toDouble())
            for (h in amps.indices) {
                val f = f0 * (h + 1)
                if (f > sr * 0.45) continue
                for (i in 0 until frame) out[i] += gain * amps[h] * sin(2.0 * PI * f * i / sr) * exp(-0.7 * h * i / sr)
            }
        }
        return FloatArray(frame) { out[it].toFloat() }
    }

    private fun melody(prefer: Int?, vararg notes: Pair<Int, Double>): PolyPitchDetector.Melody? =
        PolyPitchDetector(sr, frame).melodyWithClarity(synth(notes.toList()), 0, prefer = prefer)

    @Test
    fun `a melody drowned by a loud bass is rescued`() {
        // Two hands: bass C3 under melody A5, bass struck up to 3x louder.
        for (bassGain in doubleArrayOf(1.0, 2.0, 3.0)) {
            val got = melody(prefer = 81, 48 to bassGain, 81 to 1.0)
            assertEquals("bassGain=$bassGain", 81, got?.midi)
        }
    }

    @Test
    fun `a melody drowned by a bass reads as the bass without the rescue`() {
        // Same frames as above, no expected note supplied: the blind reader
        // picks the dominant bass. This is what the old live path did.
        var bassWon = 0
        for (bassGain in doubleArrayOf(2.0, 3.0)) {
            val got = melody(prefer = null, 48 to bassGain, 81 to 1.0)
            if (got?.midi == 48) bassWon++
        }
        assertTrue("the blind reader should lose the melody here", bassWon > 0)
    }

    @Test
    fun `a fresh melody under a still-ringing higher note is rescued`() {
        // Pedal: the previous note (C6) rings on, louder than the new strike
        // (E5); the blind reader reports the ringing note, the rescue the melody.
        assertEquals(76, melody(prefer = 76, 84 to 1.5, 76 to 1.0)?.midi)
    }

    @Test
    fun `a note a fifth below the expected is not rescued`() {
        val got = melody(prefer = 76, 69 to 1.0)
        assertTrue("fifth below must not read as the expected note, got ${got?.midi}", got?.midi != 76)
    }

    @Test
    fun `a note two octaves below the expected is not rescued`() {
        val got = melody(prefer = 81, 57 to 1.0)
        assertTrue("two octaves below must not read as the expected note, got ${got?.midi}", got?.midi != 81)
    }

    @Test
    fun `an unrelated wrong note is not rescued`() {
        val got = melody(prefer = 81, 66 to 1.0)
        assertTrue("unrelated note must not read as the expected note, got ${got?.midi}", got?.midi != 81)
    }

    @Test
    fun `silence is never rescued`() {
        assertEquals(null, PolyPitchDetector(sr, frame).melodyWithClarity(FloatArray(frame), 0, prefer = 81))
    }
}
