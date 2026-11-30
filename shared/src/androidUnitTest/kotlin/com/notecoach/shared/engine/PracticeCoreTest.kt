package com.notecoach.shared.engine

import com.notecoach.shared.audio.MicStream
import com.notecoach.shared.audio.PitchFrame
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.Verdict
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The practice core against a fake microphone: the full session contract —
 * melody grading, accompaniment ignoring, mode switching, loops, the heard
 * line, the report — identically on every platform the core compiles for.
 */
class PracticeCoreTest {

    /** Melody A5 G5 A5 D5 over bass C3 G3 C3 G3 — a two-hand miniature. */
    private fun twoHanded(): ReferenceScore = ReferenceScore(
        "twoHands", 100,
        listOf(
            NoteEvent(48, 0.0, 600.0), NoteEvent(81, 0.0, 600.0),
            NoteEvent(55, 600.0, 600.0), NoteEvent(79, 600.0, 600.0),
            NoteEvent(48, 1200.0, 600.0), NoteEvent(81, 1200.0, 600.0),
            NoteEvent(55, 1800.0, 600.0), NoteEvent(74, 1800.0, 600.0),
        ),
    )

    private val noMic = object : MicStream {
        override val frames: Flow<PitchFrame> = emptyFlow()
        override fun start(scope: CoroutineScope) = true
        override fun stop() {}
    }

    private fun core() = PracticeCore(twoHanded(), melodyLine = true, tuning = null, mic = noMic)

    private fun frame(ts: Long, midi: Double?, rms: Double = 0.1, strike: Int? = null) =
        PitchFrame(ts, rms, midi, 0.0, 0.9, strikeMidi = strike)

    @Test
    fun aFullSessionGradesMelodyIgnoresBassAndReports() {
        val c = core()
        c.beginSessionWithoutMic()
        var t = System.currentTimeMillis()

        // Left hand alone: the bass is in the score but is not the melody.
        c.onFrame(frame(t, 48.0, strike = 48))
        assertNull("accompaniment must produce no verdict", c.lastEvent.value)
        assertEquals(0, c.cursor.value)
        assertEquals("but it is still shown as heard", 48, c.latestHeard.value?.midi)

        // Right hand joins: the first melody note is correct.
        t += 200
        c.onFrame(frame(t, 81.0, strike = 81))
        assertEquals(Verdict.CORRECT, c.lastEvent.value?.verdict)
        assertEquals(1, c.cursor.value)

        // A genuinely wrong note is judged.
        t += 200
        c.onFrame(frame(t, 66.0, strike = 66))
        assertEquals(Verdict.WRONG_NOTE, c.lastEvent.value?.verdict)
        assertEquals(1, c.cursor.value)

        // The rest of the melody, both hands sounding.
        t += 200; c.onFrame(frame(t, 55.0, strike = 55)) // bass beat 2 — ignored
        t += 200; c.onFrame(frame(t, 79.0, strike = 79)) // melody 2 — correct
        t += 200; c.onFrame(frame(t, 48.0, strike = 48)) // bass beat 3 — ignored
        t += 200; c.onFrame(frame(t, 81.0, strike = 81)) // melody 3 — correct
        t += 200; c.onFrame(frame(t, 74.0, strike = 74)) // melody 4 — correct, song finishes

        assertTrue("song must be finished", c.finished)
        val report = c.report.value
        assertNotNull("finish must build the report", report)
        assertEquals(4, report!!.correct)
        assertEquals(1, report.wrongNote)
        assertEquals(0, report.missed)
        assertEquals(5, report.totalStrikes)
        assertEquals("best run of consecutive correct notes", 3, report.bestRun)
    }

    @Test
    fun repeatedStrikesOfTheSamePitchAreEachJudged() {
        val score = ReferenceScore("reps", 100, listOf(NoteEvent(81, 0.0, 600.0), NoteEvent(81, 600.0, 600.0)))
        val c = PracticeCore(score, tuning = null, mic = noMic)
        c.beginSessionWithoutMic()
        var t = System.currentTimeMillis()
        c.onFrame(frame(t, 81.0, strike = 81))
        assertEquals(1, c.cursor.value)
        t += 200
        c.onFrame(frame(t, 81.0, strike = 81)) // fresh strike, same pitch
        assertEquals("the repeated note must be judged", 2, c.cursor.value)
        assertTrue(c.finished)
    }

    @Test
    fun sustainedRingingAloneNeverStrikes() {
        val c = core()
        c.beginSessionWithoutMic()
        var t = System.currentTimeMillis()
        repeat(20) {
            c.onFrame(frame(t, 81.0)) // ringing, no strikeMidi
            t += 23
        }
        assertEquals(0, c.cursor.value)
        assertNull(c.lastEvent.value)
    }

    @Test
    fun followModeStillMovesTheStaffPlayhead() {
        val c = core()
        c.beginSessionWithoutMic()
        c.strictChecking = false
        assertEquals(0, c.cursor.value)
        c.onFrame(frame(System.currentTimeMillis(), 81.0, strike = 81))
        assertNull("no verdict expected in follow mode", c.lastEvent.value)
        assertEquals("silent advance must move the playhead", 1, c.cursor.value)
        assertEquals(600L, c.timeMs.value)
    }

    @Test
    fun flappingSustainedReadingsDoNotUpdateTheHeardLine() {
        val c = core()
        c.beginSessionWithoutMic()
        var t = System.currentTimeMillis()
        val flap = listOf(81.0, 80.0, 79.0)
        repeat(12) {
            c.onFrame(frame(t, flap[it % 3]))
            t += 23
        }
        assertNull("flapping readings must not show as heard", c.latestHeard.value)
        repeat(5) {
            c.onFrame(frame(t, 76.0))
            t += 23
        }
        assertEquals("a stable reading counts as heard", 76, c.latestHeard.value?.midi)
        c.onFrame(frame(t, 81.0, strike = 81))
        assertEquals("a strike always updates immediately", 81, c.latestHeard.value?.midi)
    }

    @Test
    fun diagnosticsCaptureStrikesAndVerdicts() {
        val c = core()
        val lines = ArrayList<String>()
        c.attachDiagnostics(object : DiagWriter {
            override fun line(text: String) { lines.add(text) }
            override fun close() {}
        })
        c.beginSessionWithoutMic()
        c.onFrame(frame(System.currentTimeMillis(), 81.0, strike = 81))
        c.stopSession()
        assertTrue("log must have a header: $lines", lines.firstOrNull()?.startsWith("#") == true)
        assertTrue("log must record the strike", lines.any { it.startsWith("S,") })
        assertTrue("log must record the verdict", lines.any { it.startsWith("E,") })
        assertTrue(lines.any { it.contains(Verdict.CORRECT.name) })
    }
}
