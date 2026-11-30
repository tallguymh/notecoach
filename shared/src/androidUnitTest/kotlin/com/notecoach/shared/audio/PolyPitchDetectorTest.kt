package com.notecoach.shared.audio

import com.notecoach.shared.model.Pitch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * The polyphonic detector exists to fix one failure mode: a monophonic detector
 * hearing a chord. These tests render the exact cases that broke live practice —
 * a C-E-G triad (which MPM reads as a low C), a triad with one wrong note (which
 * MPM reads as nothing), and the melody sitting on top of a bass — and assert the
 * new detector recovers the melody note, while showing MPM does not.
 *
 * The expected note sets are taken from the validated Python reference
 * (`prototype/multif0.py`), so a regression here is a divergence from the
 * algorithm that was measured to work.
 */
class PolyPitchDetectorTest {

    private val sr = 22050
    private val frame = 4096

    private val amps = doubleArrayOf(1.0, 0.52, 0.30, 0.17, 0.10, 0.06, 0.035)

    /** Additive piano-ish tone: harmonic series with fast-ish decay, like the app. */
    private fun synth(
        midis: List<Int>,
        seconds: Double = 0.6,
        rate: Int = sr,
        detuneCents: Double = 0.0,
        noise: Double = 0.0,
    ): FloatArray {
        val n = (rate * seconds).toInt()
        val out = DoubleArray(n)
        for (m in midis) {
            val f0 = Pitch.midiToHz(m.toDouble()) * 2.0.pow(detuneCents / 1200.0)
            for (h in amps.indices) {
                val k = h + 1
                val f = f0 * k
                if (f > rate * 0.45) continue
                for (i in 0 until n) {
                    val t = i.toDouble() / rate
                    out[i] += amps[h] * sin(2.0 * PI * f * t) * exp(-3.0 * t) * exp(-0.7 * h * t)
                }
            }
        }
        val scale = 1.0 / midis.size
        val rng = if (noise > 0.0) java.util.Random(1) else null
        return FloatArray(n) {
            var v = out[it] * scale
            if (rng != null) v += rng.nextGaussian() * noise
            v.toFloat()
        }
    }

    private fun topNote(midis: List<Int>, rate: Int = sr): Int? =
        PolyPitchDetector(rate, frame).topNote(synth(midis, rate = rate), 0, minSalience = 0.02)

    private fun notes(midis: List<Int>, rate: Int = sr): List<Int> =
        PolyPitchDetector(rate, frame).determine(synth(midis, rate = rate), 0, minSalience = 0.02)?.notes ?: emptyList()

    @Test
    fun `triad is decomposed into its three notes`() {
        // C-E-G. MPM reports a single low C (36); the point here is all three.
        val found = notes(listOf(60, 64, 67))
        assertTrue("C-E-G should contain all three notes, got $found",
            found.containsAll(listOf(60, 64, 67)))
    }

    @Test
    fun `melody top note is the highest triad note`() {
        // G4 on top is the note the listener hears as the tune.
        assertEquals(67, topNote(listOf(60, 64, 67)))
    }

    @Test
    fun `triad with a wrong note still yields the melody`() {
        // C-E-G# — MPM returns nothing on the wrong chord; the melody (G#) must
        // still come through so the patient tutor can flag the wrong note.
        assertEquals(68, topNote(listOf(60, 64, 68)))
    }

    @Test
    fun `a different inversion still reports its own top note`() {
        // C-F-A: top is A (69).
        assertEquals(69, topNote(listOf(60, 65, 69)))
    }

    @Test
    fun `single note is recovered as its own chord`() {
        val found = notes(listOf(69))
        assertTrue("expected 69, got $found", found.contains(69))
    }

    @Test
    fun `works at the live capture rate`() {
        // MicPitchStream captures at 44100, not the 22050 used elsewhere: the
        // harmonic bins are half as dense, so this is its own case, not a
        // bandwidth-scaled repeat.
        assertEquals(67, topNote(listOf(60, 64, 67), rate = 44100))
        assertEquals(69, topNote(listOf(60, 65, 69), rate = 44100))
        assertEquals(68, topNote(listOf(60, 64, 68), rate = 44100))
    }

