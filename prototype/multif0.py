"""Per-frame polyphonic (multi-F0) pitch estimation.

Strategy: harmonic-summation salience followed by iterative matching pursuit
with harmonic cancellation. For each frame we score every piano MIDI note by
how much energy its harmonic series explains, take the strongest candidate,
subtract its modelled harmonics from the spectrum, and repeat. The result is
the set of simultaneously-sounding notes for that frame.

This is meant as a cheap validation of the *concept* (can a phone-scale
algorithm track two hands?) before deciding whether a small on-device ML
model is worth training.
"""

from __future__ import annotations

import numpy as np

SR = 22050
FRAME = 4096
HOP = 512
BINS = FRAME // 2 + 1

NOTE_MIN = 21
NOTE_MAX = 108
N_NOTES = NOTE_MAX - NOTE_MIN + 1

_N_HARM = 16
_HARM = np.arange(1, _N_HARM + 1)
_HWEIGHTS = 1.0 / _HARM

_FREQ = lambda m: 440.0 * 2 ** ((int(m) - 69) / 12.0)
NOTE_FREQS = np.array([_FREQ(m) for m in range(NOTE_MIN, NOTE_MAX + 1)])

_H_FREQS = NOTE_FREQS[:, None] * _HARM[None, :]           # (N_NOTES, N_HARM)
_VALID = _H_FREQS < 0.47 * SR                              # keep below Nyquist*0.94
_HARM_BINS = _H_FREQS / (SR / FRAME)
_HARM_BINS[_HARM_BINS >= BINS - 1] = 0.0


def frame_magnitude(audio: np.ndarray) -> np.ndarray:
    n = 1 + max(0, (len(audio) - FRAME) // HOP)
    win = np.hanning(FRAME)
    mag = np.empty((n, BINS), dtype=np.float64)
    for i in range(n):
        seg = audio[i * HOP: i * HOP + FRAME] * win
        mag[i] = np.abs(np.fft.rfft(seg))
    return mag


def _salience(mag: np.ndarray) -> np.ndarray:
    xs = np.arange(BINS)
    vals = np.interp(_HARM_BINS.ravel(), xs, mag).reshape(N_NOTES, _N_HARM)
    vals = vals * _HWEIGHTS[None, :]
    vals = np.where(_VALID, vals, 0.0)
    return vals.sum(axis=1)


def _harmonic_amps(f0: float, mag: np.ndarray) -> np.ndarray:
    xs = np.arange(BINS)
    freqs = f0 * _HARM
    ok = _VALID.sum(axis=0)
    a = np.interp((f0 * _HARM)[ok] / (SR / FRAME), xs, mag)
    return a, ok


def detect_frame(mag: np.ndarray, thr_ratio: float = 0.18, max_notes: int = 6,
                 min_sal: float = 0.02) -> list[int]:
    residual = mag.copy()
    first_max = None
    picked: list[int] = []
    picked_bins: set[int] = set()
    for _ in range(60):
        s = _salience(residual)
        best = int(np.argmax(s))
        if first_max is None:
            first_max = s[best]
        if s[best] < max(thr_ratio * first_max, min_sal):
            break
        if best in picked_bins:
            residual[np.maximum(0, int(NOTE_FREQS[best] / (SR / FRAME)) - 1):
                     int(NOTE_FREQS[best] / (SR / FRAME)) + 2] = 0.0
            continue
        if len(picked) >= max_notes:
            break
        picked.append(best + NOTE_MIN)
        picked_bins.add(best)
        f0 = NOTE_FREQS[best]
        grow = _VALID[best]
        amps = np.interp((f0 * _HARM)[grow] / (SR / FRAME), np.arange(BINS), residual)
        for f, a in zip((f0 * _HARM)[grow], amps):
            c = f / (SR / FRAME)
            lo = max(0, int(c - 1))
            hi = min(BINS - 1, int(c + 1))
            residual[lo:hi + 1] -= a
        residual = np.clip(residual, 0.0, None)
    return sorted(picked)


_NNLS_THR = 0.15
_NNLS_MAXN = 8

_NNLS_BINS = np.unique(np.round(_HARM_BINS).astype(int).ravel())
_NNLS_BINS = _NNLS_BINS[_NNLS_BINS < BINS - 1]
_NNLS_T = np.zeros((_NNLS_BINS.shape[0], N_NOTES))
for k in range(N_NOTES):
    for h in range(_N_HARM):
        if not _VALID[k, h]:
            continue
        b = int(round(_HARM_BINS[k, h]))
        idx = np.searchsorted(_NNLS_BINS, b)
        if idx < _NNLS_BINS.shape[0] and _NNLS_BINS[idx] == b:
            _NNLS_T[idx, k] += _HWEIGHTS[h]


def detect_frame_nnls(mag: np.ndarray, thr_ratio: float = _NNLS_THR,
                      max_notes: int = _NNLS_MAXN) -> list[int]:
    """NNLS decomposition of a frame into the 88 harmonic piano templates.

    This is the standard "sparse harmonic template decomposition" baseline: it
    jointly allocates energy across all notes instead of greedy pursuit, so
    overlapping-harmonic errors of `detect_frame` mostly disappear. Octave
    ambiguity (a present note's harmonics 'look like' the octave above) remains,
    as it does for every spectral method.
    """
    from scipy.optimize import nnls
    xs = mag[_NNLS_BINS]
    x, _ = nnls(_NNLS_T, xs)
    if x.max() <= 0:
        return []
    picked = [int(k) + NOTE_MIN for k in range(N_NOTES)
              if x[k] >= thr_ratio * x.max()]
    uniq: list[int] = []
    for p in picked:
        if len(uniq) >= max_notes:
            break
        if uniq and p == uniq[-1]:
            continue
        uniq.append(p)
    return uniq


def estimate(audio: np.ndarray) -> tuple[np.ndarray, list[list[int]]]:
    mag = frame_magnitude(audio)
    note_sets: list[list[int]] = []
    for i in range(mag.shape[0]):
        energ = mag[i].sum()
        if energ <= 0:
            note_sets.append([])
            continue
        note_sets.append(detect_frame(mag[i]))
    frame_times = (np.arange(mag.shape[0]) * HOP) / SR
    return frame_times, note_sets