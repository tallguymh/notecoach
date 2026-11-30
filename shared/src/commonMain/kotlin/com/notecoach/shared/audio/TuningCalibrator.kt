package com.notecoach.shared.audio

import com.notecoach.shared.nowEpochMs
import kotlin.math.abs

/**
 * Guided capture: feeds in live [PitchFrame]s while the student strikes one
 * highlighted key at a time, and builds a [TuningProfile] from what was heard.
 *
 * A frame qualifies for the current target when it sits within
 * [toleranceCents] of the target key (octave errors are folded back first,
 * so a detector octave slip still calibrates correctly). Qualifying samples
 * accumulate; any off-key or silent frame resets the run, so only a clean,
 * sustained strike is captured. The median of the run defeats single-frame
 * wobble.
 */
class TuningCalibrator(
    val targets: List<Int>,
    private val toleranceCents: Double = 45.0,
    private val samplesPerKey: Int = 8,
) {
    private val captured = LinkedHashMap<Int, TuningProfile.Anchor>()
    private val skipped = LinkedHashSet<Int>()
    private val run = ArrayList<Double>(samplesPerKey + 4)
    private var lastLiveCents: Double? = null

    val capturedCount: Int get() = captured.size
    val done: Boolean get() = currentTarget == null
    val currentTarget: Int?
        get() = targets.firstOrNull { it !in captured && it !in skipped }

    /** Deviation (cents vs the target key) of the most recent qualifying frame. */
    val liveCents: Double? get() = lastLiveCents

    /** The last key that finished capturing, for UI confirmation; null otherwise. */
    fun progress(): Progress = Progress(
        target = currentTarget,
        capturedCount = captured.size,
        total = targets.size,
        liveCents = lastLiveCents,
        justCaptured = captured.keys.lastOrNull(),
    )

    fun onFrame(f: PitchFrame) {
        val t = currentTarget
        if (t == null) {
            lastLiveCents = null
            return
        }
        val m = f.midi
        if (m == null || f.rms < 0.015) {
            run.clear()
            lastLiveCents = null
            return
        }
        var d = m - t
        if (d > 7.0) d -= 12.0
        if (d < -7.0) d += 12.0
        val cents = d * 100.0
        if (abs(cents) > toleranceCents) {
            // A different key (or noise): restart the run for this target.
            run.clear()
            lastLiveCents = null
            return
        }
        lastLiveCents = cents
        run.add(cents)
        if (run.size >= samplesPerKey) {
            captured[t] = TuningProfile.Anchor(centsDev = median(run), clarity = f.clarity)
            run.clear()
            lastLiveCents = null
        }
    }

    fun skipTarget() {
        currentTarget?.let { skipped.add(it) }
        run.clear()
        lastLiveCents = null
    }

    /** Drop the most recent capture so that key can be played again. */
    fun recaptureLast() {
        val last = captured.keys.lastOrNull() ?: return
        captured.remove(last)
        run.clear()
        lastLiveCents = null
    }

    fun profile(name: String = "Piano baseline", nowMs: Long = nowEpochMs()): TuningProfile? =
        if (captured.isEmpty()) null else TuningProfile(name, nowMs, captured.toMap())

    private fun median(xs: List<Double>): Double {
        val s = xs.sorted()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }

    data class Progress(
        val target: Int?,
        val capturedCount: Int,
        val total: Int,
        val liveCents: Double?,
        val justCaptured: Int?,
    )
}
