package com.notecoach.app.audio

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import com.notecoach.shared.model.ReferenceScore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Plays the reference score with the synthesized piano (MuseScore-like
 * "listen to the whole song" check). Each note is its own voice, so chords
 * sound together and the note-start schedule keeps the song's tempo instead
 * of drifting behind sustained notes.
 */
object SongPlayer {
    val playingState: MutableState<Boolean> = mutableStateOf(false)

    suspend fun play(score: ReferenceScore, onFinished: () -> Unit = {}) {
        if (playingState.value) return
        playingState.value = true
        try {
            coroutineScope {
                val notes = score.notes.sortedBy { it.startMs }
                if (notes.isEmpty()) return@coroutineScope
                val startWall = System.currentTimeMillis()
                for (n in notes) {
                    val now = System.currentTimeMillis()
                    val target = startWall + n.startMs.toLong()
                    if (target > now) delay(target - now)
                    val dur = n.durationMs.coerceIn(80.0, 1200.0).toInt()
                    launch(Dispatchers.IO) { PianoSynth.voice(n.midi.toFloat(), dur) }
                }
            }
        } finally {
            playingState.value = false
            onFinished()
        }
    }

    fun isPlaying(): Boolean = playingState.value
}
