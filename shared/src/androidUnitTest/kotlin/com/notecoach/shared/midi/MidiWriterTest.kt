package com.notecoach.shared.midi

import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.TempoSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MidiWriterTest {

    private fun score(): ReferenceScore {
        val beat = 500.0
        return ReferenceScore(
            title = "Round trip",
            bpm = 120,
            notes = listOf(
                NoteEvent(midi = 60, startMs = 0.0, durationMs = beat),               // C4
                NoteEvent(midi = 64, startMs = 0.0, durationMs = beat),               // E4 (chord with C)
                NoteEvent(midi = 62, startMs = beat, durationMs = beat),              // D4
                NoteEvent(midi = 60, startMs = beat * 2, durationMs = beat * 0.5).copy(velocity = 100),
            ),
        )
    }

    @Test
    fun roundTripsThroughParser() {
        val original = score()
        val bytes = MidiWriter.writeMidi(original)
        assertTrue("midi header", bytes.size > 14)

        val parsed = MidiParser.parse(bytes, original.title)

        // The parser must recover every note at the same position with the same pitch.
        assertEquals("note count", original.notes.size, parsed.notes.size)
        val originalSorted = original.notes.map { it.midi to it.startMs.toLong() }.sortedBy { it.second }
        val parsedSorted = parsed.notes.map { it.midi to it.startMs.toLong() }.sortedBy { it.second }
        originalSorted.zip(parsedSorted).forEach { (a, b) ->
            assertEquals("pitch", a.first, b.first)
            assertEquals("start time (ms)", a.second, b.second)
        }
    }

    @Test
    fun tempoReflectedInTiming() {
        // Tempo 60 BPM = 1000 ms per beat; a quarter of one beat must land ~250 ms in.
        val beat = 1000.0
        val bytes = MidiWriter.writeMidi(
            ReferenceScore("Slow", 60, listOf(NoteEvent(midi = 72, startMs = beat * 0.25, durationMs = beat))),
        )
        val parsed = MidiParser.parse(bytes, "Slow")
        assertEquals("quarter-beat offset", beat * 0.25, parsed.notes.first().startMs, 30.0)
    }

    @Test
    fun emptyScoreEmitsValidMidi() {
        val bytes = MidiWriter.writeMidi(ReferenceScore("Empty", 120, emptyList()))
        val parsed = MidiParser.parse(bytes, "Empty")
        assertTrue(parsed.notes.isEmpty())
    }

    @Test
    fun timeSignatureRoundTrips() {
        val original = ReferenceScore(
            "Waltz", 120, listOf(NoteEvent(midi = 60, startMs = 0.0, durationMs = 500.0)),
            beatsPerBar = 3, beatUnit = 4,
        )
        val parsed = MidiParser.parse(MidiWriter.writeMidi(original), "Waltz")
        assertEquals("beats per bar", 3, parsed.beatsPerBar)
        assertEquals("beat unit", 4, parsed.beatUnit)
    }

    @Test
    fun compoundTimeSignatureRoundTrips() {
        val original = ReferenceScore(
            "Jig", 120, emptyList(), beatsPerBar = 6, beatUnit = 8,
        )
        val parsed = MidiParser.parse(MidiWriter.writeMidi(original), "Jig")
        assertEquals(6, parsed.beatsPerBar)
        assertEquals(8, parsed.beatUnit)
    }

    @Test
    fun backToBackRepeatedPitchRoundTrips() {
        // Three identical notes in a row: note 1 ends exactly where note 2 begins.
        // Note-offs must be written before note-ons at the same tick, otherwise the
        // parser's running-status handling drops the repeats.
        val beat = 500.0
        val original = ReferenceScore(
            "Repeat", 120,
            listOf(
                NoteEvent(midi = 60, startMs = 0.0, durationMs = beat),
                NoteEvent(midi = 60, startMs = beat, durationMs = beat),
                NoteEvent(midi = 60, startMs = beat * 2, durationMs = beat),
            ),
        )
        val parsed = MidiParser.parse(MidiWriter.writeMidi(original), "Repeat")

        assertEquals("every repeat must survive", 3, parsed.notes.size)
        parsed.notes.forEach { assertEquals("pitch", 60, it.midi) }
        assertEquals(
            "start times",
            listOf(0L, 500L, 1000L),
            parsed.notes.map { it.startMs.toLong() },
        )
    }

    @Test
    fun tempoMapSurvivesARoundTrip() {
        // The real failing case: a piece at 65 BPM with a ritardando to 29 BPM.
        // The old writer stamped a single tempo and re-derived ticks from it, so
        // the file lost the map; reading it back placed every note after the
        // slow-down at the wrong time. Here the map must come back intact.
        val ppq = 480
        val map = listOf(
            TempoSegment(0, uspq(65)),
            TempoSegment(480 * 4, uspq(43)),
            TempoSegment(480 * 8, uspq(29)),
        )
        val original = ReferenceScore(
            title = "Ritard", bpm = 65, notes = emptyList(),
            ppq = ppq, tempoMap = map,
        )
        val parsed = MidiParser.parse(MidiWriter.writeMidi(original), "Ritard")
        assertEquals("ppq preserved", ppq, parsed.ppq)
        assertEquals("segment count", map.size, parsed.tempoMap.size)
        map.zip(parsed.tempoMap).forEach { (a, b) ->
            assertEquals("segment tick", a.startTick, b.startTick)
            // uspq is stored in 3 bytes and these values fit, so it is exact.
            assertEquals("segment tempo", a.microsPerQuarter, b.microsPerQuarter)
        }
    }

    @Test
    fun notesAfterATempoChangeKeepTheirTiming() {
        // A note authored at 1500 ms, which is tick 960 only because the piece
        // slowed to 60 BPM at tick 480. If the writer flattened the map (single
        // 120 BPM), tick 960 would mean 1000 ms and the note would come back
        // 500 ms early -- the drift that made a ritardando unplayable.
        val ppq = 480
        val map = listOf(TempoSegment(0, uspq(120)), TempoSegment(480, uspq(60)))
        val original = ReferenceScore(
            "SlowTail", 120,
            listOf(NoteEvent(midi = 60, startMs = 1500.0, durationMs = 400.0)),
            ppq = ppq, tempoMap = map,
        )
        val parsed = MidiParser.parse(MidiWriter.writeMidi(original), "SlowTail")
        assertEquals(1, parsed.notes.size)
        assertEquals(1500.0, parsed.notes.first().startMs, 2.0)
    }

    @Test
    fun scoreWithoutATempoMapDefaultsToOneSegment() {
        // A steady-tempo score carries no map; the writer synthesises one from
        // bpm, so the file still has exactly one tempo event at tick 0.
        val bytes = MidiWriter.writeMidi(
            ReferenceScore("Steady", 90, listOf(NoteEvent(60, 0.0, 600.0))),
        )
        val parsed = MidiParser.parse(bytes, "Steady")
        assertEquals(1, parsed.tempoMap.size)
        assertEquals(0L, parsed.tempoMap.first().startTick)
        assertEquals(uspq(90), parsed.tempoMap.first().microsPerQuarter)
    }

    private fun uspq(bpm: Int): Int = (60_000_000.0 / bpm).toInt()
}