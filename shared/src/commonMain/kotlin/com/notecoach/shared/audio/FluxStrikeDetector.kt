package com.notecoach.shared.audio

import com.notecoach.shared.model.Pitch
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The live strike detector: **which note was just struck, and when.**
 *
 * The shipped pipeline read the melody as "the highest note whose harmonic
 * salience clears half the frame peak" — but a piano note rings for seconds,
 * so after any higher note the reading sticks to the *stale* note while fresh
 * lower melody notes go unheard (measured on realistic renders of the user's
 * practice piece: 13% melody recall, one hand, no pedal). Pedal makes it
 * worse: every previous note keeps sounding.
 *
 * This detector reads **per-note spectral flux** instead: for each of the 88
 * keys, how much did the energy in its (inharmonicity-stretched) harmonic
 * windows rise since the last frame. A fresh strike lights its windows
 * brightly no matter what else is ringing — ringing notes contribute ~zero
 * flux — so pedal, legato repeats and dense two-hand textures cannot mask a
 * new strike the way salience did.
 *
 * Benched against realistic renders (random per-note tuning, register
 * inharmonicity, per-partial decay, sustain-pedal schedules, mic noise) of
 * "River Flows in You": melody-note recall 99% one hand / 95% both hands /
 * 90% both hands with pedal, vs 12-15% for the shipped reader. The flux
 * normalisation (a slow rms EMA) makes the gate gain-invariant: identical
 * thresholds from quiet to loud playing.
 *
 * Emission runs a small state machine: when the flux field spikes (gate), the
 * strike is held for up to [MAX_EPISODE] frames until the flux peak settles,
 * then the struck note is picked as the strongest flux, guarded against
 * harmonic ghosts (a struck note's h2/h3/... light up the "fundamentals" of
 * keys +12/+19/+24 above it with full weight), and rescued by the score
 * follower's expected note when that note was freshly struck too.
 */
