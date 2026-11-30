package com.notecoach.shared.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TuningProfileTest {

    private fun profile(vararg anchors: Pair<Int, Double>, clarity: Double = 0.9) =
        TuningProfile("test", 123L, anchors.associate { it.first to TuningProfile.Anchor(it.second, clarity) })

    @Test
    fun exactAtAnchor() {
        val p = profile(69 to 25.0)
        assertEquals(25.0, p.centsAt(69.0), 0.001)
        assertEquals(69.0, p.correct(69.25), 0.001)
    }

    @Test
    fun interpolatesBetweenAnchors() {
        val p = profile(69 to 20.0, 81 to 40.0)
        assertEquals(30.0, p.centsAt(75.0), 0.001)
        assertEquals(20.0 + (40.0 - 20.0) * (2.0 / 12.0), p.centsAt(71.0), 0.001)
    }

    @Test
    fun holdsFlatOutsideTheEnds() {
        val p = profile(48 to -15.0, 72 to 10.0)
        assertEquals(-15.0, p.centsAt(21.0), 0.001)
        assertEquals(10.0, p.centsAt(108.0), 0.001)
    }

    @Test
    fun aSixtyCentDetunedPianoStillBinsToTheRightKey() {
        // Whole keyboard a semitone-ish sharp: key 70 reads as raw 70.6,
        // which naive rounding would map to 71 — the wrong note every time.
        val p = profile(69 to 60.0, 70 to 60.0, 71 to 60.0)
        assertEquals(70, Math.round(p.correct(70.6)).toInt())
        assertEquals(69, Math.round(p.correct(69.6)).toInt())
        // Without correction the same reading lands on the wrong key:
        assertEquals(71, Math.round(70.6).toInt())
    }

    @Test
    fun clarityFloorTracksWorstAnchorAndStaysClamped() {
        assertEquals(0.78f, profile(69 to 0.0, clarity = 0.9).clarityFloor, 0.001f)
        assertEquals(0.45f, profile(69 to 0.0, clarity = 0.5).clarityFloor, 0.001f)
        assertEquals(0.8f, profile(69 to 0.0, clarity = 0.99).clarityFloor, 0.001f)
    }

    @Test
    fun jsonRoundTrip() {
        val p = TuningProfile(
            "Living room", 456L,
            mapOf(69 to TuningProfile.Anchor(12.5, 0.88), 45 to TuningProfile.Anchor(-8.0, 0.71)),
        )
        val back = TuningProfile.fromJson(p.toJson())
        assertEquals(p.name, back.name)
        assertEquals(p.createdAtMs, back.createdAtMs)
        assertEquals(p.anchors, back.anchors)
    }

    @Test
    fun targetSetsCoverTheKeyboard() {
        val full = TuningProfile.fullTargets()
        val quick = TuningProfile.quickTargets()
        // C3..C6: the range a phone microphone hears reliably from an acoustic
        // piano. Calibration starting at A0 stalled because the mic only picked
        // up noise down there.
        assertEquals(22, full.size)
        assertEquals(48, full.first())
        assertEquals(84, full.last())
        assertTrue(full.all { it % 12 in intArrayOf(0, 2, 4, 5, 7, 9, 11) })
        assertEquals(6, quick.size)
        assertEquals(48, quick.first())
        assertTrue(quick.all { it in full })
    }
}
