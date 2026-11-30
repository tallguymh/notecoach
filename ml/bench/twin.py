"""Python twins of the app's Kotlin detector + segmenter, on the app's grid.

twin_current(): exact port of PolyPitchDetector.melodyWithClarity (local-max
salience, sweep +-20c, MELODY_FRACTION 0.5, MIN_SALIENCE 0.02, optional
score-informed rescue) + NoteSegmenter (adaptive noise floor, 3-frame
stability, 1.6x re-attack) — the pipeline shipped in the current build.

twin_v2(): candidate DSP upgrades to A/B against it:
  * per-partial stretch tolerance — each partial is matched to the strongest
    spectral peak within a cents window that widens with the partial index,
    absorbing real-piano inharmonicity instead of a single global sweep;
  * flux-onset segmenter — a strike is emitted only at spectral-flux peaks,
    which sees fresh attacks through pedal sustain (the 1.6x rms heuristic
    cannot).
"""
from __future__ import annotations

import numpy as np

from renderer2 import FRAME, HOP, SR, frames

NOTE_MIN, NOTE_MAX = 21, 108
N_NOTES = NOTE_MAX - NOTE_MIN + 1
BINS = FRAME // 2 + 1
BIN_HZ = SR / FRAME
HARM = np.arange(1, 17)
NOTE_MIDIS = np.arange(NOTE_MIN, NOTE_MAX + 1)
NOTE_HZ = 440.0 * 2.0 ** ((NOTE_MIDIS - 69) / 12.0)

MELODY_FRACTION = 0.50
MIN_SALIENCE = 0.02
RESCUE_FRACTION = 0.20
SWEEPS = np.arange(-20.0, 20.1, 5.0)


def _interp(mag: np.ndarray, bins_f: np.ndarray) -> np.ndarray:
    return np.interp(bins_f, np.arange(BINS), mag)


def _salience_current(mag: np.ndarray, cents_at=None) -> np.ndarray:
    best = np.zeros(N_NOTES)
    for s in SWEEPS:
        corr = 0.0 if cents_at is None else np.array([cents_at(m) for m in NOTE_MIDIS])
        f0 = NOTE_HZ * 2.0 ** ((corr + s) / 1200.0)
        hz = f0[:, None] * HARM[None, :]
        ok = hz < 0.47 * SR
        vals = np.where(ok, _interp(mag, np.where(ok, hz / BIN_HZ, 1.0)) / HARM[None, :], 0.0)
        best = np.maximum(best, vals.sum(axis=1))
    return best


def _melody_frame_current(mag: np.ndarray, prefer: int | None = None, cents_at=None):
    """Returns (midi, clarity) or None — mirrors melodyWithClarity."""
    if np.sqrt((mag ** 2).sum()) < 1e-9:
        pass
    sal = _salience_current(mag, cents_at)
    peak = sal.max()
    if peak < MIN_SALIENCE:
        return None
    floor = MELODY_FRACTION * peak
    above = sal >= floor
    if not above.any():
        return None
    best = -1
    for i in np.nonzero(above)[0]:
        left = sal[i - 1] if i > 0 else -np.inf
        right = sal[i + 1] if i < N_NOTES - 1 else -np.inf
        if sal[i] >= left and sal[i] >= right:
            best = i
    if best < 0:
        best = int(np.nonzero(above)[0][-1])
    if prefer is not None and NOTE_MIN <= prefer <= NOTE_MAX:
        pi = prefer - NOTE_MIN
        if pi != best and sal[pi] >= RESCUE_FRACTION * peak:
            mean = sal.mean()
            return prefer, min(max(sal[pi] / (sal[pi] + mean), 0.0), 1.0)
    mean = sal.mean()
    return NOTE_MIN + best, min(max(peak / (peak + mean), 0.0), 1.0)


def _rms_series(mag: np.ndarray) -> np.ndarray:
    return np.sqrt((mag ** 2).sum(axis=1)) / (FRAME / 2)


class SegmenterCurrent:
    """NoteSegmenter twin: adaptive floor, 3-frame stability, 1.6x re-attack."""

    def __init__(self, min_rms=0.003, stability=3, attack_ratio=1.6, noise_ratio=2.5,
                 noise_fall=0.15, noise_rise=0.004):
        self.min_rms, self.stability, self.attack_ratio = min_rms, stability, attack_ratio
        self.noise_ratio, self.noise_fall, self.noise_rise = noise_ratio, noise_fall, noise_rise
        self.cand = None
        self.count = 0
        self.start_ms = 0
        self.sustain = None
        self.last_rms = 0.0
        self.floor = min_rms

    def process(self, t_ms: float, rms: float, midi):
        self.floor += (self.noise_fall if rms < self.floor else self.noise_rise) * (rms - self.floor)
        thr = max(self.min_rms, self.floor * self.noise_ratio)
        if midi is None or rms < thr:
            self.cand, self.count, self.sustain, self.last_rms = None, 0, None, 0.0
            return None
        if midi < 21.0 or midi > 108.0:
            return None
        same = self.cand is not None and abs(midi - self.cand) <= 1.0
        reattack = same and rms > self.last_rms * self.attack_ratio and rms > thr * 2
        if self.cand is None or same:
            if reattack:
                self.count, self.start_ms, self.sustain = 1, t_ms, None
            else:
                self.count += 1
                if self.count == 1:
                    self.start_ms = t_ms
        else:
            self.count, self.start_ms = 1, t_ms
        self.cand = midi
        self.last_rms = rms
        if self.count < self.stability:
            return None
        em = int(round(midi))
        if self.sustain == em:
            return None
        self.sustain = em
        return self.start_ms, em


