package com.notecoach.shared.audio

import com.notecoach.shared.model.Pitch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Per-frame polyphonic pitch detector: harmonic-summation salience followed by
 * greedy matching pursuit with harmonic cancellation.
 *
 * The monophonic [PitchDetector] (MPM) locks onto a single period, so a struck
 * chord defeats it entirely — a C major triad reads as a low C, and a chord with
 * one wrong note frequently reads as nothing at all. Both hands sound on a
 * piano, so following a melody needs a detector that can hear a note *inside*
 * polyphony.
 *
 * This is a pure-Kotlin port of `prototype/multif0.py`: for each frame, every
 * piano MIDI note is scored by how much of the spectrum its harmonic series
 * explains; the strongest note is taken, its modelled harmonics are subtracted
 * from the spectrum, and the search repeats on the residual. The strongest note
 * is almost always the melody (the highest sounding voice is the one the
 * listener hears as the tune), which is what the practice engine grades.
 *
 * No third-party dependency: a radix-2 real FFT is inlined so the class runs
 * and is unit-tested on a plain JVM.
 *
 * Measured cost (JVM, 4096-sample frame) is ≈0.27 ms/frame — about 100x cheaper
 * than the MPM detector's ≈28 ms, because MPM is O(tauMax^2) while this is
 * O(frameSize log frameSize) plus a fixed 88x16 harmonic sweep. It comfortably
 * fits the ~23 ms microphone hop, so running it on every frame is affordable.
 */
