package com.notecoach.shared.midi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class MidiParserTest {

    private fun fixture(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(name)!!.readBytes()

    @Test
    fun parsesOmrEndToEndMidi() {
        // Real output of the OMR service (oemer -> music21) for a page of "One Summer's Day".
        val score = MidiParser.parse(fixture("omr_e2e.mid"), "OMR e2e")

        assertTrue("expected some notes, got ${score.notes.size}", score.notes.size >= 10)

        // Every note must be a valid piano pitch.
        score.notes.forEach { n ->
            assertTrue("pitch ${n.midi} out of range", n.midi in 21..108)
        }

        // Events in non-decreasing time.
        score.notes.zipWithNext().forEach { (a, b) ->
            assertTrue("times out of order: ${a.startMs} > ${b.startMs}", a.startMs <= b.startMs)
        }

        // The opening of the piece (A4 / A5 double octave first, melody in the A4-G4 area).
        assertTrue("missing expected melody register", score.notes.any { it.midi == 69 })

        // music21 (the OMR service's MIDI exporter) writes the meter into the
        // file, which is what lets the app draw real barlines instead of 4/4.
        assertEquals("OMR midi carries the meter", 4, score.beatsPerBar)
        assertEquals(4, score.beatUnit)

        println("parsed ${score.notes.size} notes; first=" +
            score.notes.take(3).joinToString { "${it.midi}@${it.startMs.toLong()}ms" })
    }

    @Test
    fun realTempoMapSurvivesTheAppRoundTrip() {
        // "River Flows in You": 65 BPM with a ritardando to ~29 BPM, 14 tempo
        // events, 800 notes -- the exact shape that used to drift. Reading it,
        // writing it back with the app's writer, and reading again must preserve
        // both the tempo map and every note's absolute time.
        val original = MidiParser.parse(fixture("river_flows_tempo_map.mid"), "River")
        assertTrue("expected a multi-tempo score", original.hasTempoMap)
        assertTrue("expected many notes, got ${original.notes.size}", original.notes.size >= 500)

        val roundTripped = MidiParser.parse(MidiWriter.writeMidi(original), "River")

        assertEquals("note count", original.notes.size, roundTripped.notes.size)
        assertEquals("ppq", original.ppq, roundTripped.ppq)
        assertEquals("tempo segment count", original.tempoMap.size, roundTripped.tempoMap.size)
        original.tempoMap.zip(roundTripped.tempoMap).forEach { (a, b) ->
            assertEquals("tempo tick", a.startTick, b.startTick)
            assertEquals("tempo rate", a.microsPerQuarter, b.microsPerQuarter)
        }

        // The last note sits deep in the slow section; if the map were flattened
        // its time would move by seconds. Compare the whole stream.
        val before = original.notes.sortedBy { it.startMs }
        val after = roundTripped.notes.sortedBy { it.startMs }
        var worstMs = 0.0
        before.zip(after).forEach { (a, b) ->
            assertEquals("pitch", a.midi, b.midi)
            worstMs = maxOf(worstMs, kotlin.math.abs(a.startMs - b.startMs))
        }
        assertTrue("note times drifted by ${worstMs}ms", worstMs <= 2.0)
        println("tempo-map round trip: ${original.notes.size} notes, " +
            "${original.tempoMap.size} tempo events, worst drift ${worstMs}ms")
    }

    /** Smallest legal type-0 SMF (ppq 480) with one note-free track. */
    private fun minimalMidi(bytesBeforeEndOfTrack: IntArray): ByteArray {
        val track = ArrayList<Byte>()
        track += bytesBeforeEndOfTrack.map { it.toByte() }
        track += byteArrayOf(0x00, 0xFF.toByte(), 0x2F, 0x00).toList() // end of track
        val out = ByteArrayOutputStream()
        out.write("MThd".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(0, 0, 0, 6, 0, 0, 0, 1, 0x01, 0xE0.toByte()))
        out.write("MTrk".toByteArray(Charsets.ISO_8859_1))
        out.write(
            byteArrayOf(
                (track.size shr 24).toByte(), (track.size shr 16).toByte(),
                (track.size shr 8).toByte(), track.size.toByte(),
            ),
        )
        out.write(track.toByteArray())
        return out.toByteArray()
    }

    @Test
    fun readsThreeFourTimeSignature() {
        val bytes = minimalMidi(intArrayOf(0x00, 0xFF, 0x58, 0x04, 0x03, 0x02, 24, 8))
        val score = MidiParser.parse(bytes, "waltz")
        assertEquals(3, score.beatsPerBar)
        assertEquals(4, score.beatUnit)
    }

    @Test
    fun readsFiveFourTimeSignature() {
        val bytes = minimalMidi(intArrayOf(0x00, 0xFF, 0x58, 0x04, 0x05, 0x02, 24, 8))
        val score = MidiParser.parse(bytes, "five")
        assertEquals(5, score.beatsPerBar)
        assertEquals(4, score.beatUnit)
    }

    @Test
    fun readsSixEightTimeSignature() {
        val bytes = minimalMidi(intArrayOf(0x00, 0xFF, 0x58, 0x04, 0x06, 0x03, 36, 8))
        val score = MidiParser.parse(bytes, "jig")
        assertEquals(6, score.beatsPerBar)
        assertEquals(8, score.beatUnit)
    }

    @Test
    fun missingTimeSignatureDefaultsToFourFour() {
        val score = MidiParser.parse(minimalMidi(intArrayOf()), "plain")
        assertEquals(4, score.beatsPerBar)
        assertEquals(4, score.beatUnit)
    }

    @Test
    fun rejectsGarbageHeader() {
        try {
            MidiParser.parse(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), "bad")
            assertTrue("expected exception", false)
        } catch (e: MidiParser.MidiException) {
            assertEquals("Not a MIDI file (missing MThd)", e.message)
        }
    }

    @Test
    fun unclosedNoteOnKeepsItsPitchAndVelocity() {
        // A minimal type-0 file with a note-on that never gets a note-off.
        // The leftover path must report the note's actual pitch, not the tick.
        val body = byteArrayOf(
            0x00, 0x90.toByte(), 60, 100,        // delta 0, note on, note 60, vel 100 (never closed)
            0x00, 0xFF.toByte(), 0x2F, 0x00,     // end of track
        )
        val bytes = java.io.ByteArrayOutputStream().apply {
            write("MThd".toByteArray(Charsets.ISO_8859_1))
            write(int32(6))
            write(short16(0)) // format 0
            write(short16(1)) // one track
            write(short16(480)) // ppq
            write("MTrk".toByteArray(Charsets.ISO_8859_1))
            write(int32(body.size))
            write(body)
        }.toByteArray()

        val score = MidiParser.parse(bytes, "unclosed")
        assertEquals("exactly one open note", 1, score.notes.size)
        assertEquals("pitch must be the note, not the tick", 60, score.notes[0].midi)
        assertEquals("velocity must be preserved", 100, score.notes[0].velocity)
        assertTrue("start time", score.notes[0].startMs >= 0.0)
    }

    @Test
    fun tempoChangesAreAccumulatedNotAppliedToWholeFile() {
        // Two quarters: the first at 60 BPM (1000 ms), the second at 120 BPM
        // (500 ms). Repricing every tick at the last tempo — the old reader's
        // rule — put the second note at 500 ms and dropped a real score's tail
        // ~196 s off; segment accumulation charges each bar at its own rate.
        val body = byteArrayOf(
            0x00, 0xFF.toByte(), 0x51, 0x03, 0x0F, 0x42, 0x40,  // 1,000,000 us/qtr = 60 BPM
            0x00, 0x90.toByte(), 60, 100,                       // note on C4
            0x83.toByte(), 0x60, 0x3C, 0x00,                    // delta 480, off (1 quarter)
            0x00, 0xFF.toByte(), 0x51, 0x03, 0x07, 0xA1.toByte(), 0x20,  // 500,000 us/qtr = 120 BPM
            0x00, 0x90.toByte(), 62, 100,                       // note on D4 at tick 480
            0x83.toByte(), 0x60, 0x3E, 0x00,                    // delta 480, off (1 quarter)
            0x00, 0xFF.toByte(), 0x2F, 0x00,                    // end of track
        )
        val bytes = java.io.ByteArrayOutputStream().apply {
            write("MThd".toByteArray(Charsets.ISO_8859_1))
            write(int32(6))
            write(short16(0))
            write(short16(1))
            write(short16(480))
            write("MTrk".toByteArray(Charsets.ISO_8859_1))
            write(int32(body.size))
            write(body)
        }.toByteArray()

        val score = MidiParser.parse(bytes, "multi-tempo")
        assertEquals("bpm comes from the file's opening tempo", 60, score.bpm)
        assertEquals(2, score.notes.size)
        val first = score.notes[0]
        val second = score.notes[1]
        assertEquals("first quarter runs at 60 BPM", 1000.0, first.durationMs, 0.5)
        assertEquals("second quarter starts after the first", 1000.0, second.startMs, 0.5)
        assertEquals("second quarter runs at 120 BPM", 500.0, second.durationMs, 0.5)
    }

    @Test
    fun samePitchRetriggerClosesTheFirstNote() {
        // A legato repeat: note-on 60, a second note-on 60 before the note-off.
        // The first note must close at the re-strike (250 ms at the default
        // 120 BPM), not be swallowed by the second — matching the OMR
        // service's parser, which has the same test.
        val body = byteArrayOf(
            0x00, 0x90.toByte(), 60, 100,                    // on  @ tick 0
            0x81.toByte(), 0x70, 0x90.toByte(), 60, 100,    // delta 240, re-strike
            0x81.toByte(), 0x70, 0x80.toByte(), 60, 0,      // delta 240, off @ tick 480
            0x00, 0xFF.toByte(), 0x2F, 0x00,                // end of track
        )
        val bytes = java.io.ByteArrayOutputStream().apply {
            write("MThd".toByteArray(Charsets.ISO_8859_1))
            write(int32(6))
            write(short16(0)) // format 0
            write(short16(1)) // one track
            write(short16(480)) // ppq
            write("MTrk".toByteArray(Charsets.ISO_8859_1))
            write(int32(body.size))
            write(body)
        }.toByteArray()

        val score = MidiParser.parse(bytes, "retrigger")
        assertEquals("the re-strike must not swallow the first note", 2, score.notes.size)
        val first = score.notes[0]
        val second = score.notes[1]
        assertEquals(60, first.midi)
        assertEquals(60, second.midi)
        assertEquals("first note starts at the first strike", 0.0, first.startMs, 0.5)
        assertEquals("first note ends at the re-strike", 250.0, first.durationMs, 0.5)
        assertEquals("second note starts at the re-strike", 250.0, second.startMs, 0.5)
        assertEquals("second note runs to the note-off", 250.0, second.durationMs, 0.5)
    }

    private fun int32(v: Int) = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte(),
    )

    private fun short16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
}