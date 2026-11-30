package com.notecoach.shared.audio

import com.notecoach.shared.model.Pitch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The flux strike detector against a *physically realistic* renderer: stiff
 * strings (register-dependent inharmonicity), per-partial decay rates (a fresh
 * strike is spectrally bright over dull ringing notes), hammer noise and a
 * noise floor — the same failure surface the Python bench measured the old
 * salience reader failing at 13% melody recall.
 *
 * The session warm-up (the detector calibrates to the room for up to ~2 s
 * after start, ~1 s in a quiet room) means played notes must start after the
 * gate opens; `T` below places them safely past it.
 */
class FluxStrikeDetectorTest {

    private val sr = 44100
    private val frame = 4096
    private val hop = 1024
    private val T = 3 * sr            // notes start at 3 s, past the warm-up
    private val dtMs = hop * 1000.0 / sr

    private val poly = PolyPitchDetector(sr, frame)

    /** One note with stretched partials and per-partial decay, like renderer2.py. */
    private fun renderNote(out: DoubleArray, midi: Int, startF: Int, ringS: Double, gain: Double, b: Double = 1.5e-4) {
        val f0 = Pitch.midiToHz(midi.toDouble())
        val tau0 = 2.5
        for (h in 1 until 40) {
            val fh = f0 * h * sqrt(1.0 + b * h * h)
            if (fh >= 0.47 * sr) break
            val n = kotlin.math.min((ringS * sr).toInt(), out.size - startF - 1)
            if (n <= 32) return
            val tauH = tau0 / (1.0 + 0.8 * (h - 1))
            for (i in 0 until n) {
                val t = i.toDouble() / sr
                val env = min(t / 0.008, 1.0) * exp(-t / tauH)
                out[startF + i] += gain / h.toDouble().pow(1.15) * sin(2.0 * PI * fh * t + h * 1.7) * env
            }
        }
        val click = (0.010 * sr).toInt()
        for (i in 0 until click) out[startF + i] += (Math.random() - 0.5) * 0.08 * gain * exp(-i / (0.003 * sr))
    }

    private fun mix(vararg notes: Triple<Int, Int, Double>, seconds: Double = 7.0): FloatArray {
        val out = DoubleArray((seconds * sr).toInt())
        for ((midi, startF, gain) in notes) renderNote(out, midi, startF, seconds, gain)
        for (i in out.indices) out[i] += (Math.random() - 0.5) * 0.002
        val peak = out.maxOfOrNull { kotlin.math.abs(it) } ?: 1.0
        return FloatArray(out.size) { (out[it] / peak * 0.7).toFloat() }
    }

    /** Run the full per-frame pipeline over the audio, collecting strikes. */
    private fun strikes(audio: FloatArray, prefer: (() -> Int?)? = null): List<Pair<Long, Int>> {
        val det = FluxStrikeDetector(sr, frame)
        return runDetector(det, audio, prefer)
    }

    private fun runDetector(
        det: FluxStrikeDetector,
        audio: FloatArray,
        prefer: (() -> Int?)? = null,
    ): List<Pair<Long, Int>> {
        val out = ArrayList<Pair<Long, Int>>()
        var ts = 0L
        for (start in 0 until audio.size - frame step hop) {
            val window = audio.copyOfRange(start, start + frame)
            var rms = 0.0
            for (s in window) rms += s.toDouble() * s
            rms = sqrt(rms / frame)
            val mag = poly.magnitudeSpectrum(window, 0)
            ts += dtMs.toLong()
            det.process(mag, ts, rms, prefer?.invoke())?.let { out.add(ts to it) }
        }
        return out
    }

    @Test
    fun aSingleStrikeIsEmittedOnceAtItsPitch() {
        val audio = mix(Triple(69, T, 0.8))
        val s = strikes(audio)
        assertEquals("one strike expected, got $s", 1, s.size)
        assertEquals(69, s[0].second)
    }

    @Test
    fun aFreshNoteOverARingingHigherNoteIsHeard() {
        // The old salience reader stuck on the ringing C6 (84) while the fresh
        // E5 (76) played underneath; flux must hear the fresh strike.
        val audio = mix(Triple(84, T, 0.9), Triple(76, T + 40 * hop, 0.8))
        val s = strikes(audio)
        assertTrue("expected a strike, got $s", s.isNotEmpty())
        assertEquals(76, s.last().second)
    }

    @Test
    fun aReStruckNoteEmitsAgain() {
        // Pedal / legato: the same key struck again while still ringing.
        val audio = mix(Triple(69, T, 0.8), Triple(69, T + 60 * hop, 0.8))
        val s = strikes(audio)
        assertTrue("the re-strike must emit again, got $s", s.size >= 2)
        assertEquals(69, s[0].second)
        assertEquals(69, s[s.size - 1].second)
    }