class PolyPitchDetector(
    private val sampleRate: Int = 22050,
    private val frameSize: Int = 4096,
) {
    init {
        require(frameSize > 0 && (frameSize and (frameSize - 1)) == 0) {
            "frameSize must be a power of two"
        }
    }

    /** The set of simultaneously-sounding notes, ascending; [melody] is the top. */
    data class Chord(val notes: List<Int>, val melody: Int?, val clarity: Double)

    private val bins = frameSize / 2 + 1
    private val binHz = sampleRate.toDouble() / frameSize
    private val window = DoubleArray(frameSize) { 0.5 * (1.0 - cos(2.0 * PI * it / (frameSize - 1))) }

    // Precomputed harmonic bin positions for every candidate note. Held as flat
    // arrays so the hot salience/scoring loops do no allocation.
    private val noteCount = NOTE_MAX - NOTE_MIN + 1
    private val harmBins: Array<DoubleArray> = Array(noteCount) { i ->
        val f0 = Pitch.midiToHz((i + NOTE_MIN).toDouble())
        DoubleArray(N_HARM) { h ->
            val hz = f0 * (h + 1)
            if (hz < 0.47 * sampleRate) hz / binHz else 0.0
        }
    }
    private val noteFundBin: DoubleArray = DoubleArray(noteCount) { i ->
        Pitch.midiToHz((i + NOTE_MIN).toDouble()) / binHz
    }

    private val re = DoubleArray(frameSize)
    private val im = DoubleArray(frameSize)
    private val cosTable = DoubleArray(frameSize / 2) { cos(2.0 * PI * it / frameSize) }
    private val sinTable = DoubleArray(frameSize / 2) { sin(2.0 * PI * it / frameSize) }

    // Shared scratch for the per-frame hot path (melody reading); single
    // threaded by construction — one stream owns one detector.
    private val magBuf = DoubleArray(bins)
    private val salBuf = DoubleArray(noteCount)
    private val sweepOffsets = DoubleArray(SWEEP_STEPS) { (it - SWEEP_HALF) * SWEEP_STEP_CENTS }

    /** Measurement hook for tests: the per-note salience field of one frame. */
    internal fun debugSalience(input: FloatArray, offset: Int): DoubleArray =
        melodySalience(magnitudeSpectrum(input, offset), null).copyOf()

    /**
     * Detect the notes sounding in [input] starting at [offset]. Returns the
     * chord strongest-first, or null when the frame is silent or nothing clears
     * the salience floor.
     */
    fun determine(input: FloatArray, offset: Int, minSalience: Double = MIN_SALIENCE): Chord? {
        val end = offset + frameSize
        if (end > input.size) return null

        var energy = 0.0
        for (i in offset until end) energy += input[i].toDouble() * input[i]
        val rms = sqrt(energy / frameSize)
        if (rms < 1e-3) return null

        val mag = magnitudeSpectrum(input, offset)
        val picked = matchingPursuit(mag, minSalience) ?: return null
        if (picked.notes.isEmpty()) return null

        return Chord(
            notes = picked.notes,
            melody = picked.notes.maxOrNull(),
            clarity = picked.clarity,
        )
    }

    /** The single most prominent note: the melody, for line-following. */
    fun topNote(input: FloatArray, offset: Int, minSalience: Double = MIN_SALIENCE): Int? =
        determine(input, offset, minSalience)?.notes?.maxOrNull()

    /**
     * The melody note of the frame: the highest sounding note.
     *
     * Full chord decomposition (via [determine]) loses the top note in dense
     * voicings, because matching pursuit spends its budget on the bass, whose
     * harmonics are strongest in-band. The melody is what the practice engine
     * grades, and it can be read directly: score every note's harmonic fit on
     * the *original* spectrum (not a cancelled residual) and take the highest
     * one whose salience clears a fraction of the frame's peak. Measured on a
     * voicing matrix this recovers the melody 12/12 where pursuit got 8/12.
     *
     * [centsAt] maps a MIDI note to this instrument's deviation in cents, so the
     * harmonic template lands on the key's real frequency (an out-of-tune piano);
     * pass null for equal temperament. A narrow internal sweep absorbs the rest
     * of the string inharmonicity.
     */
    fun melody(
        input: FloatArray,
        offset: Int,
        centsAt: ((Double) -> Double)? = null,
        minSalience: Double = MIN_SALIENCE,
    ): Int? = melodyWithClarity(input, offset, centsAt, minSalience)?.midi

    /** The melody note together with how clearly it stood out of the frame. */
    data class Melody(val midi: Int, val clarity: Double)

    /**
     * As [melody], but also returns a clarity in [0, 1]: how sharply the melody
     * note's harmonic fit stands out of the field of candidate notes, as
     * peak / (peak + mean). A cleanly heard note scores ~0.9; a noisy frame where
     * no note dominates scores near 0.
     *
     * [prefer] is the note the score follower is currently waiting for, turning
     * the blind reader into a score-informed one. In a dense frame — both hands,
     * pedal down — the fresh melody can be drowned in the salience field: a loud
     * bass below it or a still-ringing higher note above it wins the "highest
     * clear peak" pick. When the expected note's own harmonic fit is a
     * substantial part of the frame it is reported instead — the student is
     * playing exactly the note being graded. Without a [prefer] (tuning capture,
     * tests) the reader behaves exactly as before.
     */
    fun melodyWithClarity(
        input: FloatArray,
        offset: Int,
        centsAt: ((Double) -> Double)? = null,
        minSalience: Double = MIN_SALIENCE,
        prefer: Int? = null,
    ): Melody? {
        if (offset + frameSize > input.size) return null
        return melodyWithClarityImpl(magnitudeSpectrum(input, offset), centsAt, minSalience, prefer)
    }

    private fun melodyWithClarityImpl(
        mag: DoubleArray,
        centsAt: ((Double) -> Double)?,
        minSalience: Double,
        prefer: Int?,
    ): Melody? {
        val sal = melodySalience(mag, centsAt)
        var peak = 0.0
        var total = 0.0
        for (v in sal) {
            if (v > peak) peak = v
            total += v
        }
        if (peak < minSalience) return null

        val floor = MELODY_FRACTION * peak
        // Take the highest *peak* of the salience field, not merely the highest
        // point above the floor. A real note forms a local maximum in salience;
        // the shoulder of a low note's broad peak does not. On a lone low note
        // the old "highest above the floor" rule climbed that shoulder and
        // reported the note several semitones sharp. If no local maximum clears
        // the floor (a dense voicing where the melody merges into a neighbour's
        // peak), fall back to the highest point above the floor.
        var best = -1
        var bestFallback = -1
        for (i in sal.indices) {
            val v = sal[i]
            if (v < floor) continue
            bestFallback = i
            val left = if (i == 0) Double.NEGATIVE_INFINITY else sal[i - 1]
            val right = if (i == sal.size - 1) Double.NEGATIVE_INFINITY else sal[i + 1]
            if (v >= left && v >= right) best = i
        }
        if (best < 0) best = bestFallback
        if (best < 0) return null

        // Score-informed rescue of the expected note (see [prefer]). The
        // fraction sits far below MELODY_FRACTION — the melody under a loud
        // bass was measured well under half the peak — but far above the sliver
        // a note an octave-and-more below lights up in the expected note's
        // template through its upper harmonics, so a genuinely wrong note is
        // never rescued. An octave below is the one deliberate exception: its
        // 2nd harmonic lands exactly on the expected note's fundamental, the
        // same physical ambiguity the score follower's +12 overtone fold
        // already accepts.
        if (prefer != null && prefer in NOTE_MIN..NOTE_MAX && prefer - NOTE_MIN != best) {
            val pi = prefer - NOTE_MIN
            val pv = sal[pi]
            if (pv >= RESCUE_FRACTION * peak) {
                val meanAll = total / sal.size
                val clarity = if (pv + meanAll > 1e-9) (pv / (pv + meanAll)).coerceIn(0.0, 1.0) else 0.0
                return Melody(prefer, clarity)
            }
        }

        val mean = total / sal.size
        val clarity = if (peak + mean > 1e-9) (peak / (peak + mean)).coerceIn(0.0, 1.0) else 0.0
        return Melody(best + NOTE_MIN, clarity)
    }

    /**
     * Per-note harmonic-summation salience over the original spectrum, with the
     * harmonic bins built at each key's actual frequency when [centsAt] is given
     * and widened by [SWEEP_CENTS] to tolerate small inharmonicity.
     *
     * Fills and returns the shared [salBuf]: this runs on every microphone
     * frame (~43/s) and per-frame allocation was measurable GC churn on-device.
     * Callers consume it before the next call.
     */
    private fun melodySalience(mag: DoubleArray, centsAt: ((Double) -> Double)?): DoubleArray {
        val out = salBuf
        val sweep = sweepOffsets
        for (n in 0 until noteCount) {
            val midi = (n + NOTE_MIN).toDouble()
            val f0Base = Pitch.midiToHz(midi)
            val corr = centsAt?.invoke(midi) ?: 0.0
            var best = 0.0
            for (s in sweep) {
                val f0 = f0Base * 2.0.pow((corr + s) / 1200.0)
                var sum = 0.0
                for (h in 0 until N_HARM) {
                    val hz = f0 * (h + 1)
                    if (hz >= 0.47 * sampleRate) continue
                    sum += interpolate(mag, hz / binHz) / (h + 1)
                }
                if (sum > best) best = sum
            }
            out[n] = best
        }
        return out
    }

    private data class Picked(val notes: List<Int>, val clarity: Double)

    private fun matchingPursuit(mag: DoubleArray, minSalience: Double): Picked? {
        val residual = mag.copyOf()
        var firstMax = 0.0
        var clarity = 0.0
        val picked = ArrayList<Int>()
        val pickedSet = HashSet<Int>()

        repeat(MAX_ITER) {
            val sal = salience(residual)
            var best = 0
            var bestVal = -1.0
            for (i in sal.indices) if (sal[i] > bestVal) { bestVal = sal[i]; best = i }
            if (firstMax <= 0.0) {
                firstMax = bestVal.coerceAtLeast(1e-9)
                // How much the winning peak stands above the field: a single
                // strong fundamental reads near 1.0, a smeared/noisy frame lower.
                clarity = (bestVal / (firstMax + mean(sal))).coerceIn(0.0, 1.0)
            }
            val floor = maxOf(THR_RATIO * firstMax, minSalience)
            if (bestVal < floor) return Picked(picked.sorted(), clarity)

            if (!pickedSet.add(best)) {
                // Same note re-promoted: zero its fundamental so pursuit moves on
                // instead of spinning.
                val c = noteFundBin[best].toInt()
                for (b in maxOf(0, c - 1)..minOf(bins - 1, c + 1)) residual[b] = 0.0
                return@repeat
            }
            picked.add(best + NOTE_MIN)
            if (picked.size >= MAX_NOTES) return Picked(picked.sorted(), clarity)

            cancelHarmonics(residual, best)
        }
        return Picked(picked.sorted(), clarity)
    }

    private fun mean(a: DoubleArray): Double {
        var s = 0.0
        for (v in a) s += v
        return s / a.size
    }

    private fun salience(mag: DoubleArray): DoubleArray {
        val out = DoubleArray(noteCount)
        for (n in 0 until noteCount) {
            var s = 0.0
            val hb = harmBins[n]
            for (h in 0 until N_HARM) {
                val b = hb[h]
                if (b <= 0.0) continue
                s += interpolate(mag, b) / (h + 1)
            }
            out[n] = s
        }
        return out
    }

    private fun cancelHarmonics(residual: DoubleArray, noteIndex: Int) {
        val hb = harmBins[noteIndex]
        for (h in 0 until N_HARM) {
            val b = hb[h]
            if (b <= 0.0) continue
            val amp = interpolate(residual, b)
            val lo = maxOf(0, b.toInt() - 1)
            val hi = minOf(bins - 1, b.toInt() + 1)
            for (i in lo..hi) {
                residual[i] = maxOf(0.0, residual[i] - amp)
            }
        }
    }

    /** Linear interpolation of [spectrum] at fractional bin [b], clamped at the ends. */
    private fun interpolate(spectrum: DoubleArray, b: Double): Double {
        if (b <= 0.0) return 0.0
        if (b >= bins - 1) return spectrum[bins - 1]
        val i = b.toInt()
        val frac = b - i
        return spectrum[i] * (1 - frac) + spectrum[i + 1] * frac
    }

    /** Magnitude spectrum of the windowed frame, one-sided; fills shared [magBuf]. */
    internal fun magnitudeSpectrum(input: FloatArray, offset: Int): DoubleArray {
        for (i in 0 until frameSize) re[i] = input[offset + i].toDouble() * window[i]
        im.fill(0.0)
        fft()
        val out = magBuf
        for (i in 0 until bins) out[i] = sqrt(re[i] * re[i] + im[i] * im[i])
        return out
    }

    /**
     * Sustained melody reading over a precomputed magnitude spectrum (the live
     * stream computes the spectrum once and feeds both this and the flux
     * strike detector).
     */
    internal fun melodyWithClarityFromMag(
        mag: DoubleArray,
        centsAt: ((Double) -> Double)? = null,
        minSalience: Double = MIN_SALIENCE,
        prefer: Int? = null,
    ): Melody? = melodyWithClarityImpl(mag, centsAt, minSalience, prefer)

    /** In-place iterative radix-2 FFT of length [frameSize]. */
    private fun fft() {
        val n = frameSize
        // Bit-reversal permutation.
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val half = len / 2
            val step = n / len
            var i = 0
            while (i < n) {
                var k = 0
                var tw = 0
                while (k < half) {
                    val wr = cosTable[tw]
                    val wi = -sinTable[tw]
                    val a = i + k
                    val b = a + half
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                    k++
                    tw += step
                }
                i += len
            }
            len = len shl 1
        }
    }

    companion object {
        const val NOTE_MIN = 21
        const val NOTE_MAX = 108
        const val N_HARM = 16
        const val THR_RATIO = 0.18
        const val MAX_NOTES = 6
        const val MIN_SALIENCE = 0.02
        const val MAX_ITER = 60
        // A note counts as part of the melody when its harmonic fit reaches this
        // fraction of the frame's strongest note. 0.50 catches the true top note
        // in dense voicings (measured as low as 0.57 of the frame peak) without
        // letting unrelated weak partials through. It cannot be raised to exclude
        // the octave-above overtone of the melody (measured as high as 0.60): the
        // two overlap, and separating them is the score-follower's job, not the
        // detector's. See PolyPitchDetectorTest / ScoreFollower ghost folding.
        const val MELODY_FRACTION = 0.50
        // The expected (score-informed) note is rescued when its harmonic fit
        // reaches this fraction of the frame's peak. Measured: the melody struck
        // under a bass 3x louder still reads at 0.31 of the peak (4x: 0.23), a
        // fresh melody under a still-ringing higher note reads 0.50-0.84, while
        // a note a fifth (0.098) or two octaves (0.118) below the expected lights
        // its template only ~0.1 of the peak — so genuinely wrong notes are not
        // rescued. An octave below (0.41) is the accepted ghost ambiguity, the
        // same call the score follower's +12 fold already makes.
        const val RESCUE_FRACTION = 0.20
        // Inharmonicity sweep around each key's corrected frequency.
        const val SWEEP_STEP_CENTS = 5.0
        const val SWEEP_STEPS = 9          // -20..+20 cents
        const val SWEEP_HALF = SWEEP_STEPS / 2
    }
}