def twin_current(audio, prefer_provider=None):
    """(times_s, midis) emitted by the shipped pipeline."""
    mag = frames(audio)
    rms = _rms_series(mag)
    seg = SegmenterCurrent()
    out = []
    dt = HOP / SR
    for i in range(mag.shape[0]):
        prefer = prefer_provider(i * dt) if prefer_provider else None
        r = _melody_frame_current(mag[i], prefer=prefer)
        e = seg.process(i * dt * 1000.0, rms[i], None if r is None else float(r[0]))
        if e is not None:
            out.append((e[0] / 1000.0, e[1]))
    return out


# ----------------------------- v2: note-flux ------------------------------

# Precomputed stretched harmonic bin windows per note: (b0, b1) per partial.
# Tolerance widens gently with the partial index to absorb stiff-string
# stretch, but stays under a semitone even at h12 — wider windows let a struck
# note's own high partials bleed into the *neighbouring semitone's* windows
# (a systematic +1 reading, measured), so they must stay tight.
_TOL_C = 20.0
_TOL_C_PER_H = 4.0
_STRETCH = 3e-4
_N_HARM_FLUX = 12
_WINDOWS = []  # note -> list of (b0, b1, h)
for n in range(N_NOTES):
    f0 = NOTE_HZ[n]
    wins = []
    for h in range(1, _N_HARM_FLUX + 1):
        hz = f0 * h * np.sqrt(1.0 + _STRETCH * h * h)
        if hz >= 0.47 * SR:
            break
        tol = (_TOL_C + _TOL_C_PER_H * h) / 1200.0
        lo, hi = hz * 2.0 ** -tol, hz * 2.0 ** tol
        b0, b1 = int(lo / BIN_HZ), min(BINS - 1, int(hi / BIN_HZ) + 1)
        if b1 > b0:
            wins.append((b0, b1, h))
    _WINDOWS.append(wins)


def _peak_per_partial(mag: np.ndarray) -> list[np.ndarray]:
    """Per note: strongest magnitude in each partial's (stretched) window."""
    return [np.array([mag[b0:b1].max() for (b0, b1, h) in wins], dtype=np.float64) for wins in _WINDOWS]


def _note_flux(peaks_now, peaks_prev) -> np.ndarray:
    """Positive rise per note across its partials, 1/h weighted."""
    flux = np.zeros(N_NOTES)
    for n in range(N_NOTES):
        wins = _WINDOWS[n]
        if not wins:
            continue
        d = np.maximum(0.0, peaks_now[n] - peaks_prev[n])
        hs = np.array([h for (_, _, h) in wins], dtype=np.float64)
        flux[n] = (d / hs).sum()
    return flux


def _salience_from_peaks(peaks) -> np.ndarray:
    sal = np.zeros(N_NOTES)
    for n in range(N_NOTES):
        wins = _WINDOWS[n]
        if not wins:
            continue
        hs = np.array([h for (_, _, h) in wins], dtype=np.float64)
        sal[n] = (peaks[n] / hs).sum()
    return sal


FLUX_FRACTION = 0.35     # note counts as freshly struck above this fraction of max flux
RESCUE_FLUX_FRACTION = 0.25
FLUX_ABS = 4.0           # normalised onset gate (gain-invariant via rms EMA)
FLUX_K = 3.0             # adaptive multiple over the outlier-excluded flux base
RMS_EMA_ALPHA = 0.02
NORM = 30.0
WARMUP_FRAMES = 90   # ~2.1 s ceiling; a calm room ends it in ~1 s
CALM_FRAMES = 15              # unit constant: flux / (rms_ema * NORM)
REFRACTORY_S = 0.12      # blocks within-episode refires (92 ms) but lets a
                          # jittered second voice (bass+melody strike) emit on its own

# Ghost relations: a struck note's h2/h3/h4/h5/h6 light up the fundamentals of
# notes +12/+19/+24/+28/+31 above it, so those higher "notes" show fresh flux
# too. A picked note cancels the flux of its own ghost set.
_GHOSTS = [12, 19, 24, 28, 31]
GHOST_FLUX_RATIO = 0.6


SUPPORT_FRACTION = 0.45  # measured: real strikes compress to <=22, band noise holds ~88
MAX_SUPPORTERS = 24     # a real strike: itself + ghosts + the other hand's notes
ANCHOR_FRAME_FRACTION = 0.5   # pick frames must carry real flux, not transient decay
RESCUE_ANCHOR_FRACTION = 0.15 # the expected note's frame may sit below a click peak


