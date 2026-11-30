package com.notecoach.shared.audio

import com.notecoach.shared.nowEpochMs
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.get
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.setActive

/**
 * The iOS microphone: AVAudioEngine capture at the same 44.1 kHz / 4096-sample
 * window / 1024 hop grid as Android, fed through the shared [FrameAnalyzer] —
 * the FFT, salience and flux-strike pipeline is literally the same Kotlin
 * code, compiled for arm64.
 *
 * The audio session (category play-and-record, measurement mode — iOS's
 * closest equivalent to Android's UNPROCESSED source) is configured by the
 * APP before starting the stream via [ensureAudioSessionActive], because
 * session activation is where iOS surfaces the microphone-permission prompt.
 */
@OptIn(ExperimentalForeignApi::class)
class IosMicStream(
    private val tuning: TuningProfile? = null,
    private val expectedProvider: (() -> Int?)? = null,
) : MicStream {
    private val channel = Channel<PitchFrame>(Channel.BUFFERED)
    private val analyzer = FrameAnalyzer(SAMPLE_RATE_I, FRAME_SIZE, tuning)

    override val frames: Flow<PitchFrame> = channel.receiveAsFlow()

    private var engine: AVAudioEngine? = null

    private companion object {
        const val SAMPLE_RATE = 44100.0
        const val SAMPLE_RATE_I = 44100
        const val FRAME_SIZE = 4096
        const val HOP = 1024
    }

    private val ring = FloatArray(FRAME_SIZE)
    private var ringHead = 0

    override fun start(scope: CoroutineScope): Boolean {
        if (engine != null) return true

        return try {
            val eng = AVAudioEngine()
            val format = AVAudioFormat(
                standardFormatWithSampleRate = SAMPLE_RATE,
                channels = 1u,
            ) ?: return false

            // A repeating ring accumulates hop-sized callbacks; each time a
            // full window is fresh, one analysed frame is emitted — the same
            // cadence as the Android loop.
            eng.inputNode.installTapOnBus(
                bus = 0u,
                bufferSize = HOP.toUInt(),
                format = format,
            ) { buffer: AVAudioPCMBuffer?, _ ->
                if (buffer != null) {
                    val n = minOf(HOP, buffer.frameLength.toInt())
                    if (n > 0) {
                        val data = buffer.floatChannelData
                        if (data != null) {
                            val samples = data[0]
                            if (samples != null) {
                                for (i in 0 until n) {
                                    ring[ringHead] = samples[i]
                                    ringHead = (ringHead + 1) % FRAME_SIZE
                                }
                                val startIdx = (ringHead - FRAME_SIZE + FRAME_SIZE) % FRAME_SIZE
                                val window = FloatArray(FRAME_SIZE)
                                for (j in 0 until FRAME_SIZE) {
                                    window[j] = ring[(startIdx + j) % FRAME_SIZE]
                                }
                                val frame = analyzer.process(window, nowEpochMs(), expectedProvider?.invoke())
                                channel.trySend(frame)
                            }
                        }
                    }
                }
            }

            eng.prepare()
            val started = memScoped {
                val err = alloc<ObjCObjectVar<platform.Foundation.NSError?>>()
                eng.startAndReturnError(err.ptr)
            }
            if (!started) return false
            engine = eng
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun stop() {
        try {
            engine?.inputNode?.removeTapOnBus(0u)
            engine?.stop()
        } catch (_: Exception) {
        }
        engine = null
    }
}

/**
 * Minimal audio-session gate for the app to call before [IosMicStream.start]:
 * play-and-record in measurement mode (no gain-riding, no voice processing,
 * so the raw piano spectrum reaches the detector). Returns false when the
 * microphone permission has not been granted.
 */
@OptIn(ExperimentalForeignApi::class)
fun ensureAudioSessionActive(): Boolean = try {
    val session = AVAudioSession.sharedInstance()
    session.setCategory(
        "AVAudioSessionCategoryPlayAndRecord",
        mode = "AVAudioSessionModeMeasurement",
        options = 0u,
        error = null,
    )
    session.setActive(true, null)
    true
} catch (_: Exception) {
    false
}
