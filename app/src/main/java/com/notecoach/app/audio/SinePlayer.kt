package com.notecoach.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.notecoach.shared.model.Pitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.sin

/**
 * Plays a short sine tone at a given frequency — used so the player can
 * "hear the note they're supposed to play" without needing an instrument reference.
 */
object SinePlayer {
    private const val SAMPLE_RATE = 22050
    @Volatile private var busy = false

    suspend fun play(midi: Float, durationMs: Int = 600, volumeDb: Float = -12f) {
        val freq = Pitch.midiToHz(midi.toDouble()).coerceIn(60.0, 6000.0)
        withContext(Dispatchers.IO) {
            if (busy) return@withContext
            busy = true
            try {
                val n = (SAMPLE_RATE * durationMs / 1000.0).toInt().coerceAtLeast(220)
                val out = ShortArray(n)
                val attack = n / 6
                val release = n / 3
                for (i in 0 until n) {
                    val env = when {
                        i < attack -> i.toFloat() / attack
                        i > n - release -> (n - i).toFloat() / release
                        else -> 1.0f
                    }
                    val v = sin(2 * PI * freq * i / SAMPLE_RATE)
                    out[i] = (v * env * 0.6 * 32767).toInt().toShort()
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(out.size * 2)
                    .build()
                track.setVolume(Math.pow(10.0, volumeDb.coerceIn(-30f, 6f) / 20.0).toFloat())
                track.write(out, 0, out.size)
                track.play()
                Thread.sleep(durationMs.toLong())
                track.stop()
                track.release()
            } finally {
                busy = false
            }
        }
    }
}
