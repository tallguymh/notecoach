package com.notecoach.shared.engine

/**
 * Platform sound output for the "Hear note" demo. The demo must be able to
 * mute strikes while it sounds (see PracticeCore.ignoreStrikesFor) — the
 * follower grades the student, not the app's own speaker.
 */
fun interface NoteSynth {
    /** Plays one note and suspends until its voice has finished sounding. */
    suspend fun voice(midi: Float, durationMs: Int, velocity: Float)
}