def _is_concentrated(fl: np.ndarray, idx: int) -> bool:
    """Few notes rose along with the candidate (itself, its harmonic ghosts,
    a second hand): a real strike. Band-limited noise lights dozens."""
    v = fl[idx]
    if v <= 0.0:
        return False
    return int((fl >= SUPPORT_FRACTION * v).sum()) <= MAX_SUPPORTERS


def _pick_melody(fl: np.ndarray, sal: np.ndarray, sal_floor: float) -> int | None:
    """The freshly-struck note = strongest flux, guarded against being a
    harmonic ghost of a comparable lower note (its own h2/h3/... lighting a
    higher 'fundamental' with weight 1), and required to CONCENTRATE before
    it may be named at all."""
    k = int(np.argmax(fl))
    if fl[k] <= 0.0 or sal[k] < sal_floor:
        return None
    if not _is_concentrated(fl, k):
        return None
    for g in _GHOSTS:
        m = k - g
        if m >= 0 and fl[m] >= GHOST_FLUX_RATIO * fl[k] and sal[m] >= sal_floor:
            return m
    return k


class TwinV2:
    """Flux pipeline: a strike is a gain-invariant peak of the per-note flux
    field; the melody is the highest freshly-struck note after de-ghosting
    (score-informed rescue applies). Sustained notes contribute ~zero flux,
    so pedal and legato repeats cannot mask fresh strikes the way salience did."""

    def __init__(self, min_gap_s=REFRACTORY_S, floor_frac=0.02):
        self.min_gap_s = min_gap_s
        self.floor_frac = floor_frac

    def run(self, audio, prefer_provider=None):
        mag = frames(audio)
        n = mag.shape[0]
        dt = HOP / SR
        refractory_s = self.min_gap_s
        peaks = [_peak_per_partial(mag[i]) for i in range(n)]
        flux = np.array([_note_flux(peaks[i], peaks[i - 1] if i > 0 else
                                    [np.zeros_like(p) for p in peaks[i]]) for i in range(n)])
        rms = np.array([np.sqrt(np.mean(audio[i * HOP:i * HOP + FRAME] ** 2))
                        for i in range(n)])
        ema = np.zeros(n)
        e = 0.0
        for i in range(n):
            e = (1.0 - RMS_EMA_ALPHA) * e + RMS_EMA_ALPHA * rms[i]
            ema[i] = e
        norm = np.maximum(ema * NORM, 1e-9)
        fn = flux / norm[:, None]
        fmax = fn.max(axis=1)

        out = []
        base = 0.0
        calm = 0
        last_t = -10.0
        prev_fm = 0.0
        for i in range(n):
            fm = fmax[i]
            thr = max(FLUX_ABS, FLUX_K * base)
            # The base tracks the room's flux ripple on EVERY frame except
            # onset-like spikes — gate-fail-only updates starved it in rooms
            # whose ripple starts above the cold threshold (ghost-note storm).
            if fm < 2.0 * thr:
                base = 0.97 * base + 0.03 * fm
            if i > 30 and abs(fm - base) < 0.6 * base:
                calm += 1
            else:
                calm = 0
            warmed = i > WARMUP_FRAMES or (i > 30 and calm >= CALM_FRAMES)
            t = i * dt
            if not warmed or fm < thr or fm < prev_fm or t - last_t < refractory_s:
                prev_fm = fm
                continue
            # The gate fires at the start of the rise; the harmonic structure
            # (and thus the right note pick) settles a couple of frames later
            # at the flux peak — pick from there. (Live: a 2-3 frame delay.)
            j = i
            for k in range(i + 1, min(n, i + 7)):
                if fmax[k] > fmax[j]:
                    j = k
            fl = fn[j]
            sal = _salience_from_peaks(peaks[j])
            sal_floor = self.floor_frac * sal.max()
            prefer = prefer_provider(t) if prefer_provider else None
            if prefer is not None and NOTE_MIN <= prefer <= NOTE_MAX:
                pi = prefer - NOTE_MIN
                # The expected note's own rise moment, anchored to that frame's
                # own field (the episode peak is click-poisoned), excluded from
                # decay-flicker frames by the rescue anchor.
                window = range(i, min(n, i + 7))
                best_k = max(window, key=lambda q: fn[q][pi])
                frame = fn[best_k]
                fmk = float(frame.max())
                if fmk >= RESCUE_ANCHOR_FRACTION * fm and frame[pi] >= RESCUE_FLUX_FRACTION * fmk:
                    salk = _salience_from_peaks(peaks[best_k])
                    if salk[pi] >= self.floor_frac * salk.max() and _is_concentrated(frame, pi):
                        out.append((best_k * dt, prefer))
                        last_t = t
                        prev_fm = fm
                        continue
            pick = _pick_melody(fl, sal, sal_floor)
            if pick is not None:
                out.append((j * dt, NOTE_MIN + pick))  # strongest fresh strike
                last_t = t
            prev_fm = fm
        return out


def twin_v2(audio, prefer_provider=None):
    return TwinV2().run(audio, prefer_provider)
