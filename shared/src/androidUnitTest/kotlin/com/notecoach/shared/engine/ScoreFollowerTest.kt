package com.notecoach.shared.engine

import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.PlayedNote
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoreFollowerTest {

    /** A 16-note ascending two-octave scale, one note every 600 ms. */
    private fun scale(): ReferenceScore {
        val pitches = intArrayOf(60, 62, 64, 65, 67, 69, 71, 72, 74, 76, 77, 79, 81, 83, 84, 86)
        return ReferenceScore(
            "scale", 100,
            pitches.mapIndexed { i, p -> NoteEvent(midi = p, startMs = i * 600.0, durationMs = 600.0) },
        )
    }

    @Test
    fun theStudentIsWaitedForNoMatterHowLateTheStrikeIs() {
        val f = ScoreFollower(scale())
        // The first note started at 0 ms, but the student only plays at 10 minutes.
        // The follower never marks anything missed by time; the strike is correct.
        val events = f.onStrike(PlayedNote(600_000, 60, 0.0))
        assertEquals(Verdict.CORRECT, events.single().verdict)
        assertEquals(1, f.cursor)
        assertEquals("playhead follows the waited-for note", 600.0, f.followMs, 0.001)
    }

    @Test
    fun aSingleStrayNoteDoesNotTeleportTheCursor() {
        val f = ScoreFollower(scale())
        val events = f.onStrike(PlayedNote(1000, 50, 0.0))
        assertEquals(Verdict.WRONG_NOTE, events.single().verdict)
        assertEquals(0, f.cursor)
        assertEquals("staff waits at the first note", 0.0, f.followMs, 0.001)
    }

    @Test
    fun wrongNoteAtTheSpotStaysWrongNote() {
        val f = ScoreFollower(scale())
        // Two wrong attempts, neither lining up anywhere in the song.
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(0, 61, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(500, 66, 0.0)).single().verdict)
        assertEquals(0, f.cursor)
    }

    @Test
    fun playingAheadIntheSongIsDetectedAndTheCursorJumpsThere() {
        val f = ScoreFollower(scale())
        // The student skips the opening and plays scale notes 9, 10, 11 and 12
        // (74, 76, 77, 79). One, two or three notes are not a pattern — they
        // stay wrong notes — but the fourth makes a run, and recovery lands.
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(5000, 74, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(5500, 76, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(6000, 77, 0.0)).single().verdict)
        assertEquals(0, f.cursor)

        val fourth = f.onStrike(PlayedNote(6500, 79, 0.0))
        // Recovery: everything jumped over on the way forward is recorded
        // missed, then the matching note itself is correct. The matched run
        // (notes 8..11) was already heard, so the gap is only notes 0..7.
        assertTrue(fourth.dropLast(1).all { it.verdict == Verdict.MISSED })
        assertEquals(8, fourth.dropLast(1).size)
        assertEquals(Verdict.CORRECT, fourth.last().verdict)
        assertTrue(fourth.last().message.contains("Back on track"))
        assertTrue(fourth.last().message.contains("drifted"))
        assertTrue("the drift must name the bar it left", fourth.last().message.contains("bar 1"))
        assertEquals(12, f.cursor) // landed after the matched note (index 11)
    }

    @Test
    fun twoMatchingNotesAloneDoNotTeleportTheCursor() {
        // The old rule jumped on a 2-note match, which in a repetitive piece
        // matched dozens of places and misread the cursor between
        // similar-sounding sections — the exact complaint from a real piano.
        val f = ScoreFollower(scale())
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(5000, 74, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(5600, 76, 0.0)).single().verdict)
        assertEquals(0, f.cursor)
    }

    @Test
    fun threeMatchingNotesAloneDoNotTeleportTheCursor() {
        // Even three notes in a row that happen to match a similar-sounding
        // passage elsewhere are not drift evidence in strict mode: a real
        // piano session showed three-note runs skipping the cursor between
        // look-alike sections.
        val f = ScoreFollower(scale())
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(5000, 74, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(5500, 76, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(6000, 77, 0.0)).single().verdict)
        assertEquals(0, f.cursor)
    }

    @Test
    fun replayingEarlierInTheSongMovesBackWithoutMisses() {
        val f = ScoreFollower(scale())
        // Play the first thirteen notes so the cursor sits at index 13 (expects 83).
        val scaleNotes = scale().notes
        for (i in 0..12) f.onStrike(PlayedNote(i * 600L, scaleNotes[i].midi, 0.0))
        assertEquals(13, f.cursor)

        // The student goes back to replay from note 3 (64). Three notes there
        // are just wrong notes at the current spot; the fourth confirms it.
        // (Pitches chosen so no strike is an octave of the awaited note — an
        // octave error legitimately advances with a warning.)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(8000, 64, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(8500, 65, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(9000, 67, 0.0)).single().verdict)
        assertEquals(13, f.cursor)

        val confirm = f.onStrike(PlayedNote(9500, 69, 0.0))
        assertEquals("a backward jump must not penalise already-played notes", 1, confirm.size)
        assertEquals(Verdict.CORRECT, confirm.single().verdict)
        assertTrue(confirm.single().message.contains("earlier"))
        assertEquals(6, f.cursor)
    }

    @Test
    fun recoveryIsSuppressedBrieflyToPreventCascadeJumps() {
        val f = ScoreFollower(scale())
        f.onStrike(PlayedNote(5000, 74, 0.0))  // wrong note, no run yet
        f.onStrike(PlayedNote(5500, 76, 0.0)) // still only a pair
        f.onStrike(PlayedNote(6000, 77, 0.0)) // three — not enough in strict mode
        val recovered = f.onStrike(PlayedNote(6500, 79, 0.0)) // run of 4 -> recovery, cursor 12
        assertEquals(Verdict.CORRECT, recovered.last().verdict)
        assertEquals(12, f.cursor)

        // Within the cooldown another mismatching strike stays a wrong note.
        val soon = f.onStrike(PlayedNote(7500, 86, 0.0))
        assertEquals(Verdict.WRONG_NOTE, soon.single().verdict)
        assertEquals(12, f.cursor)

        // After the cooldown, the note at the current spot grades normally again.
        f.onStrike(PlayedNote(11000, 81, 0.0)) // matches index 12 -> correct, in place
        assertEquals(13, f.cursor)
    }

    @Test
    fun octaveErrorAdvancesWithAWarning() {
        val f = ScoreFollower(scale())
        // Playing a LOWER octave of the expected note (the expected is 60, the
        // strike is 48) is a real mistake, not an overtone artifact, so it warns.
        val events = f.onStrike(PlayedNote(0, 48, 0.0))
        assertEquals(Verdict.WRONG_OCTAVE, events.single().verdict)
        assertEquals(1, f.cursor)
    }

    @Test
    fun playingAnOctaveAboveTheExpectedNoteIsTreatedAsItsOvertone() {
        // The polyphonic melody reader can report a correctly-played note as its
        // own octave overtone (a C4 sounding a C5 ghost). That is the student
        // playing the right key, so it counts as correct — not a wrong octave.
        val f = ScoreFollower(scale())
        val events = f.onStrike(PlayedNote(0, 72, 0.0)) // expected 60
        assertEquals(Verdict.CORRECT, events.single().verdict)
        assertTrue(events.single().message.contains("overtone"))
        assertEquals(1, f.cursor)
    }

    @Test
    fun aDetectedGhostTwoOctavesUpIsNotFolded() {
        // +24 is beyond a plausible overtone of the expected note; the fold only
        // covers a single octave. Two octaves up is a real wrong note.
        val f = ScoreFollower(scale())
        val events = f.onStrike(PlayedNote(0, 84, 0.0)) // expected 60, +24
        assertEquals(Verdict.WRONG_NOTE, events.single().verdict)
        assertEquals(0, f.cursor)
    }

    @Test
    fun aGenuineLongRunFarAheadIsNowFollowed() {
        // The old 24-note forward cap made distant sections unreachable —
        // drifting to the very end of a piece was NEVER detected (reported
        // from a real session). With a genuine run of [MIN_MATCH_NOTES], the
        // recovery must follow any distance: that is the product's core job.
        val notes = ArrayList<NoteEvent>()
        notes += listOf(60, 62, 64).mapIndexed { i, p -> NoteEvent(p, i * 600.0, 600.0) }
        notes += (3..42).mapIndexed { i, p -> NoteEvent(68 + i, (3 + i) * 600.0, 600.0) } // filler 68..107
        notes += listOf(61, 63, 66, 67).mapIndexed { i, p -> NoteEvent(p, (43 + i) * 600.0, 600.0) } // figure at 43..46
        val f = ScoreFollower(ReferenceScore("long", 100, notes))

        f.onStrike(PlayedNote(0, 60, 0.0))
        f.onStrike(PlayedNote(600, 62, 0.0))
        f.onStrike(PlayedNote(1200, 64, 0.0))
        assertEquals(3, f.cursor)

        // Drift into the distant figure: three notes are wrong notes at the
        // spot; the fourth makes a genuine 4-run 43 notes ahead and the
        // recovery must follow it there.
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(1800, 61, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(2400, 63, 0.0)).single().verdict)
        assertEquals(Verdict.WRONG_NOTE, f.onStrike(PlayedNote(3000, 66, 0.0)).single().verdict)
        assertEquals(3, f.cursor)
        val recovered = f.onStrike(PlayedNote(3600, 67, 0.0))
        assertEquals("the skipped stretch is honestly reported", 40, recovered.dropLast(1).size)
        assertTrue(recovered.dropLast(1).all { it.verdict == Verdict.MISSED })
        assertEquals(Verdict.CORRECT, recovered.last().verdict)
        assertTrue(recovered.last().message.contains("Back on track"))
        assertEquals("the cursor must reach the distant section", 47, f.cursor)
    }

    @Test
    fun theGhostFoldStaysWithinTwoOctaves() {
        val f = ScoreFollower(scale())
        // +36 is beyond any plausible overtone of the expected note, so it is a
        // real wrong note, not a ghost to be folded.
        val events = f.onStrike(PlayedNote(0, 96, 0.0)) // expected 60
        assertEquals(Verdict.WRONG_NOTE, events.single().verdict)
        assertEquals(0, f.cursor)
    }

    @Test
    fun chordsAreGradedOnTheirTopNoteOnly() {
        val score = ReferenceScore(
            "chords", 100,
            listOf(
                NoteEvent(60, 0.0, 600.0),
                NoteEvent(72, 0.0, 600.0),
                NoteEvent(76, 0.0, 600.0),
                NoteEvent(62, 600.0, 600.0),
                NoteEvent(74, 600.0, 600.0),
            ),
        )
        val f = ScoreFollower(score)
        assertEquals(76, f.expectedNow!!.midi)
        f.onStrike(PlayedNote(0, 76, 0.0))
        assertEquals(74, f.expectedNow!!.midi)
    }

    @Test
    fun skipStillMarksTheNoteMissedAtTheCallerSuppliedTime() {
        val f = ScoreFollower(scale())
        val ev = f.skipCurrent(4321)
        assertTrue(ev != null && ev.verdict == Verdict.MISSED)
        assertEquals("skip must carry the session-relative time", 4321L, ev!!.timeMs)
        assertEquals(1, f.cursor)
        assertEquals(600.0, f.followMs, 0.001)
    }

    @Test
    fun finishedSongParksThePlayheadAtTheEnd() {
        val f = ScoreFollower(
            ReferenceScore(
                "tiny", 100,
                listOf(NoteEvent(60, 0.0, 600.0)),
            ),
        )
        f.onStrike(PlayedNote(0, 60, 0.0))
        assertTrue(f.isFinished)
        assertEquals(600.0, f.followMs, 0.001)
    }

    /** A two-hand score: melody (top) over a bass note at each onset, like a real piece. */
    private fun twoHanded(): ReferenceScore = ReferenceScore(
        "twoHands", 100,
        listOf(
            // bar 1: bass C3 under melody A5, then bass G3 under melody G5
            NoteEvent(48, 0.0, 600.0), NoteEvent(81, 0.0, 600.0),
            NoteEvent(55, 600.0, 600.0), NoteEvent(79, 600.0, 600.0),
            // bar 2
            NoteEvent(48, 1200.0, 600.0), NoteEvent(81, 1200.0, 600.0),
            NoteEvent(55, 1800.0, 600.0), NoteEvent(74, 1800.0, 600.0),
        ),
    )

    @Test
    fun playingTheBassHandIsIgnoredWhileFollowingTheMelody() {
        val f = ScoreFollower(twoHanded())
        assertEquals(81, f.expectedNow!!.midi) // melody, not the bass 48
        // Play the left hand's bass note: not the melody, but in the score now.
        val bass = f.onStrike(PlayedNote(0, 48, 0.0))
        assertTrue("accompaniment note must not be judged: $bass", bass.isEmpty())
        assertEquals("cursor must not move for accompaniment", 0, f.cursor)
        // Now the melody note: correct and advances.
        val mel = f.onStrike(PlayedNote(50, 81, 0.0))
        assertEquals(Verdict.CORRECT, mel.single().verdict)
        assertEquals(1, f.cursor)
    }

    @Test
    fun aNoteNotInTheScoreNearHereIsStillWrong() {
        val f = ScoreFollower(twoHanded())
        // 66 (F#4) is nowhere in the score around the start: a genuine wrong note.
        val events = f.onStrike(PlayedNote(0, 66, 0.0))
        assertEquals(Verdict.WRONG_NOTE, events.single().verdict)
        assertEquals(0, f.cursor)
    }

    @Test
    fun accompanimentDoesNotPolluteWrongAreaRecovery() {
        val f = ScoreFollower(twoHanded())
        // Two bass notes that would (if counted) resemble the melody's own pitches
        // elsewhere; they must be ignored, leaving the cursor where it is.
        f.onStrike(PlayedNote(0, 48, 0.0))
        f.onStrike(PlayedNote(600, 55, 0.0))
        assertEquals(0, f.cursor)
        // Melody still grades normally afterwards.
        assertEquals(Verdict.CORRECT, f.onStrike(PlayedNote(700, 81, 0.0)).single().verdict)
    }

    /** A fast figure: melody notes 200 ms apart, each over its own bass note. */
    private fun fastFigure(): ReferenceScore = ReferenceScore(
        "fast", 100,
        listOf(
            NoteEvent(48, 0.0, 200.0), NoteEvent(81, 0.0, 200.0),
            NoteEvent(55, 200.0, 200.0), NoteEvent(79, 200.0, 200.0),
            NoteEvent(48, 400.0, 200.0), NoteEvent(81, 400.0, 200.0),
        ),
    )

    @Test
    fun aFutureMelodyNotePlayedEarlyIsNotSilentlyIgnored() {
        val f = ScoreFollower(fastFigure())
        assertEquals(81, f.expectedNow!!.midi)
        // The next melody note (79, starting 200 ms ahead) is within the
        // accompaniment window, but it is a melody note, so it must be judged —
        // not swallowed as accompaniment.
        val events = f.onStrike(PlayedNote(50, 79, 0.0))
        assertEquals("an early melody note must produce a verdict", 1, events.size)
        assertEquals(Verdict.WRONG_NOTE, events.single().verdict)
        assertEquals(0, f.cursor)
    }

    @Test
    fun theBassOfAFastFigureIsStillIgnored() {
        val f = ScoreFollower(fastFigure())
        assertTrue(f.onStrike(PlayedNote(0, 48, 0.0)).isEmpty())
        assertEquals(81, f.expectedNow!!.midi)
    }

    @Test
    fun aSectionLoopWrapsTheCursorBackToItsStart() {
        val f = ScoreFollower(scale())
        f.setLoop(0, 1)
        assertEquals(0..1, f.loopRange)
        f.onStrike(PlayedNote(0, 60, 0.0))
        assertEquals(1, f.cursor)
        f.onStrike(PlayedNote(600, 62, 0.0))
        assertEquals("cursor must wrap to the loop start", 0, f.cursor)
        assertEquals(60, f.expectedNow!!.midi)
        // The wrap clears heardRecent, so the replayed note is simply correct —
        // no bogus wrong-area match from the pre-wrap strikes.
        assertEquals(Verdict.CORRECT, f.onStrike(PlayedNote(1200, 60, 0.0)).single().verdict)
        assertEquals(1, f.cursor)
    }

    @Test
    fun aMidPieceLoopDrillsAPassageWithoutLeavingIt() {
        val f = ScoreFollower(scale())
        val notes = scale().notes
        for (i in 0..3) f.onStrike(PlayedNote(i * 600L, notes[i].midi, 0.0))
        assertEquals(4, f.cursor)
        f.setLoop(4, 6)
        for (round in 0 until 3) {
            for (i in 4..6) {
                val ev = f.onStrike(PlayedNote((round * 3 + i) * 600L, notes[i].midi, 0.0))
                assertEquals(Verdict.CORRECT, ev.single().verdict)
            }
            assertEquals("round $round must wrap back to the loop start", 4, f.cursor)
        }
        f.clearLoop()
        assertTrue(f.loopRange == null)
    }

    @Test
    fun invalidLoopRangesAreRejectedAndResetClearsTheLoop() {
        val f = ScoreFollower(scale())
        f.setLoop(5, 3)
        assertTrue(f.loopRange == null)
        f.setLoop(-1, 3)
        assertTrue(f.loopRange == null)
        f.setLoop(0, 999)
        assertTrue(f.loopRange == null)
        f.setLoop(0, 1)
        assertEquals(0..1, f.loopRange)
        f.reset()
        assertTrue("reset clears the loop", f.loopRange == null)
    }

    @Test
    fun followModeDetectsADriftToTheVeryEndOfTheSong() {
        // Reported from a real session: playing the final section from the
        // start was never noticed — the old forward cap made the end of the
        // piece unreachable. Follow mode must catch it with a 5-note run.
        val notes = ArrayList<NoteEvent>()
        notes += listOf(60, 62, 64, 65).mapIndexed { i, m -> NoteEvent(m, i * 600.0, 600.0) } // opening
        notes += (0 until 40).mapIndexed { i, _ -> NoteEvent(38 + (i % 5), (4 + i) * 600.0, 600.0) } // filler
        notes += listOf(72, 74, 76, 79, 81).mapIndexed { i, m -> NoteEvent(m, (44 + i) * 600.0, 600.0) } // the end
        val f = ScoreFollower(ReferenceScore("end-drift", 100, notes))
        f.strict = false

        for (i in 0..2) f.onStrike(PlayedNote(i * 600L, notes[i].midi, 0.0))
        assertEquals(3, f.cursor)

        // Jump straight to the ending phrase and play it: silent until the
        // fifth matching note announces the drift.
        for ((k, m) in listOf(72, 74, 76, 79).withIndex()) {
            assertTrue(f.onStrike(PlayedNote(5000 + k * 500L, m, 0.0)).isEmpty())
        }
        assertEquals("no drift before a five-note run", 3, f.cursor)
        val drift = f.onStrike(PlayedNote(8000, 81, 0.0))
        assertEquals("follow mode reports only the drift itself", 1, drift.size)
        assertTrue(drift[0].message.contains("Drifted"))
        assertTrue(drift[0].message.contains("you had drifted"))
        assertEquals("the cursor must land at the very end", 49, f.cursor)
    }

    @Test
    fun followModeFollowsSilentlyWithoutPerNoteVerdicts() {
        val f = ScoreFollower(scale())
        f.strict = false
        // Correct notes advance the cursor without any verdict...
        assertTrue(f.onStrike(PlayedNote(0, 60, 0.0)).isEmpty())
        assertEquals(1, f.cursor)
        // ...wrong notes are tolerated silently (no verdict, no advance)...
        assertTrue(f.onStrike(PlayedNote(100, 61, 0.0)).isEmpty())
        assertEquals(1, f.cursor)
        // ...and octave errors / ghosts advance silently like their pitches
        // (an octave below the awaited 62, then an overtone above 64).
        assertTrue(f.onStrike(PlayedNote(200, 50, 0.0)).isEmpty())
        assertEquals(2, f.cursor)
        assertTrue(f.onStrike(PlayedNote(300, 76, 0.0)).isEmpty())
        assertEquals(3, f.cursor)
    }

    @Test
    fun followModeDetectsADriftWithoutTheMissedBurst() {
        // A piece with a similar-sounding phrase later on: [60,62,64,65] ...
        // low filler ... then [60,62,64,66,67] at 10..14. The drift run is
        // deliberately free of exact and octave matches to the awaited note,
        // so every pre-drift strike stays silent without advancing.
        val notes = ArrayList<NoteEvent>()
        notes += listOf(60, 62, 64, 65).mapIndexed { i, m -> NoteEvent(m, i * 600.0, 600.0) }
        notes += listOf(40, 42, 43, 45, 47).mapIndexed { i, m -> NoteEvent(m, (4 + i) * 600.0, 600.0) }
        notes += listOf(60, 62, 64, 66, 67).mapIndexed { i, m -> NoteEvent(m, (10 + i) * 600.0, 600.0) }
        val f = ScoreFollower(ReferenceScore("drift", 100, notes))
        f.strict = false

        for (i in 0..2) f.onStrike(PlayedNote(i * 600L, notes[i].midi, 0.0))
        assertEquals(3, f.cursor)

        // Drift into the later phrase; four matching notes are not enough in
        // follow mode (it is the only intervention, so it is rarest here)...
        for ((k, m) in listOf(60, 62, 64, 66).withIndex()) {
            assertTrue(f.onStrike(PlayedNote(5000 + k * 500L, m, 0.0)).isEmpty())
        }
        assertEquals("no drift before a five-note run", 3, f.cursor)

        // ...the fifth announces the drift, and the skipped list is suppressed.
        val drift = f.onStrike(PlayedNote(7500, 67, 0.0))
        assertEquals("follow mode reports only the drift itself", 1, drift.size)
        assertTrue(drift[0].message.contains("Drifted"))
        assertTrue(drift[0].message.contains("you had drifted"))
        assertEquals(14, f.cursor)
    }
}