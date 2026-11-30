package com.notecoach.shared.model

/** A single note in a reference score. `midi` is the standard MIDI note number (60 = middle C). */
data class NoteEvent(
    val midi: Int,
    val startMs: Double,
    val durationMs: Double,
    val velocity: Int = 80,
) {
    val pitchName: String get() = Pitch.noteName(midi)

    fun isSamePitch(other: Int): Boolean = midi == other
}

/** One tempo region of a score: a rate that applies from [startTick] onward. */
data class TempoSegment(
    val startTick: Long,
    val microsPerQuarter: Int,
) {
    /** This segment's rate in beats per minute. */
    val bpm: Int get() = (60_000_000.0 / microsPerQuarter).toInt()
}

/** A song we practice against: a sequence of expected notes with a tempo. */
data class ReferenceScore(
    val title: String,
    val bpm: Int,
    val notes: List<NoteEvent>,
    /** Beats in a bar (the top number of the time signature; 3 for 3/4). */
    val beatsPerBar: Int = 4,
    /** Note value that gets the beat, in note units (the bottom number; 4 for 3/4). */
    val beatUnit: Int = 4,
    /** Ticks per quarter note the score was read at, so a rewrite lands on the
     *  same grid it came from. */
    val ppq: Int = 480,
    /**
     * Tempo changes across the piece, in ticks, exactly as read from the file.
     * Empty for a score with a single steady tempo (the common case): writers
     * then synthesise one tempo event from [bpm]. Preserving the real map is
     * what lets a song with a ritardando survive a save/reload instead of being
     * flattened to one rate and drifting.
     */
    val tempoMap: List<TempoSegment> = emptyList(),
) {
    /** Notes sorted by start time, always maintained. */
    fun sorted(): ReferenceScore = copy(notes = notes.sortedBy { it.startMs })

    /** "3/4" style label for the meter, safe for display. */
    val meterLabel: String get() = meterLabelOf(beatsPerBar, beatUnit)

    /** True when the score changes tempo partway (has more than one region). */
    val hasTempoMap: Boolean get() = tempoMap.size > 1

    val durationMs: Double get() = notes.maxOfOrNull { it.startMs + it.durationMs } ?: 0.0
}

/** Formats a meter as "beats/unit" (e.g. "3/4"), clamped so odd data can't break display. */
fun meterLabelOf(beatsPerBar: Int, beatUnit: Int): String =
    "${beatsPerBar.coerceIn(1, 32)}/${beatUnit.coerceIn(1, 32)}"

/** Meters the editor offers as one-tap choices; anything else is picked with the steppers. */
val COMMON_METERS: List<Pair<Int, Int>> = listOf(
    4 to 4, 3 to 4, 2 to 4, 6 to 8, 5 to 4, 7 to 8, 9 to 8, 12 to 8, 2 to 2, 3 to 8,
)

/** What the microphone heard when a single note was struck. */
data class PlayedNote(
    val atMs: Long,
    val midi: Int,
    val cents: Double,
)

/** Result of comparing a played note against the expected one. */
enum class Verdict { CORRECT, WRONG_NOTE, WRONG_OCTAVE, EXTRA, MISSED }

/** A single live judgement, emitted by the practice engine. */
data class FeedbackEvent(
    val timeMs: Long,
    val played: PlayedNote?,
    val expected: NoteEvent?,
    val verdict: Verdict,
    val message: String,
)

/** Stats accumulated over a practice session. */
data class SessionReport(
    val totalStrikes: Int,
    val correct: Int,
    val wrongNote: Int,
    val wrongOctave: Int,
    val extra: Int,
    val missed: Int,
    /** Longest unbroken run of correct notes this session — the number a
     *  learner watches grow. Defaults to 0 for older callers. */
    val bestRun: Int = 0,
) {
    val judged: Int get() = correct + wrongNote + wrongOctave + missed
    val accuracyPct: Int
        get() = if (judged == 0) 0 else (correct * 100 / judged)
}