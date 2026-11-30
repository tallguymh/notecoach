package com.notecoach.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.notecoach.shared.audio.FrameAnalyzer
import com.notecoach.shared.audio.MicStream
import com.notecoach.shared.audio.PitchFrame
import com.notecoach.shared.audio.TuningProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/**
 * The Android microphone: raw capture via AudioRecord (44.1 kHz, UNPROCESSED),
 * fed through the shared [FrameAnalyzer] (one FFT → sustained reading + flux
 * strike), emitting a [PitchFrame] roughly every ~23 ms. The analysis itself
 * is platform-shared with iOS; only the capture and the WAV sink are Android.
 *
 * [expectedProvider] supplies the note the practice engine is currently
 * waiting for, turning blind transcription into score-informed following.
 */
class MicPitchStream(
    private val sampleRate: Int = 44100,
    private val bufSize: Int = 4096,
    private val hop: Int = 1024,
    private val tuning: TuningProfile? = null,
    private val expectedProvider: (() -> Int?)? = null,
) : MicStream {
    private val channel = Channel<PitchFrame>(Channel.BUFFERED)
    private val analyzer = FrameAnalyzer(sampleRate, bufSize, tuning)
    override val frames: Flow<PitchFrame> = channel.receiveAsFlow()
    private var job: Job? = null
    private var rec: AudioRecord? = null
    @Volatile private var running = false

    // Optional diagnostics sink: the raw mic audio exactly as the pipeline
    // hears it, for offline replay/tuning against the Python twin.
    @Volatile private var recordFile: java.io.File? = null

    /** Capture the next session's raw mic audio to [file] (a WAV is written). */
    fun enableRecording(file: java.io.File) {
        recordFile = file
    }

    @SuppressLint("MissingPermission") // permission checked by the caller
    override fun start(scope: CoroutineScope): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return false

        val record: AudioRecord
        try {
            record = AudioRecord(
                MediaRecorder.AudioSource.UNPROCESSED,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 4, hop * 4),
            )
        } catch (_: Exception) {
            return false
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }
        rec = record

        running = true
        job = scope.launch(Dispatchers.IO) {
            val pcm = ShortArray(hop)
            val pcmBytes = ByteArray(hop * 2)
            val ring = FloatArray(bufSize)
            // Reused for every hop: a fresh 4096-float allocation each ~23 ms
            // was steady GC churn on-device.
            val window = FloatArray(bufSize)
            var ringHead = 0
            var wavFile: java.io.File? = null
            var wavOut: java.io.FileOutputStream? = null
            var wavBytes = 0L
            var frameCount = 0
            try {
                record.startRecording()
                wavFile = recordFile
                if (wavFile != null) {
                    runCatching { wavOut = openWav(wavFile) }
                }
                while (running && isActive) {
                    val n = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                    if (n <= 0) continue
                    if (wavOut != null && wavFile != null) {
                        for (i in 0 until n) {
                            val v = pcm[i].toInt()
                            pcmBytes[i * 2] = (v and 0xFF).toByte()
                            pcmBytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                        }
                        runCatching { wavOut.write(pcmBytes, 0, n * 2); wavBytes += n * 2L }
                        // Re-patch the header every ~2.3 s: if the process is
                        // killed mid-session (screen-off death), the capture is
                        // still a valid, playable WAV up to the last patch.
                        if (frameCount % 100 == 99) runCatching { patchWavSizes(wavFile, wavBytes) }
                        frameCount++
                    }
                    for (i in 0 until n) {
                        ring[ringHead] = pcm[i].toFloat() / 32768f
                        ringHead = (ringHead + 1) % bufSize
                    }
                    val startIdx = (ringHead - bufSize + bufSize) % bufSize
                    for (j in 0 until bufSize) {
                        window[j] = ring[(startIdx + j) % bufSize]
                    }
                    val frame = analyzer.process(window, System.currentTimeMillis(), expectedProvider?.invoke())
                    channel.trySend(frame)
                }
            } catch (_: Exception) {
                // recorder released or stopped underneath us; treat as end of stream
            } finally {
                val f = wavFile
                val out = wavOut
                if (f != null && out != null) {
                    runCatching { closeWav(f, out, wavBytes) }
                }
                runCatching { record.release() }
            }
        }
        return true
    }

    override fun stop() {
        running = false
        job?.cancel()
        job = null
        // Interrupt any in-flight blocking read; the coroutine's finally releases it.
        runCatching { rec?.stop() }
        rec = null
        // A stale recording handle once survived into later sessions and let a
        // short test session overwrite a real diagnostic recording.
        recordFile = null
    }

    // --- Minimal WAV sink (mono PCM16) -------------------------------------

    private fun openWav(f: java.io.File): java.io.FileOutputStream {
        val out = java.io.FileOutputStream(f)
        val h = java.io.DataOutputStream(out)
        h.writeBytes("RIFF"); h.writeInt(java.lang.Integer.reverseBytes(0)); h.writeBytes("WAVE")
        h.writeBytes("fmt "); h.writeInt(java.lang.Integer.reverseBytes(16))
        h.writeShort(java.lang.Short.reverseBytes(1).toInt())          // PCM
        h.writeShort(java.lang.Short.reverseBytes(1).toInt())          // mono
        h.writeInt(java.lang.Integer.reverseBytes(sampleRate))
        h.writeInt(java.lang.Integer.reverseBytes(sampleRate * 2))    // byte rate
        h.writeShort(java.lang.Short.reverseBytes(2).toInt())          // block align
        h.writeShort(java.lang.Short.reverseBytes(16).toInt())          // bits
        h.writeBytes("data"); h.writeInt(java.lang.Integer.reverseBytes(0))
        h.flush()
        return out
    }

    /** Write the current sizes into the header (a killed process then still
     *  leaves a playable file with correct lengths). */
    private fun patchWavSizes(f: java.io.File, bytes: Long) {
        val raf = java.io.RandomAccessFile(f, "rw")
        try {
            raf.seek(4); raf.writeInt(java.lang.Integer.reverseBytes((36 + bytes).toInt()))
            raf.seek(40); raf.writeInt(java.lang.Integer.reverseBytes(bytes.toInt()))
        } finally {
            raf.close()
        }
    }

    /** Patch the RIFF/data sizes once the audio has all been written. */
    private fun closeWav(f: java.io.File, out: java.io.FileOutputStream, bytes: Long) {
        runCatching { out.close() }
        runCatching { patchWavSizes(f, bytes) }
    }
}