    @Test
    fun aMelodyUnderALoudBassIsRescuedByTheExpectedNote() {
        // Two hands: bass C3 (48) struck 2x louder than melody A5 (81).
        // Blind pick favours the bass; the rescue reports the expected 81.
        val audio = mix(Triple(48, T, 1.6), Triple(81, T + 2 * hop, 0.7))
        val s = strikes(audio) { 81 }
        assertTrue("expected a strike, got $s", s.isNotEmpty())
        assertEquals(81, s.last().second)
    }

    @Test
    fun aMelodyUnderALoudBassBlindlyPicksTheBassNotAJunkNote() {
        // Without the rescue the strongest fresh strike is the bass — a score
        // note the follower ignores as accompaniment; it must at least be a
        // plausible score-ish pitch, never a semitone-off or ghost reading.
        val audio = mix(Triple(48, T, 1.6), Triple(81, T + 2 * hop, 0.7))
        val s = strikes(audio)
        assertTrue(s.isNotEmpty())
        val got = s.last().second
        assertTrue("blind pick should be the bass or the melody, got $got", got == 48 || got == 81)
    }

    @Test
    fun silenceAndSteadyNoiseNeverStrike() {
        val silent = FloatArray(sr * 3)
        assertTrue(strikes(silent).isEmpty())
        val noisy = FloatArray(sr * 3) { (Math.random() - 0.5).toFloat() * 0.01f }
        assertTrue("noise must not strike", strikes(noisy).isEmpty())
    }

    @Test
    fun aHotWobblingRoomProducesNoGhostStormBeforePlaying() {
        // The first real-device session: a room whose mic noise sits above the
        // detector's cold threshold, before any key is touched, produced dozens
        // of ghost notes per second. The base must now track that noise on every
        // frame (onset-like spikes excluded) so the gate self-calibrates above
        // it, and the warm-up holds the gate shut while it converges.
        val seconds = 8.0
        val out = DoubleArray((seconds * sr).toInt())
        for (i in out.indices) {
            val t = i.toDouble() / sr
            val wobble = 1.0 + 0.4 * sin(2.0 * PI * 3.0 * t)   // AGC-like breathing
            out[i] += (Math.random() - 0.5) * 0.12 * wobble
        }
        renderNote(out, 69, (5.5 * sr).toInt(), 2.0, 0.8)
        val peak = out.maxOfOrNull { kotlin.math.abs(it) } ?: 1.0
        val audio = FloatArray(out.size) { (out[it] / peak * 0.7).toFloat() }

        val s = strikes(audio)
        val pre = s.filter { it.first < 5000 }
        assertTrue("ghost storm before playing: $pre", pre.isEmpty())
        val played = s.filter { it.first >= 5000 }
        assertTrue("the real strike after the noise must be heard, got $s", played.isNotEmpty())
        assertEquals(69, played.first().second)
    }

    @Test
    fun resetRestoresTheWarmUpBetweenSessions() {
        // A reused detector must not carry a warmed-in state across sessions:
        // after reset() an immediate loud onset inside the warm-up window
        // stays silent.
        val det = FluxStrikeDetector(sr, frame)
        val audio = mix(Triple(69, T, 0.8))
        assertTrue("warmed detector must hear the note", runDetector(det, audio).isNotEmpty())

        det.reset()
        val immediate = mix(Triple(69, 0, 0.8), seconds = 1.5) // attack at t=0
        assertTrue(
            "post-reset onset inside the warm-up must not emit",
            runDetector(det, immediate).isEmpty(),
        )
    }

    @Test
    fun anOctaveGhostIsFoldedToTheStruckKey() {
        // A struck A4 with an unnaturally strong 2nd harmonic lights the A5
        // (81) ghost bins; the ghost guard must return the struck key.
        val out = DoubleArray(sr * 6)
        renderNote(out, 69, T, 2.5, 0.8)
        val f2 = Pitch.midiToHz(69.0) * 2
        for (i in T until min(out.size, T + sr)) {
            val t = (i - T).toDouble() / sr
            out[i] += 0.9 * sin(2.0 * PI * f2 * t) * min(t / 0.008, 1.0) * exp(-t / 1.8)
        }
        val audio = FloatArray(out.size) { (out[it] * 0.5).toFloat() }
        val s = strikes(audio)
        assertNotNull(s.firstOrNull())
        assertTrue("ghost must fold to 69, got $s", s.all { it.second == 69 })
    }

    @Test
    fun aQuietStrikeAfterALoudOneIsStillHeard() {
        // Gain invariance: loud C4 then a much softer E4 — the rms-EMA
        // normalised gate must catch both.
        val audio = mix(Triple(60, T, 1.0), Triple(64, T + 80 * hop, 0.12))
        val s = strikes(audio)
        assertTrue("both strikes expected, got $s", s.size >= 2)
        assertEquals(60, s[0].second)
        assertEquals(64, s[s.size - 1].second)
    }

