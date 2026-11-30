package com.notecoach.shared.midi

import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.TempoSegment

/**
 * Minimal Standard MIDI File (type 0 and 1) parser in pure Kotlin.
 * Reads note-on/off events, merges all tracks into one note stream,
 * converts ticks to milliseconds using tempo-tracking (default 120 BPM).
 */
object MidiParser {

    class MidiException(message: String) : Exception(message)

    fun parse(bytes: ByteArray, title: String): ReferenceScore {
        val reader = BytesReader(bytes)

        val hdrId = reader.readAscii(4)
        if (hdrId != "MThd") throw MidiException("Not a MIDI file (missing MThd)")
        reader.readUInt32() // header length (always 6 for standard files)
        val format = reader.readUInt16()
        val numTracks = reader.readUInt16()
        val ppq = reader.readUInt16()
        if (format > 1) throw MidiException("Unsupported MIDI format $format")
        if (ppq == 0) throw MidiException("SMPTE-based timing is not supported")

        // (tick, isNoteOn, channel, note, velocity, isTempo, microsPerQuarter)
        data class Ev(
            val tick: Long,
            val noteOn: Boolean,
            val ch: Int,
            val note: Int,
            val vel: Int,
            val tempoUspq: Long? = null,
        )

        // Map from tick -> tempo, merged across all tracks.
        val tempoMap = HashMap<Long, Long>()
        val allEvents = ArrayList<Ev>()
        // Time signature (0x58): the first one in the file wins, which is what
        // notation programs put on the conductor track.
        var timeSigBeats: Int? = null
        var timeSigUnit: Int? = null

        for (t in 0 until numTracks) {
            if (reader.remaining <= 0) break
            val trackId = reader.readAscii(4)
            if (trackId != "MTrk") throw MidiException("Unknown chunk $trackId")
            val length = reader.readUInt32()
            val chunk = reader.readBytes(length)
            val r = BytesReader(chunk)

            var tick = 0L
            var runningStatus = -1

            while (r.remaining > 0) {
                tick += r.readVarLen()
                var statusByte = r.peek()
                if (statusByte and 0x80 == 0) {
                    // Data byte with no status -> use running status
                    statusByte = runningStatus
                } else {
                    r.readByte()
                    runningStatus = statusByte
                }
                if (statusByte < 0) break
                val status = statusByte and 0xF0
                val channel = statusByte and 0x0F

                when (status) {
                    0x80 -> { // note off
                        val note = r.readByte(); r.readByte()
                        allEvents += Ev(tick, false, channel, note, 0)
                    }
                    0x90 -> { // note on (velocity 0 == note off)
                        val note = r.readByte(); val vel = r.readByte()
                        allEvents += Ev(tick, vel > 0, channel, note, vel)
                    }
                    0xA0 -> { r.readByte(); r.readByte() } // poly pressure
                    0xB0 -> { r.readByte(); r.readByte() } // control change
                    0xC0 -> { r.readByte() } // program change
                    0xD0 -> { r.readByte() } // channel pressure
                    0xE0 -> { r.readByte(); r.readByte() } // pitch bend
                    0xF0 -> {
                        // System / meta events
                        when (statusByte) {
                            0xFF -> {
                                val metaType = r.readByte()
                                val len = r.readVarLen().toInt()
                                when (metaType) {
                                    0x51 -> { // tempo: 3 bytes, microsecs per quarter
                                        if (len >= 3) {
                                            val a = r.readByte(); val b = r.readByte(); val c = r.readByte()
                                            repeat(len - 3) { r.readByte() }
                                            tempoMap[tick] = (a shl 16 or (b shl 8) or c).toLong()
                                        } else {
                                            r.skip(len)
                                        }
                                    }
                                    0x2F -> { r.skip(len) } // end of track
                                    0x58 -> { // time signature: [numerator, denom power, ...]
                                        if (len >= 2) {
                                            val beats = r.readByte()
                                            val denomPow = r.readByte()
                                            repeat(len - 2) { r.readByte() }
                                            if (timeSigBeats == null && beats in 1..32 && denomPow in 0..7) {
                                                timeSigBeats = beats
                                                timeSigUnit = 1 shl denomPow
                                            }
                                        } else {
                                            r.skip(len)
                                        }
                                    }
                                    else -> r.skip(len)
                                }
                            }
                            0xF0, 0xF7 -> { // sysex
                                val len = r.readVarLen().toInt()
                                r.skip(len)
                            }
                        }
                    }
                }
            }
        }

        // Tick -> milliseconds by accumulating each tempo segment: a bar at
        // 29 BPM must be charged at 29 BPM, not reprice the whole file at the
        // last tempo seen (which pushed a note at tick 1743840 to 358 s on a
        // real score instead of 162 s). Segments start before the first tempo
        // event at 500_000 us (120 BPM), the SMF default.
        data class Segment(val startTick: Long, val uspq: Double, val msAtStart: Double)
        val segments = ArrayList<Segment>()
        run {
            var lastTick = 0L
            var lastUs = 500_000.0
            var ms = 0.0
            for ((t, us) in tempoMap.entries.sortedBy { it.key }) {
                ms += (t - lastTick) * lastUs / (ppq * 1000.0)
                segments.add(Segment(t, us.toDouble(), ms))
                lastTick = t
                lastUs = us.toDouble()
            }
        }

        fun msAt(tick: Long): Double {
            if (segments.isEmpty() || segments.first().startTick > tick) {
                return tick * 500_000.0 / (ppq * 1000.0)
            }
            var i = segments.size - 1
            while (i > 0 && segments[i].startTick > tick) i--
            val seg = segments[i]
            return seg.msAtStart + (tick - seg.startTick) * seg.uspq / (ppq * 1000.0)
        }

        fun tempoAtTick0(): Long = tempoMap[0L] ?: 500_000L

        // Track active notes per (channel, note) key to close open note-ons.
        val active = HashMap<Pair<Int, Int>, Pair<Long, Int>>() // key -> (onTick, onVel)
        val completedNotes = ArrayList<NoteEvent>()

        for (ev in allEvents) {
            val key = ev.ch to ev.note
            if (ev.noteOn) {
                // A re-strike while the previous note-on for this key is still
                // open closes the earlier note at the new strike — legato
                // repeats must not be collapsed into one long note (the OMR
                // service's parser behaves the same way).
                active[key]?.let { (onTick, vel) ->
                    val startMs = msAt(onTick)
                    completedNotes += NoteEvent(
                        midi = ev.note,
                        startMs = startMs,
                        durationMs = (msAt(ev.tick) - startMs).coerceAtLeast(1.0),
                        velocity = vel.coerceIn(1, 127),
                    )
                }
                active[key] = ev.tick to ev.vel
            } else {
                val open = active.remove(key) ?: continue
                if (ev.tick < open.first) continue
                val startMs = msAt(open.first)
                completedNotes += NoteEvent(
                    midi = ev.note,
                    startMs = startMs,
                    durationMs = msAt(ev.tick) - startMs,
                    velocity = open.second.coerceIn(1, 127),
                )
            }
        }
        // Leftover note-ons (never closed): close them at a short duration.
        for ((key, pair) in active) {
            val (onTick, vel) = pair
            completedNotes += NoteEvent(
                midi = key.second,
                startMs = msAt(onTick),
                durationMs = 250.0,
                velocity = vel,
            )
        }
        val initialBpm = (60_000_000.0 / tempoAtTick0()).toInt().coerceIn(20, 400)
        // Preserve the tempo regions in ticks so a rewrite lands on the same grid
        // and a ritardando survives a save/reload instead of being flattened.
        val tempoSegments = tempoMap.entries.map {
            TempoSegment(it.key, it.value.coerceIn(1, 0xFFFFFF).toInt())
        }
        return ReferenceScore(
            title = title,
            bpm = initialBpm,
            notes = completedNotes.sortedBy { it.startMs },
            beatsPerBar = timeSigBeats ?: 4,
            beatUnit = timeSigUnit ?: 4,
            ppq = ppq,
            tempoMap = tempoSegments,
        )
    }
}