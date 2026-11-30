package com.notecoach.shared.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TuningCalibratorTest {

    private fun frame(midi: Double?, rms: Double = 0.05, clarity: Double = 0.9) =
        PitchFrame(tsMs = 0L, rms = rms, midi = midi, cents = 0.0, clarity = clarity)

    private fun feed(cal: TuningCalibrator, midi: Double?, n: Int, rms: Double = 0.05) {
        repeat(n) { cal.onFrame(frame(midi, rms = rms)) }
    }

    @Test
    fun capturesAStableStrikeAndAdvances() {
        val cal = TuningCalibrator(targets = listOf(69, 71), samplesPerKey = 4)
        assertEquals(69, cal.currentTarget)
        feed(cal, 69.3, 4)
        assertEquals(1, cal.capturedCount)
        assertEquals(71, cal.currentTarget)
        val anchor = cal.profile()!!.anchors.getValue(69)
        assertEquals(30.0, anchor.centsDev, 0.5)
    }

    @Test
    fun anOffKeyNoteResetsTheRun() {
        val cal = TuningCalibrator(targets = listOf(69), samplesPerKey = 4)
        feed(cal, 69.2, 3)
        feed(cal, 60.0, 1)   // a different key entirely
        feed(cal, 69.2, 3)   // only 3 clean frames since the reset
        assertEquals(0, cal.capturedCount)
        feed(cal, 69.2, 1)   // one more completes the run
        assertEquals(1, cal.capturedCount)
    }

    @Test
    fun silenceResetsTheRun() {
        val cal = TuningCalibrator(targets = listOf(69), samplesPerKey = 4)
        feed(cal, 69.2, 3)
        feed(cal, null, 1)          // no detection
        feed(cal, 69.2, 3, rms = 0.001)  // below silence gate
        assertEquals(0, cal.capturedCount)
        feed(cal, 69.2, 4)
        assertEquals(1, cal.capturedCount)
    }

    @Test
    fun octaveSlipsAreFoldedOntoTheTarget() {
        // Detector reports 57 while the student struck 69 (period doubling).
        val cal = TuningCalibrator(targets = listOf(69), samplesPerKey = 4)
        feed(cal, 57.1, 4)
        assertEquals(1, cal.capturedCount)
        val anchor = cal.profile()!!.anchors.getValue(69)
        assertEquals(10.0, anchor.centsDev, 1.0)
    }

    @Test
    fun toleranceBoundary() {
        val cal = TuningCalibrator(targets = listOf(69), samplesPerKey = 2)
        feed(cal, 69.44, 2)   // 44 cents sharp: inside ±45, captured
        assertEquals(1, cal.capturedCount)

        val cal2 = TuningCalibrator(targets = listOf(69), samplesPerKey = 2)
        feed(cal2, 69.47, 5)  // 47 cents: outside tolerance, rejected every time
        assertEquals(0, cal2.capturedCount)
    }

    @Test
    fun medianDefeatsSingleFrameWobble() {
        val cal = TuningCalibrator(targets = listOf(69), samplesPerKey = 4)
        // All within tolerance: (10, 44, 20, 30) -> median 25, not 26.
        listOf(69.1, 69.44, 69.2, 69.3).forEach { cal.onFrame(frame(it)) }
        assertEquals(25.0, cal.profile()!!.anchors.getValue(69).centsDev, 0.001)
    }

    @Test
    fun skipAndRedoBehave() {
        val cal = TuningCalibrator(targets = listOf(69, 71), samplesPerKey = 2)
        cal.skipTarget()
        assertEquals(71, cal.currentTarget)
        feed(cal, 71.2, 2)
        assertTrue(cal.done)
        assertNotNull(cal.profile())
        assertNull(cal.profile()!!.anchors[69]) // skipped key has no anchor

        val cal2 = TuningCalibrator(targets = listOf(69, 71), samplesPerKey = 2)
        feed(cal2, 69.1, 2)
        assertEquals(71, cal2.currentTarget)
        cal2.recaptureLast()
        assertEquals(69, cal2.currentTarget)
        assertEquals(0, cal2.capturedCount)
    }

    @Test
    fun profileIsNullWhenNothingWasCaptured() {
        val cal = TuningCalibrator(targets = listOf(69), samplesPerKey = 2)
        cal.skipTarget()
        assertTrue(cal.done)
        assertNull(cal.profile())
    }

    @Test
    fun progressReportsCountsAndLiveCents() {
        val cal = TuningCalibrator(targets = listOf(69, 71), samplesPerKey = 4)
        cal.onFrame(frame(69.3))
        val p = cal.progress()
        assertEquals(69, p.target)
        assertEquals(0, p.capturedCount)
        assertEquals(2, p.total)
        assertEquals(30.0, p.liveCents!!, 0.01)
        feed(cal, 69.3, 3)
        assertEquals(1, cal.progress().capturedCount)
        assertEquals(71, cal.progress().target)
    }
}