    @Test
    fun aMelodicFigureOverARingingBassBedIsFollowed() {
        // The River Flows texture: one bass note rings while a four-note
        // melody figure plays over it. Every melody note must be struck, and
        // nothing outside the played set may appear.
        val figure = intArrayOf(81, 80, 81, 76)
        val audio = mix(
            Triple(48, T, 0.9),                          // bass, rings throughout
            Triple(84, T, 0.5),                          // a higher note still ringing from "before"
            *figure.mapIndexed { i, m -> Triple(m, T + (i + 2) * 10 * hop, 0.8) }
                .toTypedArray(),
            seconds = 8.0,
        )
        val s = strikes(audio)
        val played = figure.toSet() + 48 + 84
        for ((_, m) in s) {
            assertTrue("strike outside the played set: $m in $s", m in played)
        }
        for (want in figure) {
            assertTrue("melody note $want missing from $s", s.any { it.second == want })
        }
    }

    @Test
    fun mechanicalThumpsDoNotStrike() {
        // Pedal thumps / key-release knocks: loud bass-weighted impulses with
        // no tonal content. Their flux spreads flat across the field, and the
        // concentration check must refuse to name a "note" — the phantom-note
        // failure reported from a real evening session.
        val seconds = 7.0
        val out = DoubleArray((seconds * sr).toInt())
        var t = 2.0
        while (t < 6.0) {
            val start = (t * sr).toInt()
            val len = (0.045 * sr).toInt()
            var prev = 0.0
            for (i in 0 until len) {
                prev = 0.92 * prev + 0.08 * (Math.random() - 0.5) // one-pole lowpass: thumps are bass-heavy
                out[start + i] += prev * 6.0 * exp(-i / (0.012 * sr))
            }
            t += 0.9
        }
        for (i in out.indices) out[i] += (Math.random() - 0.5) * 0.002
        val peak = out.maxOfOrNull { kotlin.math.abs(it) } ?: 1.0
        val audio = FloatArray(out.size) { (out[it] / peak * 0.7).toFloat() }
        val s = strikes(audio)
        assertTrue("thumps must not be heard as notes, got $s", s.isEmpty())
    }

    @Test
    fun ambientNoiseDoesNotRescueTheExpectedNote() {
        // THE missing test: broadband noise rises every note's windows —
        // including the expected one's — so a rescue without a concentration
        // check heard ambient sound as "the expected note was struck" and
        // advanced the cursor (reported: "any sound counts as a note").
        val seconds = 7.0
        val out = DoubleArray((seconds * sr).toInt())
        var t = 2.0
        while (t < 6.0) {
            val start = (t * sr).toInt()
            val len = (0.045 * sr).toInt()
            var prev = 0.0
            for (i in 0 until len) {
                prev = 0.92 * prev + 0.08 * (Math.random() - 0.5)
                out[start + i] += prev * 6.0 * exp(-i / (0.012 * sr))
            }
            t += 0.9
        }
        for (i in out.indices) out[i] += (Math.random() - 0.5) * 0.002
        val peak = out.maxOfOrNull { kotlin.math.abs(it) } ?: 1.0
        val audio = FloatArray(out.size) { (out[it] / peak * 0.7).toFloat() }
        val s = strikes(audio) { 76 } // rescue armed, as during real practice
        assertTrue("ambient noise must not rescue, got $s", s.isEmpty())
    }

    @Test
    fun aRealNoteIsStillHeardAlongsideThumps() {
        // Concentration must reject noise, not real playing: a struck A4 with
        // a pedal thump in the same episode still reports the A4.
        val out = DoubleArray(sr * 7)
        renderNote(out, 69, 3 * sr, 2.5, 0.8)
        var prev = 0.0
        val thump = (0.04 * sr).toInt()
        val start = 3 * sr + 2 * hop
        for (i in 0 until thump) {
            prev = 0.92 * prev + 0.08 * (Math.random() - 0.5)
            out[start + i] += prev * 4.0 * exp(-i / (0.010 * sr))
        }
        val audio = FloatArray(out.size) { (out[it] * 0.4).toFloat() }
        val s = strikes(audio)
        assertTrue("the real note must survive the thump, got $s", s.any { it.second == 69 })
    }

    @Test
    fun strikesArriveWithinTheEpisodeWindow() {
        // A strike's timestamp must sit within ~160 ms of the physical attack
        // (gate frame + up to 6 buffered frames), so the follower's wrong-area
        // matching still lines up with score time.
        val audio = mix(Triple(69, T, 0.8))
        val s = strikes(audio)
        assertEquals(1, s.size)
        val attackMs = 3000.0
        assertTrue(
            "strike timestamp ${s[0].first} too far from the attack",
            kotlin.math.abs(s[0].first - attackMs) < 200.0,
        )
    }
}
