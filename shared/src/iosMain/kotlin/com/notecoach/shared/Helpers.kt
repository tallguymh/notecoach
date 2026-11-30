package com.notecoach.shared

import com.notecoach.shared.audio.IosMicStream
import com.notecoach.shared.audio.TuningProfile
import com.notecoach.shared.engine.PracticeCore
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.audio.MicStream
import com.notecoach.shared.audio.PitchFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.ByteVar

/** A Main-dispatcher scope for the iOS app to start practice sessions with. */
fun createMainScope(): CoroutineScope = MainScope()

/** Converts Foundation Data to a Kotlin ByteArray for the shared parsers. */
@OptIn(ExperimentalForeignApi::class)
fun nsDataToByteArray(data: platform.Foundation.NSData): ByteArray {
    val n = data.length.toInt()
    val out = ByteArray(n)
    if (n > 0) {
        val src = data.bytes?.reinterpret<ByteVar>()
        if (src != null) {
            for (i in 0 until n) {
                out[i] = src[i]
            }
        }
    }
    return out
}

/** Parses a MIDI file's bytes into a ReferenceScore (nil on failure). */
fun parseMidiData(data: platform.Foundation.NSData, title: String): ReferenceScore? = try {
    com.notecoach.shared.midi.MidiParser.parse(nsDataToByteArray(data), title)
} catch (_: Exception) {
    null
}

/** Bridges a Kotlin Flow of PitchFrames to a Swift closure — Swift can't iterate Kotlin Flows directly. */
fun MicStream.collectFrames(scope: kotlinx.coroutines.CoroutineScope, onFrame: (PitchFrame) -> Unit) {
    scope.launch {
        frames.collect { onFrame(it) }
    }
}

/** Collects frames on the main scope; returns a job handle the caller can cancel. */
fun MicStream.collectFrames(onFrame: (PitchFrame) -> Unit): kotlinx.coroutines.Job {
    val scope = createMainScope()
    return scope.launch {
        frames.collect { onFrame(it) }
    }
}