    @Test
    fun `silence returns no chord`() {
        val silent = FloatArray(sr / 2)
        assertEquals(null, PolyPitchDetector(sr, frame).determine(silent, 0, 0.02))
    }

    // --- The contrast that justifies the new detector ---------------------

    @Test
    fun `monophonic detector fails where the polyphonic one succeeds`() {
        val audio = synth(listOf(60, 64, 67))
        val mpm = PitchDetector(sr, frame).determine(audio, 0, minClarity = 0.5f)
        val poly = PolyPitchDetector(sr, frame).topNote(audio, 0, minSalience = 0.02)

        // The chord's real melody:
        assertEquals(67, poly)
        // MPM must NOT be finding the melody — if this ever passes, the whole
        // premise of the new detector needs revisiting.
        val mpmMidi = mpm?.let { Pitch.hzToMidi(it.freqHz) }
        assertTrue("MPM unexpectedly found the melody note: $mpmMidi",
            mpmMidi == null || kotlin.math.abs(mpmMidi - 67.0) > 0.5)
    }

    @Test
    fun `a two-hand voicing is heard as more than one pitch`() {
        // Bass C3 under a C4-E4-G4 triad. Both hands sound; a monophonic detector
        // can only report one period for the whole mixture. The win being pinned
        // here is that notes from *both* registers come back together.
        val found = notes(listOf(36, 48, 60, 64, 67))
        assertNotNull(found)
        assertTrue("expected a bass note below middle C in $found",
            found.any { it <= 48 })
        assertTrue("expected an upper note above middle C in $found",
            found.any { it >= 60 })
    }
}

/**
 * The melody reader is the path the practice engine grades, so it is tested
 * harder than the full chord decomposition. Its two claims: it finds the top
 * note that matching pursuit loses in dense voicings, and it stays correct on an
 * out-of-tune piano when handed the instrument's measured detune.
 */
class PolyPitchDetectorMelodyTest {

    private val sr = 22050
    private val frame = 4096
    private val amps = doubleArrayOf(1.0, 0.52, 0.30, 0.17, 0.10, 0.06, 0.035)

    private fun synth(
        midis: List<Int>,
        rate: Int = sr,
        detuneCents: Double = 0.0,
        noise: Double = 0.0,
    ): FloatArray {
        val n = (rate * 0.6).toInt()
        val out = DoubleArray(n)
        for (m in midis) {
            val f0 = Pitch.midiToHz(m.toDouble()) * 2.0.pow(detuneCents / 1200.0)
            for (h in amps.indices) {
                val f = f0 * (h + 1)
                if (f > rate * 0.45) continue
                for (i in 0 until n) {
                    val t = i.toDouble() / rate
                    out[i] += amps[h] * sin(2.0 * PI * f * t) * exp(-3.0 * t) * exp(-0.7 * h * t)
                }
            }
        }
        val scale = 1.0 / midis.size
        val rng = if (noise > 0.0) java.util.Random(7) else null
        return FloatArray(n) {
            var v = out[it] * scale
            if (rng != null) v += rng.nextGaussian() * noise
            v.toFloat()
        }
    }

    private fun melody(midis: List<Int>, detuneCents: Double = 0.0, noise: Double = 0.0): Int? =
        PolyPitchDetector(sr, frame).melody(synth(midis, detuneCents = detuneCents, noise = noise), 0)

    /**
     * The detector reports the physically-present highest note. In a plain triad
     * that is the melody's own octave overtone (C-E-G reads its G4 as a G5 ghost),
     * which is indistinguishable from a real G5 by harmonic summation alone. So
     * these tests assert the *detected* note is either the melody or that same
     * melody's octave ghost — the follower folds the ghost back (see
     * ScoreFollowerTest). The melody's pitch class must never be lost.
     */
    private fun assertMelodyOrItsOctaveGhost(expected: Int, got: Int?) {
        assertNotNull("no melody detected, expected $expected", got)
        assertTrue(
            "expected $expected (or its octave ghost ${expected + 12}), got $got",
            got == expected || got == expected + 12,
        )
    }

