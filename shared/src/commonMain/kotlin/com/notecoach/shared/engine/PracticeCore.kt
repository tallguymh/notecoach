package com.notecoach.shared.engine

import com.notecoach.shared.audio.MicStream
import com.notecoach.shared.audio.PitchFrame
import com.notecoach.shared.audio.TuningProfile
import com.notecoach.shared.model.FeedbackEvent
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.PlayedNote
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.SessionReport
import com.notecoach.shared.model.Verdict
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import com.notecoach.shared.nowEpochMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Orchestrates one practice session: streams the microphone into the score
 * follower, exposes live UI state, plays the expected note on request, and
 * produces a [SessionReport] when the session ends or the song is finished.
 *
 * Platform-neutral: the microphone ([MicStream]) and the demo note sound
 * ([NoteSynth]) are injected, diagnostics go through [DiagWriter], and time
 * comes from [getTimeMillis] — so Android and iOS run the exact same engine,
 * tested by the exact same suite.
 *
 * The session is student-driven end to end: the playhead is the follower's
 * follow position (the note being waited on), never the wall clock, so the
 * staff starts, advances, and jumps only when the student actually plays.
 *
 * All timestamps handed to the [ScoreFollower] are **session-relative**: the
 * microphone emits epoch-based times, so we subtract the moment the session
 * started. The score's note times are 0-based, and comparing the two directly
 * was marking every note as missed within seconds.
 */
