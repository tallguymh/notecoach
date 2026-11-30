package com.notecoach.shared.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Platform microphone abstraction: each platform captures raw PCM its own way
 * and emits analysed [PitchFrame]s (the FFT, salience and flux-strike work is
 * shared, in [FrameAnalyzer] — the platform only supplies samples).
 */
interface MicStream {
    val frames: Flow<PitchFrame>
    fun start(scope: CoroutineScope): Boolean
    fun stop()
}
