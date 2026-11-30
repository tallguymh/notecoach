package com.notecoach.shared.engine

import com.notecoach.shared.model.FeedbackEvent
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.Pitch
import com.notecoach.shared.model.PlayedNote
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.Verdict
import kotlin.math.abs

/**
 * A patient ear that judges pitch and keeps the student located in the score.
 *
 * The passage of time never marks a note missed: the follower waits at the
 * expected note for as long as it takes, and judgement comes only from strikes
 *
 *  - the matching pitch advances the cursor (octave errors advance with a
 *    warning),
 *  - a note that is part of the full score around the playhead but not the
 *    melody (the other hand) is ignored: the student may play both hands,
 *  - a mismatching pitch is first checked against the recent run of played
 *    notes — if that run lines up with a contiguous stretch of the song
 *    somewhere else, the student is playing in the wrong area: the cursor
 *    jumps there (forward gaps are marked missed so the report stays honest)
 *    and the feedback says they are back on track,
 *  - otherwise it is a plain wrong note at the current spot.
 *
 * Grading follows the melody line (the highest note of each simultaneity),
 * because the microphone hears one pitch at a time; accompaniment notes from the
 * full score are tolerated; the staff still draws the full score, left hand
 * included.
 */
class ScoreFollower(
    val reference: ReferenceScore,
    private val melodyLine: Boolean = true,
) {
    private val notes: List<NoteEvent> =
        if (melodyLine) reduceToMelody(reference.notes) else reference.notes.sortedBy { it.startMs }

    /**
     * The full score (both hands), sorted by start time, used to recognise an
     * accompaniment note: playing the left hand while the melody is graded must
     * not read as a mistake. Each entry is (startMs, midi).
     */
    private val fullByStart: List<Pair<Double, Int>> =
        reference.notes.sortedBy { it.startMs }.map { it.startMs to it.midi }

    /** Start indices into [fullByStart] for a range scan (all notes, by start time). */
    private val fullStarts: DoubleArray = DoubleArray(fullByStart.size) { fullByStart[it].first }

    /** Pitch of each note in [fullByStart], parallel to [fullStarts]. */
    private val fullMidis: IntArray = IntArray(fullByStart.size) { fullByStart[it].second }

    /**
     * The (start, midi) pairs that make up the graded melody line. A full-score
     * note that is NOT one of these is accompaniment (an inner voice or the other
     * hand) and may be ignored; a melody note is always graded, even when it is
     * not the one currently awaited.
     */
    private val melodyKeys: Set<Pair<Double, Int>> =
        if (melodyLine) notes.map { it.startMs to it.midi }.toSet() else emptySet()

    /** Start index of each pitch in [notes], so area recovery can find candidates fast. */
    private val indicesByPitch: Map<Int, List<Int>> = notes.withIndex()
        .groupBy({ it.value.midi }, { it.index })

    /** Recent strikes (oldest first) used to recognise which part of the song is being played. */
    private val heardRecent = ArrayDeque<PlayedNote>()

    /** Session-relative time of the last area recovery; suppresses cascade jumps. */
    private var lastRecoveryAtMs: Long = Long.MIN_VALUE / 4

    var cursor: Int = 0
        private set

    /** Re-arm the follower for a fresh session. */
    fun reset() {
        cursor = 0
        heardRecent.clear()
        lastRecoveryAtMs = Long.MIN_VALUE / 4
        loopRange = null
    }

    val isFinished: Boolean get() = cursor >= notes.size
    val expectedNow: NoteEvent? get() = notes.getOrNull(cursor)

    /**
     * Section loop: when the cursor advances past [IntRange.last] it wraps
     * back to [IntRange.first] — practise a difficult passage over and over
     * without restarting the session. Cleared by [reset].
     */
    var loopRange: IntRange? = null
        private set

    fun setLoop(startIndex: Int, endIndexInclusive: Int) {
        if (startIndex < 0 || endIndexInclusive >= notes.size || startIndex > endIndexInclusive) return
        loopRange = startIndex..endIndexInclusive
    }

    fun clearLoop() {
        loopRange = null
    }

    /**
     * Two practice modes:
     *  - [strict] (default): every strike is graded — per-note verdicts,
     *    octave warnings, the full report.
     *  - follow: the cursor follows silently; per-note verdicts are
     *    suppressed and the ONLY intervention is a complete deviation to a
     *    similar-sounding section elsewhere in the song, which needs an even
     *    longer run to count (see [FOLLOW_MIN_MATCH_NOTES]).
     */
    var strict: Boolean = true

    private fun minMatchNotes(): Int = if (strict) MIN_MATCH_NOTES else FOLLOW_MIN_MATCH_NOTES

    /** Wrap back to the loop start once the cursor passes the loop's end. */
    private fun wrapLoop() {
        val r = loopRange ?: return
        if (cursor > r.last) {
            cursor = r.first
            heardRecent.clear() // stale strikes must not fake a wrong-area match after the wrap
        }
    }

    /** Where the follow-playhead sits: the start of the note being waited on. */
    val followMs: Double
        get() = expectedNow?.startMs
            ?: (notes.lastOrNull()?.let { it.startMs + it.durationMs } ?: 0.0)

    /** Short melody-style summary of the note, e.g. "C4 (Do)". */
    fun describe(note: NoteEvent): String = "${note.pitchName} (${Pitch.solfege(note.midi)})"

    /**
     * 1-based bar number of a note's start time, from the score's meter (an
     * approximation when the tempo map changes mid-bar — close enough to name
     * where in the piece a note lives, which is what drift feedback needs).
     */
    fun barOf(note: NoteEvent): Int {
        val beatMs = 60_000.0 / reference.bpm.coerceAtLeast(20)
        val barMs = reference.beatsPerBar.coerceIn(1, 32) * 4.0 /
            reference.beatUnit.coerceIn(1, 32) * beatMs
        return (note.startMs / barMs).toInt() + 1
    }

    /** Like [describe] but naming the bar, e.g. "C4 (Do), bar 12". */
    private fun describeAt(note: NoteEvent): String = "${describe(note)}, bar ${barOf(note)}"

    /** Judge a freshly struck note; may also emit the gap events of an area recovery. */
    fun onStrike(played: PlayedNote): List<FeedbackEvent> {
        val expected = notes.getOrNull(cursor)
            ?: return listOf(
                FeedbackEvent(played.atMs, played, null, Verdict.EXTRA, "Extra note: ${Pitch.noteName(played.midi)} — song already finished"),
            )

        val pitchDiff = played.midi - expected.midi
        if (pitchDiff == 0) {
            heardRecent.addLast(played)
            while (heardRecent.size > RECENT_HOLDS) heardRecent.removeFirst()
            cursor++
            wrapLoop()
            if (!strict) return emptyList()
            return listOf(FeedbackEvent(played.atMs, played, expected, Verdict.CORRECT, "Correct! ${describe(expected)}"))
        }

        // The student is playing both hands. A note that belongs to the full
        // score around now (a bass or inner voice) is not a mistake and must not
        // move the cursor or count against them — it is simply not the melody we
        // are following. Such strikes are also kept out of the recent-heard run,
        // so they cannot masquerade as a wrong-area match later.
        if (isAccompaniment(played.midi)) {
            return emptyList()
        }

        heardRecent.addLast(played)
        while (heardRecent.size > RECENT_HOLDS) heardRecent.removeFirst()

        // Before any at-spot judgement, check whether the recent run of struck
        // pitches places the student in a different part of the song. A wrong
        // area is a *pattern*: several notes in a row that line up with a
        // contiguous stretch elsewhere. Two notes are not a pattern — in a
        // piece with any repetition, a pair of stray strikes matches dozens of
        // places, and on the piano that misread the cursor between
        // similar-sounding sections (the exact failure memorising a piece is
        // meant to catch). Three consecutive matches (a semitone of slack per
        // note, for microphone wobble) is the minimum evidence of a real jump.
        recoverToOtherArea(played)?.let { return it }

        // The detector reads the melody from a polyphonic spectrum by harmonic
        // summation, which cannot tell a sounded note from a strong overtone of a
        // lower one: a correctly-played C4 can read as its C5 ghost (the 2nd
        // harmonic). With no wrong-area match found, fold an exact higher octave
        // of the expected note back onto it so the student isn't marked wrong for
        // a ghost. Only ONE octave up is folded — a real octave error is exactly
        // +/-12, and a reading two octaves up (the 4th harmonic) is too far to
        // assume it was the expected key. A note *below* the expected pitch is a
        // real octave error, not an overtone artifact.
        if (pitchDiff == 12) {
            cursor++
            wrapLoop()
            if (!strict) return emptyList()
            return listOf(
                FeedbackEvent(
                    played.atMs, played, expected, Verdict.CORRECT,
                    "Correct! ${describe(expected)} (heard its octave overtone)",
                ),
            )
        }

        if (abs(pitchDiff) == 12) {
            cursor++
            wrapLoop()
            if (!strict) return emptyList()
            return listOf(
                FeedbackEvent(
                    played.atMs, played, expected, Verdict.WRONG_OCTAVE,
                    "Right note, wrong octave — you played ${Pitch.noteName(played.midi)}, song expects ${describe(expected)}",
                ),
            )
        }

        // Follow mode: a wrong note at the current spot is not the moment to
        // intervene — it still feeds the drift matcher (heardRecent), and a
        // real deviation announces itself a few notes later.
        if (!strict) return emptyList()
        return listOf(
            FeedbackEvent(
                played.atMs, played, expected, Verdict.WRONG_NOTE,
                "Not quite — you played ${Pitch.noteName(played.midi)}, expecting ${describe(expected)}. Try again.",
            ),
        )
    }

    /**
     * Detect "playing in the wrong area": the last struck pitches line up with
     * a contiguous run of reference notes somewhere else in the song. Jumps the
     * cursor there — notes jumped over on the way forward are marked missed,
     * a jump backwards is a replay and costs nothing. Returns null when no
     * run of at least [MIN_MATCH_NOTES] consecutive notes matches (the strike
     * is then a wrong note at the spot).
     */
    private fun recoverToOtherArea(played: PlayedNote): List<FeedbackEvent>? {
        if (played.atMs - lastRecoveryAtMs < RECOVERY_COOLDOWN_MS) return null
        if (heardRecent.size < minMatchNotes()) return null

        val lastPitch = heardRecent.last().midi
        val candidates = indicesByPitch[lastPitch] ?: return null

        var bestEnd = -1
        var bestLen = 0
        var bestDist = Int.MAX_VALUE
        for (c in candidates) {
            val dist = abs(c - cursor)
            // Deliberately UNCAPPED in either direction: connecting to a distant
            // section is exactly the memorization failure this app exists to
            // catch, and a cap (an early build allowed only 24 notes forward)
            // made far sections mathematically unreachable — a jump to the very
            // end of the piece was never detected. The anti-coincidence guard
            // is the required run length ([minMatchNotes] consecutive notes),
            // the longest-match preference and the recovery cooldown.
            if (dist < MIN_JUMP_NOTES) continue
            val len = matchLengthEndingAt(c)
            if (len < minMatchNotes()) continue
            if (len > bestLen || (len == bestLen && dist < bestDist)) {
                bestEnd = c
                bestLen = len
                bestDist = dist
            }
        }
        if (bestEnd < 0) return null
        return applyRecovery(bestEnd, bestLen, played)
    }

    /**
     * How many strikes at the tail of [heardRecent] line up with the reference
     * window ending at index `end`, stepping backwards through both, allowing
     * a semitone of error per note (microphone wobble).
     */
    private fun matchLengthEndingAt(end: Int): Int {
        val loose = consecutiveMatches(end, tolerance = 1)
        return if (loose >= minMatchNotes()) loose else 0
    }

    private fun consecutiveMatches(end: Int, tolerance: Int): Int {
        var len = 0
        while (len < heardRecent.size && end - len >= 0) {
            val heard = heardRecent[heardRecent.size - 1 - len]
            if (abs(heard.midi - notes[end - len].midi) > tolerance) break
            len++
        }
        return len
    }

    private fun applyRecovery(endIdx: Int, matchedLen: Int, played: PlayedNote): List<FeedbackEvent> {
        lastRecoveryAtMs = played.atMs
        val from = cursor
        // The matched run's strikes were already heard (judged at the old spot);
        // only notes in front of the run were truly never played.
        val runStart = endIdx - matchedLen + 1
        val events = mutableListOf<FeedbackEvent>()
        if (runStart > from) {
            for (i in from until runStart) {
                events += FeedbackEvent(played.atMs, null, notes[i], Verdict.MISSED, "Skipped: ${describe(notes[i])}")
            }
        }
        val landed = notes[endIdx]
        cursor = endIdx + 1
        // For a forward drift, name the note the student left behind — that is
        // the "you were supposed to be here" a teacher would give.
        val drift = if (endIdx > from) "; you had drifted from ${describeAt(notes[from])}" else ""
        val detail = if (endIdx > from) {
            "moved forward, $matchedLen notes matched, ${runStart - from} skipped"
        } else {
            "found you earlier in the song, $matchedLen notes matched"
        }
        if (!strict) {
            // Follow mode: the skipped-notes list is noise when nothing was
            // being graded; the drift itself is the whole point.
            return listOf(
                FeedbackEvent(
                    played.atMs, played, landed, Verdict.CORRECT,
                    "Drifted — following ${describe(landed)} (note ${endIdx + 1} of ${notes.size}, bar ${barOf(landed)}$drift; $matchedLen notes matched)",
                ),
            )
        }
        events += FeedbackEvent(
            played.atMs, played, landed, Verdict.CORRECT,
            "Back on track — ${describe(landed)} (note ${endIdx + 1} of ${notes.size}$drift; $detail)",
        )
        return events
    }

    fun skipCurrent(nowMs: Long): FeedbackEvent? {
        val expected = notes.getOrNull(cursor) ?: return null
        cursor++
        wrapLoop()
        return FeedbackEvent(nowMs, null, expected, Verdict.MISSED, "Skipped: ${describe(expected)}")
    }

    /**
     * True when [midi] is an *accompaniment* note of the full score starting
     * within [ACCOMPANIMENT_WINDOW_MS] of the note currently waited on: a note
     * that is in the piece but not part of the graded melody line (an inner voice
     * or the other hand). Such a strike — the left hand, say — is ignored rather
     * than judged against the melody. Melody notes are never treated this way, so
     * a real melody note played early is still graded. Only notes near the
     * playhead count, so a pitch occurring elsewhere in the song is not excused.
     */
    private fun isAccompaniment(midi: Int): Boolean {
        if (!melodyLine) return false
        val nowMs = expectedNow?.startMs ?: return false
        var i = lowerBound(fullStarts, nowMs - ACCOMPANIMENT_WINDOW_MS)
        while (i < fullStarts.size && fullStarts[i] <= nowMs + ACCOMPANIMENT_WINDOW_MS) {
            if (fullMidis[i] == midi && (fullStarts[i] to fullMidis[i]) !in melodyKeys) return true
            i++
        }
        return false
    }

    /** First index in [a] whose value is >= [target] (a is sorted ascending). */
    private fun lowerBound(a: DoubleArray, target: Double): Int {
        var lo = 0
        var hi = a.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (a[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        /** Strikes kept for wrong-area recognition: longest match window plus slack. */
        private const val RECENT_HOLDS = 8

        /**
         * Shortest matching run that counts as evidence of the student's
         * position in strict (per-note) mode. Two or three notes match dozens
         * of places in any repetitive piece and misread the cursor between
         * similar sections (measured on a real piano); four consecutive is
         * the smallest pattern that says "you are actually there".
         */
        private const val MIN_MATCH_NOTES = 4

        /**
         * Follow mode has no per-note verdicts, so a drift declaration is its
         * only intervention — it must be rarer still. A real section jump
         * produces five or more matching notes anyway.
         */
        private const val FOLLOW_MIN_MATCH_NOTES = 5

        /** A recovery must move the cursor at least this many notes to count as an area change. */
        private const val MIN_JUMP_NOTES = 3

        /** No second area jump within this session time of the previous one. */
        private const val RECOVERY_COOLDOWN_MS = 4000L

        /**
         * How far either side of the waited-for melody note a full-score note may
         * start and still be accepted as legimate accompaniment (the other hand).
         * Wide enough to cover a chord struck slightly early or late, narrow
         * enough that a pitch occurring elsewhere in the song is not excused.
         */
        private const val ACCOMPANIMENT_WINDOW_MS = 260.0

        /** For practice, collapse chords into the melody line: keep the highest note struck at each start time. */
        fun reduceToMelody(notes: List<NoteEvent>): List<NoteEvent> {
            val grouped = ArrayList<NoteEvent>()
            for (n in notes.sortedBy { it.startMs }) {
                if (grouped.isNotEmpty() && abs(grouped.last().startMs - n.startMs) < 40.0) {
                    val last = grouped.last()
                    if (n.midi > last.midi) grouped[grouped.size - 1] = n
                } else {
                    grouped += n
                }
            }
            return grouped
        }
    }
}
