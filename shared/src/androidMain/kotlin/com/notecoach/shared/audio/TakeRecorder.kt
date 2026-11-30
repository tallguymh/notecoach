@file:JvmName("TakeRecorderAndroid")

package com.notecoach.shared.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean

private class TakeRecorderImpl(
    override val sampleRate: Int = 22050,
) : TakeRecorder {

    private val active = AtomicBoolean(false)
    private var job: Job? = null

    override val isActive: Boolean get() = active.get()

    override fun start(
        scope: CoroutineScope,
        outFile: OutFile,
        onDone: (OutFile) -> Unit,
        onFail: (Throwable) -> Unit,
    ) {
        if (active.get()) return
        active.set(true)
        job = scope.launch(Dispatchers.IO) {
            try {
                val rate = resolveSampleRate()
                val minBuf = AudioRecord.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                )
                val bufBytes = recorderBufferSizeBytes(minBuf, rate)
                val recorder = newRecorder(rate, bufBytes)
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    onFail(IllegalStateException("Microphone unavailable (AudioRecord failed to initialize)"))
                    return@launch
                }
                val samples = ShortArray(bufBytes / 2)
                outFile.parentFile?.mkdirs()
                val raw = FileOutputStream(File(outFile.absolutePath))
                try {
                    raw.write(ByteArray(44))
                    recorder.startRecording()
                    while (active.get()) {
                        val n = recorder.read(samples, 0, samples.size)
                        if (n > 0) raw.write(samples.toLeBytes(n))
                    }
                } finally {
                    runCatching { recorder.stop() }
                    recorder.release()
                    raw.close()
                }
                patchWavHeader(outFile, rate)
                onDone(outFile)
            } catch (t: Throwable) {
                active.set(false)
                onFail(t)
            }
        }
    }

    /** Pick the requested rate if the device supports it, else a common fallback. */
    private fun resolveSampleRate(): Int {
        for (r in intArrayOf(sampleRate, 44100, 48000, 16000, 8000)) {
            if (AudioRecord.getMinBufferSize(r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0) {
                return r
            }
        }
        return sampleRate
    }

    override fun stop() {
        active.set(false)
    }

    override fun cancel() {
        stop()
        job?.cancel()
        job = null
    }

    @SuppressLint("MissingPermission")
    private fun newRecorder(rate: Int, bufBytes: Int): AudioRecord {
        // UNPROCESSED gives clean audio for pitch, but a number of devices
        // reject it (or never fill the buffer). Fall back through VOICE_RECOGNITION
        // (good for speech) and MIC until one initializes.
        val sources = intArrayOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(
                    src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes,
                )
            }.getOrNull() ?: continue
            if (rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec.release() }
        }
        // Nothing initialized: return a MIC recorder so the caller's state
        // check reports a clear failure instead of a silent no-op. If even
        // that construction throws, surface a clear error rather than the
        // raw AudioRecord message.
        return runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes,
            )
        }.getOrElse { throw IllegalStateException("Microphone unavailable on this device", it) }
    }

    private fun ShortArray.toLeBytes(count: Int): ByteArray {
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = this[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun patchWavHeader(file: OutFile, rate: Int) {
        if (!file.exists() || file.length() < 44) return
        val dataBytes = file.length() - 44
        RandomAccessFile(file.absolutePath, "rw").use { raf ->
            raf.writeBytes("RIFF")
            raf.writeIntLE((44 - 8 + dataBytes).toInt())
            raf.writeBytes("WAVEfmt ")
            raf.writeIntLE(16)
            raf.writeShortLE(1)
            raf.writeShortLE(1)
            raf.writeIntLE(rate)
            raf.writeIntLE(rate * 2)
            raf.writeShortLE(2)
            raf.writeShortLE(16)
            raf.writeBytes("data")
            raf.writeIntLE(dataBytes.toInt())
        }
    }
}

actual class OutFile(path: String) {
    private val file: File = File(path)
    actual val absolutePath: String get() = file.absolutePath
    actual val name: String get() = file.name
    actual val parentFile: OutFile? get() = file.parentFile?.let { OutFile(it.absolutePath) }
    actual fun exists(): Boolean = file.exists()
    actual fun length(): Long = file.length()
    actual fun mkdirs(): Boolean = file.mkdirs()
    actual fun readBytes(): ByteArray = file.readBytes()
}

actual fun createRecorder(sampleRate: Int): TakeRecorder = TakeRecorderImpl(sampleRate)

actual fun createOutFile(path: String): OutFile = OutFile(path)

private fun RandomAccessFile.writeIntLE(v: Int) {
    write(v and 0xFF)
    write((v shr 8) and 0xFF)
    write((v shr 16) and 0xFF)
    write((v shr 24) and 0xFF)
}

private fun RandomAccessFile.writeShortLE(v: Int) {
    write(v and 0xFF)
    write((v shr 8) and 0xFF)
}