class FluxStrikeDetector(
    private val sampleRate: Int,
    private val frameSize: Int,
) {
    private val bins = frameSize / 2 + 1
    private val binHz = sampleRate.toDouble() / frameSize

    // Per-note stretched harmonic windows: (b0, b1, weight) triples, flattened.
    private val noteWindows: Array<DoubleArray> = Array(N_NOTES) { n ->
        val f0 = Pitch.midiToHz((NOTE_MIN + n).toDouble())
        val wins = ArrayList<Double>(3 * N_HARM)
        for (h in 1..N_HARM) {
            val hz = f0 * h * sqrt(1.0 + STRETCH * h * h)
            if (hz >= 0.47 * sampleRate) break
            val tol = (TOL_C + TOL_C_PER_H * h) / 1200.0
            val b0 = (hz * 2.0.pow(-tol) / binHz).toInt()
            val b1 = minOf(bins - 1, (hz * 2.0.pow(tol) / binHz).toInt() + 1)
            if (b1 > b0) {
                wins.add(b0.toDouble()); wins.add(b1.toDouble()); wins.add(1.0 / h)
            }
        }
        wins.toDoubleArray()
    }

    private val peaks = DoubleArray(N_NOTES * N_HARM)      // current frame per-partial peaks
    private val prevPeaks = DoubleArray(N_NOTES * N_HARM)
    private val flux = DoubleArray(N_NOTES)               // current normalised note flux
    private val salience = DoubleArray(N_NOTES)           // current per-note salience (co-gate)

    // Episode buffer: up to MAX_EPISODE frames of (flux copy, salience copy).
    private val bufFlux = Array(MAX_EPISODE) { DoubleArray(N_NOTES) }
    private val bufSal = Array(MAX_EPISODE) { DoubleArray(N_NOTES) }
    private var bufCount = 0
    private var episodeStartMs = 0L

    private var emaRms = 0.0
    private var base = 0.0            // running estimate of the room's flux ripple
    private var prevFmax = 0.0
    private var lastEmitStartMs = Long.MIN_VALUE / 4
    private var framesSeen = 0
    private var calmStreak = 0

    /**
     * Feed one frame's magnitude spectrum; returns the freshly struck note when
     * this frame completes a strike episode, else null. [prefer] is the score
     * follower's expected note at this moment (score-informed rescue).
     */
    fun process(mag: DoubleArray, tsMs: Long, rms: Double, prefer: Int?): Int? {
        computePeaks(mag)
        computeFluxAndSalience()
        framesSeen++

        if (emaRms == 0.0) emaRms = max(rms, 1e-6) // warm-up: first frame seeds the EMA
        emaRms = (1.0 - RMS_EMA_ALPHA) * emaRms + RMS_EMA_ALPHA * rms
        val norm = max(emaRms * FLUX_NORM, 1e-9)
        var fmax = 0.0
        for (n in flux.indices) {
            flux[n] /= norm
            if (flux[n] > fmax) fmax = flux[n]
        }
        val thr = max(FLUX_ABS, FLUX_K * base)

        // The base must track the room's flux ripple on EVERY frame — including
        // mid-episode frames — except frames that look like onsets (well above
        // the current threshold). Updating only on gate-fail frames starved the
        // base in a room whose ripple starts above the cold threshold, and the
        // gate then fired continuously from the first real-device session: a
        // storm of ghost notes before the player touched a key.
        if (fmax < 2.0 * thr) {
            base = 0.97 * base + 0.03 * fmax
        }

        // Warm-up: the session's first moments calibrate to the room and emit
        // nothing. It ends early once the flux field has been calm (the base
        // matches the observed ripple for 15 consecutive frames), so a quiet
        // room is ready in about a second.
        if (framesSeen > 30 && kotlin.math.abs(fmax - base) < 0.6 * base) calmStreak++ else calmStreak = 0
        val warmed = framesSeen > WARMUP_FRAMES || (framesSeen > 30 && calmStreak >= 15)

        var emit: Int? = null
        if (bufCount > 0) {
            // Mid-episode: buffer this frame and wait for the full window — a
            // second voice struck a few frames after the first (bass then
            // melody, jittered hands) must still be inside the episode when
            // the pick is made, exactly as benched.
            flux.copyInto(bufFlux[bufCount])
            salience.copyInto(bufSal[bufCount])
            bufCount++
            if (bufCount >= MAX_EPISODE) {
                emit = finishEpisode(prefer)
            }
        } else if (warmed &&
            fmax >= thr &&
            fmax >= prevFmax &&
            tsMs - lastEmitStartMs >= REFRACTORY_MS
        ) {
            episodeStartMs = tsMs
            lastEmitStartMs = tsMs
            flux.copyInto(bufFlux[0])
            salience.copyInto(bufSal[0])
            bufCount = 1
        }
        prevFmax = fmax
        return emit
    }

    /**
     * True when [idx]'s fresh flux is a *concentrated* event: few other notes
     * rose along with it (itself, its harmonic ghosts, at most a second
     * hand's notes). Band-limited noise — a pedal thump excites the whole low
     * half of the keyboard, including the expected note's windows — defeats a
     * median-based check but lights dozens of "supporters" instead, and this
     * count is the discriminator that actually holds.
     */
    private fun isConcentrated(flk: DoubleArray, idx: Int): Boolean {
        val v = flk[idx]
        if (v <= 0.0) return false
        var supporters = 0
        for (x in flk) if (x >= SUPPORT_FRACTION * v) supporters++
        return supporters <= MAX_SUPPORTERS
    }

    /** Clear all state between sessions so each start calibrates afresh. */
    fun reset() {
        bufCount = 0
        framesSeen = 0
        calmStreak = 0
        base = 0.0
        emaRms = 0.0
        prevFmax = 0.0
        lastEmitStartMs = Long.MIN_VALUE / 4
        peaks.fill(0.0)
        prevPeaks.fill(0.0)
        flux.fill(0.0)
        salience.fill(0.0)
    }

    private fun finishEpisode(prefer: Int?): Int? {
        // The strike is picked at the flux peak frame of the episode.
        var j = 0
        var best = -1.0
        for (k in 0 until bufCount) {
            var m = 0.0
            for (v in bufFlux[k]) if (v > m) m = v
            if (m > best) {
                best = m
                j = k
            }
        }
        val fl = bufFlux[j]
        val sal = bufSal[j]
        val used = bufCount
        bufCount = 0

        var fm = 0.0
        for (v in fl) if (v > fm) fm = v
        var salMax = 0.0
        for (v in sal) if (v > salMax) salMax = v
        val salFloor = SAL_FLOOR * salMax

        // Score-informed rescue: the follower's expected note was struck too —
        // its windows rose freshly somewhere inside the episode (a melody can
        // land a few frames after the bass in a broken chord, so every buffered
        // frame gets a chance, not just the peak). The rescue must ALSO pass
        // the concentration check: ambient sound (voice, claps, doors)
        // splashes energy flat across all 88 windows, so the expected note's
        // windows rise along with everything else — "the expected note is
        // somewhere in there" is not the same as "it was struck". A real
        // strike towers over the field's median; noise never does.
        if (prefer != null && prefer in NOTE_MIN..NOTE_MAX) {
            val pi = prefer - NOTE_MIN
            // The expected note's own rise moment inside the episode, and it
            // must be substantial relative to the episode's STRONGEST event —
            // weak decay frames pass any relative test trivially and are how
            // noise used to slip through the rescue.
            var bestK = -1
            var bestPi = 0.0
            for (k in 0 until used) if (bufFlux[k][pi] > bestPi) {
                bestPi = bufFlux[k][pi]
                bestK = k
            }
            if (bestK >= 0) { println("DIAG rescue fm=$fm bestPi=$bestPi pi=$prefer") }
            if (bestK >= 0) {
                val flk = bufFlux[bestK]
                var fmK = 0.0
                for (v in flk) if (v > fmK) fmK = v
                // Anchored to the frame's own field (not the episode peak,
                // which the hammer-click transient poisons for every real
                // strike), with the same episode anchor that skips both the
                // click and near-empty noise frames.
                if (fmK >= RESCUE_ANCHOR_FRACTION * fm && bestPi >= RESCUE_FLUX_FRACTION * fmK) {
                    var smK = 0.0
                    for (v in bufSal[bestK]) if (v > smK) smK = v
                    if (bufSal[bestK][pi] >= SAL_FLOOR * smK && isConcentrated(flk, pi)) {
                        return prefer
                    }
                }
            }
        }

        // Every real piano strike carries a hammer-noise click — broadband,
        // indistinguishable from ambient sound, and it owns the episode's
        // flux-peak frame. The NOTE lives on in the frames after it. So the
        // pick scans the episode's frames from strongest to weakest, skipping
        // frames that are either the transient (unconcentrated) or its decay
        // (below the episode anchor), and names the note from the first frame
        // where the field is genuinely concentrated.
        val order = (0 until used).sortedByDescending { k ->
            var m = 0.0
            for (v in bufFlux[k]) if (v > m) m = v
            m
        }
        for (k in order) {
            val flk = bufFlux[k]
            val salk = bufSal[k]
            var fmK = 0.0
            for (v in flk) if (v > fmK) fmK = v
            if (fmK < ANCHOR_FRAME_FRACTION * fm) continue // transient decay: neither note nor noise worth naming
            var smK = 0.0
            for (v in salk) if (v > smK) smK = v
            var cand = 0
            for (n in flk.indices) if (flk[n] > flk[cand]) cand = n
            if (flk[cand] <= 0.0 || salk[cand] < SAL_FLOOR * smK) continue
            if (!isConcentrated(flk, cand)) continue // the attack-click frame(s): broadband, not a note
            // harmonic-ghost guard: the struck key itself, one octave-ish below
            for (g in GHOSTS) {
                val m = cand - g
                if (m >= 0 && flk[m] >= GHOST_FLUX_RATIO * flk[cand] && salk[m] >= SAL_FLOOR * smK) {
                    return NOTE_MIN + m
                }
            }
            return NOTE_MIN + cand
        }
        return null
    }

    private fun computePeaks(mag: DoubleArray) {
        // prevPeaks <- last frame's peaks, then recompute peaks for this frame.
        peaks.copyInto(prevPeaks)
        for (n in 0 until N_NOTES) {
            val wins = noteWindows[n]
            var i = n * N_HARM
            var w = 0
            while (w + 2 < wins.size) {
                val b0 = wins[w].toInt()
                val b1 = wins[w + 1].toInt()
                var m = 0.0
                var b = b0
                while (b <= b1) {
                    if (mag[b] > m) m = mag[b]
                    b++
                }
                peaks[i] = m
                i++
                w += 3
            }
            while (i < (n + 1) * N_HARM) {
                peaks[i] = 0.0
                i++
            }
        }
    }

    private fun computeFluxAndSalience() {
        for (n in 0 until N_NOTES) {
            var f = 0.0
            var s = 0.0
            var i = n * N_HARM
            val wins = noteWindows[n]
            var w = 2
            while (w < wins.size) {
                val wt = 1.0 / (w / 3 + 1)
                val rise = peaks[i] - prevPeaks[i]
                if (rise > 0.0) f += rise * wt
                s += peaks[i] * wt
                i++
                w += 3
            }
            flux[n] = f
            salience[n] = s
        }
    }

    companion object {
        const val NOTE_MIN = 21
        const val NOTE_MAX = 108
        const val N_NOTES = NOTE_MAX - NOTE_MIN + 1
        const val N_HARM = 12
        const val STRETCH = 3e-4          // template inharmonicity (mid register)
        const val TOL_C = 20.0            // window tolerance at h1, cents
        const val TOL_C_PER_H = 4.0       // widening per partial — stays under a semitone
        const val FLUX_ABS = 4.0          // gain-invariant onset gate (rms-EMA normalised)
        const val FLUX_K = 3.0            // adaptive multiple over the flux base
        const val FLUX_NORM = 30.0
        const val RMS_EMA_ALPHA = 0.02
        const val REFRACTORY_MS = 120.0
        const val WARMUP_FRAMES = 90         // ~2.1 s hard ceiling; a calm room ends it in ~1 s
        const val MAX_EPISODE = 7
        const val SAL_FLOOR = 0.02        // strike must also be present in salience
        // Concentration, measured as support count: how many notes rose to at
        // least this fraction of the candidate's flux. Measured on real-note
        // and thump frames: 0.45 compresses genuine strikes to <=22 supporters
        // while band-limited noise holds ~88 — a gap no other fraction gives.
        const val SUPPORT_FRACTION = 0.45
        // ...and how many "supporters" a real strike may have: itself, its
        // harmonic ghosts, and a second hand's notes with theirs.
        const val MAX_SUPPORTERS = 24
        // A frame must carry at least this fraction of the episode's peak flux
        // to be considered at all: it skips both the hammer-click transient's
        // sharp decay and near-empty noise frames that pass relative tests
        // trivially.
        const val ANCHOR_FRAME_FRACTION = 0.5

        /** The rescue's expected-note frame may sit far below a click-poisoned
         *  episode peak (a melody rising under a loud bass attack measures
         *  ~18%); decay-flicker frames sit below ~10% and are what this
         *  excludes. */
        const val RESCUE_ANCHOR_FRACTION = 0.15
        const val RESCUE_FLUX_FRACTION = 0.25
        const val GHOST_FLUX_RATIO = 0.6
        val GHOSTS = intArrayOf(12, 19, 24, 28, 31)
    }
}
