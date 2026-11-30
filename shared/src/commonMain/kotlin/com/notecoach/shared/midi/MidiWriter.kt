package com.notecoach.shared.midi

import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.TempoSegment

/** Writes a [ReferenceScore] as a type-0 Standard MIDI File. */
object MidiWriter {

    /** Minimal multiplatform byte sink (ByteArrayOutputStream is JVM-only). */
    private class ByteSink {
        private var buf = ByteArray(256)
        private var size = 0

        fun write(b: Int) {
            ensure(1)
            buf[size++] = b.toByte()
        }

        fun write(bytes: ByteArray) {
            ensure(bytes.size)
            bytes.copyInto(buf, size)
            size += bytes.size
        }

        val count: Int get() = size

        fun toByteArray(): ByteArray = buf.copyOf(size)

        private fun ensure(n: Int) {
            if (size + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + n))
        }
    }

    fun writeMidi(score: ReferenceScore): ByteArray {
        val ppq = score.ppq.coerceAtLeast(1)
        // The tempo map, in ticks, taken from the score when it carries one and
        // synthesised from the single [bpm] otherwise. Preserving it is the whole
        // point: a flat re-write would erase a ritardando and shift every note
        // after it when the file is read back.
        val tempoMap: List<TempoSegment> =
            score.tempoMap.ifEmpty { listOf(TempoSegment(0, uspqFor(score.bpm))) }
                .sortedBy { it.startTick }

        val tracks = ArrayList<ByteArray>()
        tracks += header(ppq)
        tracks += trackBody(score, ppq, tempoMap)

        val out = ByteSink()
        for (t in tracks) out.write(t)
        return out.toByteArray()
    }

    private fun uspqFor(bpm: Int): Int =
        (60_000_000L / bpm.coerceAtLeast(20)).coerceIn(1, 0xFFFFFF).toInt()

    private fun header(ppq: Int): ByteArray {
        val length = 6
        val out = ByteSink()
        out.write("MThd".encodeToByteArray())
        out.write(intBytes(length))
        out.write(shortBytes(0)) // type 0
        out.write(shortBytes(1)) // one track
        out.write(shortBytes(ppq))
        return out.toByteArray()
    }

    private fun trackBody(score: ReferenceScore, ppq: Int, tempoMap: List<TempoSegment>): ByteArray {
        val body = ByteSink()

        // Tempo meta events at their real ticks, coalescing same-tick changes.
        data class Meta(val tick: Long, val bytes: ByteArray)
        val allMeta = ArrayList<Meta>()
        var lastMetaTick = -1L
        for (seg in tempoMap) {
            val tick = seg.startTick.coerceAtLeast(0L)
            if (tick == lastMetaTick) continue
            lastMetaTick = tick
            val us = seg.microsPerQuarter.coerceIn(1, 0xFFFFFF)
            allMeta += Meta(tick, byteArrayOf(0xFF.toByte(), 0x51, 0x03) + intTo23(us.toLong()))
        }
        // Time signature at tick 0 (its natural place; the parser keeps the first).
        allMeta += Meta(
            0L,
            byteArrayOf(
                0xFF.toByte(), 0x58, 0x04,
                score.beatsPerBar.coerceIn(1, 32).toByte(),
                beatUnitPow(score.beatUnit).toByte(),
                24, 8,
            ),
        )

        // Note on/off pairs. At the same tick, note-offs are written before
        // note-ons so a repeated pitch (end of one note == start of the next)
        // isn't clobbered by the running-status parser.
        val events = ArrayList<MidiEvent>()
        for (n in score.notes) {
            val startTick = tickOf(n.startMs, ppq, tempoMap)
            val endTick = tickOf(n.startMs + n.durationMs, ppq, tempoMap)
            if (endTick <= startTick) continue
            events += MidiEvent(startTick, 0x90, midi = n.midi.coerceIn(0, 127), velocity = n.velocity.coerceIn(1, 127))
            events += MidiEvent(endTick, 0x80, midi = n.midi.coerceIn(0, 127), velocity = 0)
        }
        events.sortWith(compareBy<MidiEvent> { it.tick }.thenBy { if (it.status == 0x80) 0 else 1 })
        allMeta.sortBy { it.tick }

        // Merge metas and notes in tick order, writing running deltas.
        var lastTick = 0L
        var mi = 0
        var ei = 0
        while (mi < allMeta.size || ei < events.size) {
            val takeMeta = ei >= events.size ||
                (mi < allMeta.size && allMeta[mi].tick <= events[ei].tick)
            if (takeMeta) {
                val m = allMeta[mi++]
                body.write(vlq((m.tick - lastTick).coerceAtLeast(0L)))
                body.write(m.bytes)
                lastTick = m.tick
            } else {
                val e = events[ei++]
                val delta = (e.tick - lastTick).coerceAtLeast(0L)
                body.write(vlq(delta))
                body.write(e.status)
                body.write(e.midi)
                body.write(e.velocity)
                lastTick = e.tick
            }
        }

        // End-of-track meta.
        body.write(vlq(0))
        body.write(0xFF)
        body.write(0x2F)
        body.write(0x00)

        val track = ByteSink()
        track.write("MTrk".encodeToByteArray())
        track.write(intBytes(body.count))
        track.write(body.toByteArray())
        return track.toByteArray()
    }

    /**
     * Milliseconds -> the tick whose *sounding time* on [tempoMap] is that
     * millisecond. Answered by walking the tempo regions and integrating: a
     * millisecond inside a slow region maps to fewer ticks than the same
     * millisecond at a fast one, so a flat conversion would misplace the note.
     */
    private fun tickOf(ms: Double, ppq: Int, tempoMap: List<TempoSegment>): Long {
        if (tempoMap.isEmpty()) return (ms * ppq / 500.0 + 0.5).toLong()
        val regions = tempoMap.sortedBy { it.startTick }
        var msLeft = ms.coerceAtLeast(0.0)
        var tick = 0L
        var i = 0
        while (i < regions.size) {
            val start = regions[i].startTick
            val uspq = regions[i].microsPerQuarter.coerceAtLeast(1).toDouble()
            val nextStart = if (i + 1 < regions.size) regions[i + 1].startTick else Long.MAX_VALUE
            // Milliseconds spanned by one tick at this rate.
            val msPerTick = uspq / 1000.0 / ppq
            if (nextStart != Long.MAX_VALUE) {
                val regionTicks = nextStart - start
                val regionMs = regionTicks * msPerTick
                if (msLeft >= regionMs) {
                    msLeft -= regionMs
                    tick = nextStart
                    i++
                    continue
                }
            }
            // Round to the nearest tick: a note authored on a beat must land on
            // that beat, and pure division leaves 479.999... for an exact 480.
            tick += (msLeft / msPerTick + 0.5).toLong()
            return tick
        }
        return tick
    }

    /** Time-signature denominator as its power of two (4 -> 2); MIDI stores 2^dd. */
    private fun beatUnitPow(unit: Int): Int = when (unit) {
        1 -> 0
        2 -> 1
        8 -> 3
        16 -> 4
        32 -> 5
        else -> 2
    }

    private fun vlq(value: Long): ByteArray {
        var v = value.coerceAtLeast(0L)
        var bytes = byteArrayOf((v and 0x7F).toByte())
        v = v ushr 7
        while (v > 0) {
            bytes = byteArrayOf(((v and 0x7F) or 0x80).toByte()) + bytes
            v = v ushr 7
        }
        return bytes
    }

    private fun intBytes(v: Int): ByteArray = byteArrayOf(
        (v ushr 24).toByte(),
        (v ushr 16).toByte(),
        (v ushr 8).toByte(),
        v.toByte(),
    )

    private fun shortBytes(v: Int): ByteArray = byteArrayOf((v ushr 8).toByte(), v.toByte())

    private fun intTo23(v: Long): ByteArray = byteArrayOf(
        (v ushr 16).toByte(),
        (v ushr 8).toByte(),
        v.toByte(),
    )

    private data class MidiEvent(val tick: Long, val status: Int, val midi: Int, val velocity: Int)
}