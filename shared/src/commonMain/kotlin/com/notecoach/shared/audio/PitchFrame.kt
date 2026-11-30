package com.notecoach.shared.audio

/**
 * A single judgement tick from the microphone: the sustained melody reading,
 * the freshly-struck note (the flux detector), and the level it arrived at.
 * Shared by every platform's audio pipeline.
 */
data class PitchFrame(
    val tsMs: Long,
    val rms: Double,
    val midi: Double?,   // fractional MIDI value, null when silent/unclear
    val cents: Double,   // deviation in cents from the nearest note
    val clarity: Double,
    /** The note freshly *struck* in this frame, from the flux detector; null on
     *  non-strike frames. Sustained ringing shows in [midi] instead. */
    val strikeMidi: Int? = null,
)
