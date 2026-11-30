package com.notecoach.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.notecoach.shared.model.Pitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Synthesized piano voice: additive partials with slight inharmonicity,
 * fast attack and per-partial exponential decay (higher partials die
 * sooner), which is what makes it read as "piano" rather than a beep.
 *
 * Voices are independent — several notes (a chord) can sound together —
 * so the song playthrough keeps both harmony and tempo.
 */
object PianoSynth {
    private const val SAMPLE_RATE = 22050
    private val amps = doubleArrayOf(1.0, 0.52, 0.30, 0.17, 0.10, 0.06, 0.035)

    /**
     * Plays one note and suspends until its voice has finished sounding,
     * so callers can launch several concurrently for chords.
     */
    suspend fun voice(midi: Float, durationMs: Int, velocity: Float = 1f) {
        val freq = Pitch.midiToHz(midi.toDouble()).coerceIn(50.0, 4000.0)
        val durMs = durationMs.coerceIn(60, 3000)
        var track: AudioTrack? = null
        try {
            val samples = withContext(Dispatchers.IO) { render(freq, durMs, velocity) }
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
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
                .setBufferSizeInBytes(samples.size * 2)
                .build()
            track.write(samples, 0, samples.size)
            track.play()
            delay(durMs.toLong())
        } catch (_: Exception) {
        } finally {
            runCatching {
                track?.stop()
                track?.release()
            }
        }
    }

    private fun render(freq: Double, durationMs: Int, velocity: Float): ShortArray {
        val n = (SAMPLE_RATE * durationMs / 1000.0).toInt().coerceAtLeast(220)
        val t = (SAMPLE_RATE * 0.004).toInt().coerceAtLeast(1)
        val out = ShortArray(n)
        val partials = amps.size
        val f = DoubleArray(partials) { h ->
            val k = h + 1
            // slight inharmonicity: partials stretch sharp like real strings
            freq * k * sqrt(1.0 + 0.0004 * k * k)
        }
        val w = DoubleArray(partials) { h ->
            val fr = f[h]
            if (fr > SAMPLE_RATE * 0.45) 0.0 else 2.0 * PI * fr / SAMPLE_RATE
        }
        val phase = DoubleArray(partials)
        val amp = DoubleArray(partials) { h -> amps[h] * velocity }
        val endFade = (SAMPLE_RATE * 0.02).toInt().coerceAtMost(n / 4)
        for (i in 0 until n) {
            val sec = i.toDouble() / SAMPLE_RATE
            // fast attack, then overall string decay
            val env = if (i < t) i.toDouble() / t else exp(-3.0 * sec)
            var s = 0.0
            for (h in 0 until partials) {
                val ww = w[h]
                if (ww == 0.0) continue
                phase[h] += ww
                // higher partials damp faster
                s += amp[h] * exp(-0.7 * h * sec) * sin(phase[h])
            }
            var v = s * env * 0.5
            if (i >= n - endFade) v *= (n - i).toDouble() / endFade
            out[i] = (v * 32767.0).coerceIn(-32767.0, 32767.0).toInt().toShort()
        }
        return out
    }
}
