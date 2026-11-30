package com.notecoach.shared.score

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mirrors the Python matcher semantics; regression-protects the port. */
class ScoreCoreTest {

    private fun ev(t: Double, vararg midi: Int) = ScEvent(t, midi.toSet())

    @Test
    fun gradeExact() {
        assertEquals("correct" to "", grade(listOf(60, 64), listOf(60, 64)))
    }

    @Test
    fun gradeMissingExtraWrong() {
        assertEquals("missing", grade(listOf(60, 64, 67), listOf(60, 64)).first)
        assertEquals("extra", grade(listOf(60, 64), listOf(60, 64, 65)).first)
        assertEquals("wrong", grade(listOf(60, 64), listOf(60, 65)).first)
    }

    @Test
    fun gradeOctaveOnly() {
        assertTrue(grade(listOf(60, 64), listOf(72, 76)).first == "octave")
    }

    @Test
    fun matchLoosePauseIsFree() {
        val exp = listOf(ev(0.0, 60, 64), ev(2.0, 67, 72))
        val det = listOf(ev(0.05, 60, 64), ev(7.5, 67, 72))
        val v = matchLoose(exp, det)
        assertEquals(listOf("correct", "correct"), v.map { it.label })
    }

    @Test
    fun matchLooseEarlyIsUnexpected() {
        val exp = listOf(ev(10.0, 60, 64))
        val det = listOf(ev(8.0, 60, 64), ev(10.1, 60, 64))
        val v = matchLoose(exp, det)
        assertEquals(listOf("unexpected", "correct"), v.map { it.label })
    }

    @Test
    fun matchLooseTrailingUnexpected() {
        val exp = listOf(ev(0.0, 60, 64))
        val det = listOf(ev(0.1, 60, 64), ev(12.0, 72))
        val v = matchLoose(exp, det)
        assertEquals(listOf("correct", "unexpected"), v.map { it.label })
    }

    @Test
    fun matchLooseMissingAndOctave() {
        // first chord never played -> missing; second chord is graded against
        // the only detection -> wrong (octave-only requires BOTH sides to line up
        // in octaves; {60,64} vs {79,84} is not octave-only).
        val exp = listOf(ev(0.0, 60, 64), ev(2.0, 67, 72))
        val det = listOf(ev(2.1, 79, 84))
        val v = matchLoose(exp, det)
        assertEquals(listOf("wrong", "missing"), v.map { it.label })
        assertEquals(setOf(60, 64), v[0].expected)
        assertEquals(setOf(79, 84), v[0].played)
        assertEquals(setOf(67, 72), v[1].expected)
        assertTrue(v[1].played.isEmpty())
    }

    @Test
    fun matchLooseOneDetectedServesNextChord() {
        // A chord is graded by its nearest detection inside the window; a
        // detection more than back_s before a chord is consumed as "unexpected".
        val exp = listOf(ev(0.0, 60, 64), ev(4.0, 67, 72))
        val det = listOf(ev(0.1, 60, 64), ev(0.4, 60, 64), ev(4.1, 67, 72))
        val v = matchLoose(exp, det)
        assertEquals(listOf("correct", "unexpected", "correct"), v.map { it.label })
    }

    @Test
    fun summarizeMatchesServerContract() {
        val v = matchLoose(
            listOf(ev(0.0, 60, 64), ev(2.0, 67, 72)),
            listOf(ev(0.05, 60, 64), ev(2.1, 79, 84)),
        )
        val s = summarize(v, 2)
        assertEquals(1, s.chordsCorrect)
        assertEquals(0.5, s.chordAccuracy, 1e-9)
        assertEquals(2, s.notesCorrect)
        assertEquals(4, s.notesTotal)
        assertEquals(0.5, s.notesAccuracy, 1e-9)
    }
}