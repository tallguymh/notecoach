package com.notecoach.app.engine

import com.notecoach.app.audio.MicPitchStream
import com.notecoach.app.audio.PianoSynth
import com.notecoach.shared.audio.TuningProfile
import com.notecoach.shared.engine.DiagWriter
import com.notecoach.shared.engine.NoteSynth
import com.notecoach.shared.engine.PracticeCore
import com.notecoach.shared.model.FeedbackEvent
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.PlayedNote
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.SessionReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * The Android practice engine: the shared [PracticeCore] plus this platform's
 * services — an AudioRecord-backed [MicPitchStream], the AudioTrack
 * [PianoSynth] for the Hear-note demo, and file-backed diagnostics (the raw
 * WAV capture and the decision log pulled over USB for offline tuning).
 *
 * All session logic — following, verdicts, drift, loops, the report — lives
 * in the shared core and is identical on iOS.
 */
class PracticeEngine(
    reference: ReferenceScore,
    melodyLine: Boolean = true,
    tuning: TuningProfile? = null,
) {
    // Late-bound: the stream's provider closes over the core, which is
    // constructed with the stream — Kotlin can't infer through the cycle, so
    // the core is declared first and the provider reads it at call time.
    private var coreField: PracticeCore? = null
    private val core: PracticeCore get() = coreField!!
    private val mic: MicPitchStream = MicPitchStream(tuning = tuning, expectedProvider = {
        coreField?.follower?.expectedNow?.midi
    })

    init {
        coreField = PracticeCore(
            reference = reference,
            melodyLine = melodyLine,
            tuning = tuning,
            mic = mic,
            synth = NoteSynth { midi, durationMs, velocity ->
                PianoSynth.voice(midi, durationMs, velocity)
            },
        )
    }

    val follower get() = core.follower

    // --- live session state (delegated) ---

    val runningFlow: StateFlow<Boolean> get() = core.runningFlow
    val lastEvent: StateFlow<FeedbackEvent?> get() = core.lastEvent
    val history: StateFlow<List<FeedbackEvent>> get() = core.history
    val report: StateFlow<SessionReport?> get() = core.report
    val latestHeard: StateFlow<PlayedNote?> get() = core.latestHeard
    val cursor: StateFlow<Int> get() = core.cursor
    val timeMs: StateFlow<Long> get() = core.timeMs

    val isRunning: Boolean get() = core.isRunning
    val totalNotes: Int get() = core.totalNotes
    val expectedNow: NoteEvent? get() = core.expectedNow
    val finished: Boolean get() = core.finished

    // --- diagnostics: raw audio + every live decision, for offline replay ---

    /** Files of the most recent diagnostics session, for pulling via adb. */
    var lastDiagnostics: Pair<File, File>? = null
        private set

    private class FileDiagWriter(private val log: java.io.BufferedWriter) : DiagWriter {
        override fun line(text: String) {
            // Flush per line: a hard kill (screen-off process death) must not
            // swallow what was already played.
            runCatching {
                log.write(text)
                log.newLine()
                log.flush()
            }
        }

        override fun close() {
            runCatching { log.close() }
        }
    }

    fun startSession(scope: CoroutineScope, diagnosticsDir: File? = null) {
        openDiagnostics(diagnosticsDir)
        core.startSession(scope)
    }

    /** Begin a session with no microphone, so tests can drive frames directly. */
    internal fun beginSessionWithoutMic(diagnosticsDir: File? = null) {
        openDiagnostics(diagnosticsDir)
        core.beginSessionWithoutMic()
    }

    private fun openDiagnostics(dir: File?) {
        if (dir == null) return
        runCatching {
            dir.mkdirs()
            // Timestamped names: a later session can never overwrite an
            // earlier recording (a short test session once destroyed the
            // only real-piano capture this way).
            val stamp = System.currentTimeMillis()
            val wav = File(dir, "session-$stamp.wav")
            val logF = File(dir, "session-$stamp.log")
            lastDiagnostics = wav to logF
            mic.enableRecording(wav)
            core.attachDiagnostics(FileDiagWriter(logF.bufferedWriter()))
        }
    }

    // --- session control (delegated) ---

    fun stopSession() = core.stopSession()
    fun skipCurrent() = core.skipCurrent()
    suspend fun hearExpected() = core.hearExpected()
    fun ignoreStrikesFor(ms: Long) = core.ignoreStrikesFor(ms)

    var strictChecking: Boolean
        get() = core.strictChecking
        set(on) { core.strictChecking = on }

    fun setLoop(startIndex: Int, endIndexInclusive: Int) = core.setLoop(startIndex, endIndexInclusive)
    fun clearLoop() = core.clearLoop()
    val loopRange: IntRange? get() = core.loopRange

    /** Test/diagnostic hook: feed one analysed frame directly. */
    internal fun onFrame(frame: com.notecoach.shared.audio.PitchFrame) = core.onFrame(frame)
}