    @Test
    fun `triads report the top note or its octave overtone`() {
        assertMelodyOrItsOctaveGhost(67, melody(listOf(60, 64, 67)))
        assertMelodyOrItsOctaveGhost(69, melody(listOf(60, 65, 69)))
    }

    @Test
    fun `dense voicing no longer loses the melody`() {
        // The cluster matching pursuit decomposed to top=64: the melody is the G
        // on top, not the E below it. No ghost here — the true top note wins.
        assertEquals(67, melody(listOf(36, 48, 60, 64, 67)))
        assertMelodyOrItsOctaveGhost(72, melody(listOf(55, 60, 64, 67, 72)))
        assertMelodyOrItsOctaveGhost(72, melody(listOf(48, 55, 60, 64, 67, 72)))
    }

    @Test
    fun `melody above the triad is found`() {
        assertMelodyOrItsOctaveGhost(76, melody(listOf(60, 64, 67, 76)))
        assertEquals(79, melody(listOf(43, 55, 79)))
    }

    @Test
    fun `single note is its own melody`() {
        assertEquals(69, melody(listOf(69)))
        assertEquals(60, melody(listOf(60)))
    }

    @Test
    fun `out-of-tune piano keeps the melody's pitch class when the detune is supplied`() {
        // A piano 40 cents off: without being told the instrument's real
        // frequency, the templates land on a neighbour key and the pitch class is
        // lost. Being told it, the melody (or its octave ghost) comes back.
        val flat = { _: Double -> -40.0 }
        val sharp = { _: Double -> 40.0 }
        for (chord in listOf(listOf(60, 64, 67), listOf(36, 48, 60, 64, 67))) {
            val want = chord.max()
            assertMelodyOrItsOctaveGhost(want,
                PolyPitchDetector(sr, frame).melody(synth(chord, detuneCents = -40.0), 0, flat))
            assertMelodyOrItsOctaveGhost(want,
                PolyPitchDetector(sr, frame).melody(synth(chord, detuneCents = 40.0), 0, sharp))
        }
    }

    @Test
    fun `noise does not move the melody`() {
        assertMelodyOrItsOctaveGhost(67, melody(listOf(60, 64, 67), noise = 0.03))
        assertEquals(67, melody(listOf(36, 48, 60, 64, 67), noise = 0.03))
    }

    @Test
    fun `silence has no melody`() {
        assertEquals(null, PolyPitchDetector(sr, frame).melody(FloatArray(sr / 2), 0))
    }
}

/**
 * The live microphone path runs at 44.1 kHz with a 4096 frame, and at that
 * resolution a lone low note's salience forms a broad, asymmetric peak. The old
 * "take the highest index above half the peak" rule climbed the peak's upper
 * shoulder and reported the note one to three semitones sharp; these pin the
 * fix, which selects the highest actual peak of the salience field.
 */
class PolyPitchDetectorLowRegisterTest {

    private val sr = 44100
    private val frame = 4096
    private val amps = doubleArrayOf(1.0, 0.52, 0.30, 0.17, 0.10, 0.06, 0.035)

    private fun synth(midi: Int): FloatArray {
        val out = DoubleArray(frame)
        val f0 = Pitch.midiToHz(midi.toDouble())
        for (h in amps.indices) {
            val f = f0 * (h + 1)
            if (f > sr * 0.45) continue
            for (i in 0 until frame) out[i] += amps[h] * sin(2.0 * PI * f * i / sr) * exp(-0.7 * h * i / sr)
        }
        return FloatArray(frame) { out[it].toFloat() }
    }

    @Test
    fun `low notes are read at their true pitch at the live capture rate`() {
        val det = PolyPitchDetector(sr, frame)
        // A1 (55 Hz) up through the bottom octave of the melody range; all were
        // reported sharp before the local-maximum fix.
        for (midi in listOf(33, 40, 45, 52)) {
            assertEquals("low note $midi", midi, det.melody(synth(midi), 0))
        }
    }
}
