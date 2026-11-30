package com.notecoach.shared.score

import kotlin.math.abs

/** A timed set of pitches (a chord). `timeSec` is onset in seconds. */
data class ScEvent(val timeSec: Double, val pitches: Set<Int>)

/** One follow-along judgement against a reference chord. */
data class ScVerdict(
    val timeSec: Double,
    val expected: Set<Int>,
    val played: Set<Int>,
    val label: String,
    val detail: String,
) {
    val isOk: Boolean get() = label == "correct"
}

/**
 * Pitch-first chord grader. Port of `prototype/matcher.grade`.
 *
 * Labels: "correct" | "missing" | "extra" | "octave" | "wrong".
 */
fun grade(expected: Collection<Int>, played: Collection<Int>): Pair<String, String> {
    val exp = expected.toSet()
    val act = played.toSet()
    val miss = exp - act
    val extra = act - exp

    fun octaveOf(e: Int, a: Int): Boolean = abs(e - a) == 12

    val octaveOnly =
        miss.isNotEmpty() && extra.isNotEmpty() &&
            miss.all { e -> extra.any { octaveOf(e, it) } } &&
            extra.all { a -> miss.any { octaveOf(it, a) } }

    return when {
        octaveOnly -> "octave" to "right notes, wrong octave"
        miss.isEmpty() && extra.isEmpty() -> "correct" to ""
        miss.isNotEmpty() && extra.isEmpty() -> "missing" to "missing ${miss.sorted()}"
        miss.isEmpty() && extra.isNotEmpty() -> "extra" to "extra ${extra.sorted()}"
        else -> "wrong" to "missing ${miss.sorted()}, extra ${extra.sorted()}"
    }
}

/**
 * Pause-tolerant follow-along match. Port of `prototype/matcher.match_loose`.
 *
 * Walks the reference chords in order; for each, accepts ANY detection inside
 * [t - backSec, t + winSec], grading it against that chord. Long pauses are
 * free, detections that fall >= backSec before a chord count as "unexpected".
 *
 * Server defaults (api-service) must stay in lockstep with these.
 */
fun matchLoose(
    expected: List<ScEvent>,
    detected: List<ScEvent>,
    winSec: Double = 6.0,
    backSec: Double = 0.6,
): List<ScVerdict> {
    val exp = expected.sortedBy { it.timeSec }
    val dets = detected.sortedBy { it.timeSec }
    val results = mutableListOf<ScVerdict>()
    var j = 0
    for (e in exp) {
        while (j < dets.size && dets[j].timeSec < e.timeSec - backSec) {
            results += ScVerdict(dets[j].timeSec, emptySet(), dets[j].pitches, "unexpected", "extra pass")
            j++
        }
        var best = -1
        var bd = Double.MAX_VALUE
        var k = j
        while (k < dets.size && dets[k].timeSec <= e.timeSec + winSec) {
            val d = abs(dets[k].timeSec - e.timeSec)
            if (d < bd) {
                bd = d
                best = k
            }
            k++
        }
        if (best == -1) {
            results += ScVerdict(e.timeSec, e.pitches, emptySet(), "missing", "not heard within window")
        } else {
            val (label, detail) = grade(e.pitches, dets[best].pitches)
            results += ScVerdict(dets[best].timeSec, e.pitches, dets[best].pitches, label, detail)
            j = best + 1
        }
    }
    while (j < dets.size) {
        results += ScVerdict(dets[j].timeSec, emptySet(), dets[j].pitches, "unexpected", "extra pass")
        j++
    }
    return results
}

/** Tally from `matchLoose`: per-label counts, weighted, chord and note accuracy. */
data class ScSummary(
    val chordsCorrect: Int,
    val chordsTotal: Int,
    val chordAccuracy: Double,
    val notesCorrect: Int,
    val notesTotal: Int,
    val notesAccuracy: Double,
    val labels: Map<String, Int>,
)

fun summarize(verdicts: List<ScVerdict>, totalChords: Int): ScSummary {
    val counts = mutableMapOf<String, Int>()
    var notesOk = 0
    var notesTotal = 0
    for (v in verdicts) {
        counts[v.label] = (counts[v.label] ?: 0) + 1
        notesOk += (v.expected intersect v.played).size
        notesTotal += v.expected.size
    }
    val correct = counts["correct"] ?: 0
    return ScSummary(
        chordsCorrect = correct,
        chordsTotal = totalChords,
        chordAccuracy = if (totalChords == 0) 0.0 else correct.toDouble() / totalChords,
        notesCorrect = notesOk,
        notesTotal = notesTotal,
        notesAccuracy = if (notesTotal == 0) 0.0 else notesOk.toDouble() / notesTotal,
        labels = counts,
    )
}