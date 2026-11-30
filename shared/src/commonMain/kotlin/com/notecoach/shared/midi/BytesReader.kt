package com.notecoach.shared.midi

/** Big-endian byte reader used by the MIDI parser. */
class BytesReader(private val data: ByteArray) {
    private var pos = 0

    val remaining: Int get() = data.size - pos

    fun peek(): Int = if (pos < data.size) data[pos].toInt() and 0xFF else -1

    fun readByte(): Int {
        if (pos >= data.size) throw MidiParser.MidiException("Unexpected end of MIDI data")
        return data[pos++].toInt() and 0xFF
    }

    fun readUInt16(): Int = (readByte() shl 8) or readByte()

    fun readUInt32(): Int {
        var v = 0
        repeat(4) {
            v = (v shl 8) or readByte()
        }
        return v
    }

    /** MIDI variable-length quantity. */
    fun readVarLen(): Long {
        var value = 0L
        while (true) {
            val b = readByte()
            value = (value shl 7) or (b and 0x7F).toLong()
            if (b and 0x80 == 0) return value
            if (value > (1L shl 35)) throw MidiParser.MidiException("Malformed variable-length value")
        }
    }

    fun skip(n: Int) {
        pos = (pos + n).coerceAtMost(data.size)
    }

    fun readBytes(n: Int): ByteArray {
        val end = (pos + n).coerceAtMost(data.size)
        val out = data.copyOfRange(pos, end)
        pos = end
        return out
    }

    fun readAscii(n: Int): String = buildString { repeat(n) { append(readByte().toChar()) } }
}