class PracticeCore(
    val reference: ReferenceScore,
    private val melodyLine: Boolean = true,
    private val tuning: TuningProfile? = null,
    private val mic: MicStream,
    private val synth: NoteSynth? = null,
) {

    val follower = ScoreFollower(reference, melodyLine)

    private var micJob: Job? = null

    /** While set, incoming strikes are dropped (the "Hear note" demo is sounding). */
    @Volatile private var ignoreStrikesUntilMs = 0L

    companion object {
        /** Frames a sustained reading must hold before it counts as "Heard". */
        private const val SUSTAIN_FRAMES_TO_SHOW = 5
    }

    /** Wall-clock time the current session began; used to make timestamps 0-based. */
    @Volatile private var sessionStartMs = 0L

    private val _running = MutableStateFlow(false)
    val runningFlow: StateFlow<Boolean> = _running

    private val _lastEvent = MutableStateFlow<FeedbackEvent?>(null)
    val lastEvent: StateFlow<FeedbackEvent?> = _lastEvent

    private val _history = MutableStateFlow<List<FeedbackEvent>>(emptyList())
    val history: StateFlow<List<FeedbackEvent>> = _history

    private val _report = MutableStateFlow<SessionReport?>(null)
    val report: StateFlow<SessionReport?> = _report

    private val _latestHeard = MutableStateFlow<PlayedNote?>(null)
    val latestHeard: StateFlow<PlayedNote?> = _latestHeard

    private val _cursor = MutableStateFlow(0)
    val cursor: StateFlow<Int> = _cursor

    /**
     * Follow-playhead time (the score position being waited on), refreshed on
     * every judgement. The staff view scrolls from this; a note *index* alone
     * jumps in steps and cannot drive a smooth follow-along.
     */
    private val _timeMs = MutableStateFlow(0L)
    val timeMs: StateFlow<Long> = _timeMs

    private var countCorrect = 0
    private var countWrong = 0
    private var countOctave = 0
    private var countExtra = 0
    private var countMissed = 0
    private var runLen = 0
    private var bestRun = 0

    /** Diagnostics sink, when a platform has armed recording. */
    private var diag: DiagWriter? = null

    val isRunning: Boolean get() = _running.value
    val totalNotes: Int get() = follower.reference.notes.size
    val expectedNow: NoteEvent? get() = follower.expectedNow
    val finished: Boolean get() = follower.isFinished

    private fun nowMs(): Long = nowEpochMs() - sessionStartMs


    fun buildReport(): SessionReport = SessionReport(
        totalStrikes = countCorrect + countWrong + countOctave + countExtra,
        correct = countCorrect,
        wrongNote = countWrong,
        wrongOctave = countOctave,
        extra = countExtra,
        missed = countMissed,
        bestRun = bestRun,
    )

    /** Arm diagnostics for this session; null disarms. */
    fun attachDiagnostics(writer: DiagWriter?) {
        runCatching { diag?.close() }
        diag = writer
        writer?.line(
            "# title=${reference.title} notes=${reference.notes.size} " +
                "started=${nowEpochMs()} dt=23ms grid=44100/4096/1024",
        )
    }

    fun startSession(scope: CoroutineScope) {
        if (isRunning) return
        resetSession()
        if (mic.start(scope)) {
            micJob = scope.launch {
                mic.frames.collect { onFrame(it) }
            }
        } else {
            _running.value = false
            _lastEvent.value = FeedbackEvent(
                0, null, null, Verdict.EXTRA,
                "Could not start microphone — grant audio permission first.",
            )
        }
    }

    /** Begin a session with no microphone, so tests can drive [onFrame] directly. */
    fun beginSessionWithoutMic() {
        if (isRunning) return
        resetSession()
    }

    private fun resetSession() {
        sessionStartMs = nowEpochMs()
        _running.value = true
        _report.value = null
        _history.value = emptyList()
        _latestHeard.value = null
        _lastEvent.value = null
        ignoreStrikesUntilMs = 0L
        countCorrect = 0
        countWrong = 0
        countOctave = 0
        countExtra = 0
        countMissed = 0
        runLen = 0
        bestRun = 0
        follower.reset()
        sustainNote = null
        sustainCount = 0
        _timeMs.value = follower.followMs.toLong()
        _cursor.value = follower.cursor
    }

    /**
     * One microphone frame. The flux strike detector marks freshly struck
     * notes (sustained ringing does not); those become the strikes the
     * follower judges. The sustained reading only updates the "Heard" line.
     */
    // The sustained reading flaps between noise peaks when nothing is
    // playing; only a reading stable for several consecutive frames counts
    // as "what's sounding now". Strikes always update it immediately.
    private var sustainNote: Int? = null
    private var sustainCount = 0

    fun onFrame(frame: PitchFrame) {
        val sustained = frame.midi?.roundToInt()
        if (sustained != null) {
            if (sustained == sustainNote) sustainCount++ else {
                sustainNote = sustained
                sustainCount = 1
            }
            if (sustainCount == SUSTAIN_FRAMES_TO_SHOW) {
                _latestHeard.value = PlayedNote(frame.tsMs - sessionStartMs, sustained, frame.cents)
            }
        } else {
            sustainNote = null
            sustainCount = 0
        }
        val strike = frame.strikeMidi ?: return
        val rel = PlayedNote(frame.tsMs - sessionStartMs, strike, frame.cents)
        _latestHeard.value = rel
        logDiag("S,${rel.atMs},${rel.midi}")
        _handleStrike(rel)
    }

    fun stopSession() {
        if (!isRunning) return
        _running.value = false
        micJob?.cancel()
        micJob = null
        mic.stop()
        closeDiagnostics()
        _report.value = buildReport()
    }

    fun finishIfDone() {
        if (isRunning && follower.isFinished) {
            _running.value = false
            micJob?.cancel()
            micJob = null
            mic.stop()
            closeDiagnostics()
            _cursor.value = follower.cursor
            _timeMs.value = follower.followMs.toLong()
            _report.value = buildReport()
        }
    }

    /** Per-note checking (true) or silent following with drift detection (false). */
    var strictChecking: Boolean
        get() = follower.strict
        set(on) { follower.strict = on }

    fun setLoop(startIndex: Int, endIndexInclusive: Int) =
        follower.setLoop(startIndex, endIndexInclusive)

    fun clearLoop() = follower.clearLoop()

    val loopRange: IntRange? get() = follower.loopRange

    fun skipCurrent() {
        if (!isRunning) return
        follower.skipCurrent(nowMs())?.let { _recordEvent(it) }
        finishIfDone()
    }

    suspend fun hearExpected() {
        val n = follower.expectedNow ?: return
        // The demo sounds through the speaker while the microphone listens;
        // without this guard the follower hears the demo and advances the
        // cursor for a note the student never played.
        ignoreStrikesFor(1100L)
        synth?.voice(n.midi.toFloat(), 900, 1f)
    }

    /**
     * Drop incoming strikes for the next [ms] — used whenever the app itself
     * makes sound (Hear-note demo, metronome ticks): the mic hears it too, and
     * a metronome tick is an E5 exactly like a graded melody note.
     */
    fun ignoreStrikesFor(ms: Long) {
        ignoreStrikesUntilMs = maxOf(ignoreStrikesUntilMs, nowEpochMs() + ms)
    }

    private fun _handleStrike(struck: PlayedNote) {
        if (!isRunning) return
        if (nowEpochMs() < ignoreStrikesUntilMs) return
        val events = follower.onStrike(struck)
        for (ev in events) _recordEvent(ev)
        // Follow mode advances silently: with no verdict events to record, the
        // staff playhead would freeze and following would look like deafness.
        // Refresh the playhead state after every strike regardless of mode.
        _cursor.value = follower.cursor
        _timeMs.value = follower.followMs.toLong()
        finishIfDone()
    }

    private fun _recordEvent(ev: FeedbackEvent) {
        _lastEvent.value = ev
        _cursor.value = follower.cursor
        _timeMs.value = follower.followMs.toLong()
        logDiag("E,${ev.timeMs},${ev.played?.midi ?: -1},${ev.expected?.midi ?: -1},${ev.verdict.name},${follower.cursor}")
        when (ev.verdict) {
            Verdict.CORRECT -> {
                countCorrect++
                runLen++
                if (runLen > bestRun) bestRun = runLen
            }
            Verdict.WRONG_NOTE -> countWrong++
            Verdict.WRONG_OCTAVE -> countOctave++
            Verdict.EXTRA -> countExtra++
            Verdict.MISSED -> countMissed++
        }
        if (ev.verdict != Verdict.CORRECT) runLen = 0
        // Verdicts keep their colour on the staff, so retain far more than the
        // screen shows: the history row renders the last 20, but the score
        // colours every note judged so far.
        _history.value = (_history.value + ev).takeLast(512)
    }

    private fun logDiag(line: String) {
        diag?.let { runCatching { it.line(line) } }
    }

    private fun closeDiagnostics() {
        runCatching { diag?.close() }
        diag = null
    }
}
