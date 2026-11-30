"""Realistic piano renderer for offline benching (v2).

Fixes the diagnosed failures of the original ml/data.py renderer, which made
synthetic training audio useless:

  * per-partial decay rates — a fresh strike is spectrally bright over dull
    ringing notes; the old renderer decayed every partial at the same rate,
    erasing exactly the cue that disambiguates pedal play;
  * register-dependent inharmonicity (stiff-string partial stretch), like a
    real piano, so harmonic templates must tolerate stretched partials;
  * per-note fixed random detune (a real piano's tuning map);
  * sustain-pedal schedule — notes keep ringing after note-off;
  * onset timing jitter and hammer noise.

Events are (start_s, midi, vel, dur_s); the pedal schedule extends ringing.
Grid mirrors the app: SR 44100, frame 4096, hop 1024 (~23 ms).
"""
from __future__ import annotations

import numpy as np

SR = 44100
FRAME = 4096
HOP = 1024

_F = lambda m: 440.0 * 2.0 ** ((m - 69) / 12.0)


def make_piano(rng: np.random.Generator) -> dict:
    """One virtual piano: per-note detune (cents) and inharmonicity B."""
    midis = np.arange(21, 109)
    detune = np.clip(rng.normal(0.0, 5.0, midis.size), -15.0, 15.0)
    # B grows toward the bass (wrapped strings); treble ~5e-5, bass ~2e-3.
    b = np.clip(2e-4 * 2.0 ** ((60 - midis) / 20.0), 5e-5, 2e-3)
    return {"midi": midis, "detune": dict(zip(midis, detune)), "B": dict(zip(midis, b))}


def _render_note(out: np.ndarray, midi: int, vel: float, start_s: float, ring_s: float,
                 piano: dict, rng: np.random.Generator) -> None:
    f0 = _F(midi) * 2.0 ** (piano["detune"][midi] / 1200.0)
    B = piano["B"][midi]
    tau0 = float(np.clip(3.5 * 2.0 ** ((60 - midi) / 24.0), 0.8, 9.0)) * rng.uniform(0.8, 1.25)
    p = 1.15 - 0.25 * vel  # louder = brighter
    hmax = int(np.searchsorted(np.arange(1, 40), 0.45 * SR / f0))
    hs = np.arange(1, hmax + 1)
    fh = f0 * hs * np.sqrt(1.0 + B * hs * hs)
    if fh[-1] >= 0.47 * SR:
        hs, fh = hs[fh < 0.47 * SR], fh[fh < 0.47 * SR]
    if hs.size == 0:
        return
    n0 = int(start_s * SR)
    n = min(int((ring_s + 0.3) * SR), len(out) - n0 - 1)
    if n <= 32:
        return
    t = np.arange(n) / SR
    attack = np.minimum(t / rng.uniform(0.004, 0.014), 1.0)
    phase = rng.uniform(0, 2 * np.pi, hs.size)
    gain = (1.0 / hs ** p) * rng.uniform(0.75, 1.25, hs.size) * vel
    tau_h = tau0 / (1.0 + 0.8 * (hs - 1))  # high partials die fast: brightness cue
    env = attack[None, :] * np.exp(-t[None, :] / tau_h[:, None])
    out[n0:n0 + n] += (gain[:, None] * np.sin(2 * np.pi * fh[:, None] * t[None, :] + phase[:, None]) * env).sum(axis=0)
    click = int(0.010 * SR)
    if click > 4 and n0 + click < len(out):
        out[n0:n0 + click] += rng.normal(0, vel * 0.12, click) * np.exp(-np.arange(click) / (0.003 * SR))


def pedal_extensions(events, pedal, seconds):
    """pedal: list of (down_s, up_s). Extends each note's ring to the next lift."""
    lift_times = sorted(up for _, up in pedal)
    out = []
    for (st, midi, vel, dur) in events:
        ring = dur
        if any(d <= st < u for d, u in pedal):  # pedal down at note-off
            after = [u for u in lift_times if u > st + dur]
            if after:
                ring = max(dur, after[0] - st)
        out.append((st, midi, vel, dur, min(ring, seconds - st + 2.0)))
    return out


def _thump(out, start_s, rng, gain, decay_s=0.012, length_s=0.045, lp=0.92):
    """A bass-weighted mechanical impulse (pedal down/up, bench knock)."""
    start = int(start_s * SR)
    n = min(int(length_s * SR), len(out) - start - 1)
    if n <= 8:
        return
    x = rng.standard_normal(n)
    y = np.empty(n)
    acc = 0.0
    for i in range(n):
        acc = lp * acc + (1 - lp) * x[i]
        y[i] = acc
    out[start:start + n] += gain * y * np.exp(-np.arange(n) / (decay_s * SR))


def _click(out, start_s, rng, gain, length_s=0.008):
    """A short bright click (key release)."""
    start = int(start_s * SR)
    n = min(int(length_s * SR), len(out) - start - 1)
    if n <= 4:
        return
    out[start:start + n] += gain * rng.standard_normal(n) * np.exp(-np.arange(n) / (0.002 * SR))


def render(events, seconds, piano, rng, pedal=None, mech=False):
    """events: (start_s, midi, vel, dur_s). Returns float32 audio."""
    evs = pedal_extensions(events, pedal or [], seconds) if pedal else \
        [(s, m, v, d, d) for (s, m, v, d) in events]
    out = np.zeros(int((seconds + 2.0) * SR))
    if mech:
        # The real-piano lesson: the room is full of mechanical transients.
        # A thump at every pedal change, release clicks at most note-offs.
        for (d, u) in (pedal or []):
            _thump(out, d, rng, rng.uniform(0.5, 1.0))
            _thump(out, u, rng, rng.uniform(0.4, 0.8))
        for (st, midi, vel, dur, ring) in evs:
            if rng.random() < 0.6:
                _click(out, st + dur, rng, 0.18 * vel * rng.uniform(0.5, 1.5))
    for (st, midi, vel, dur, ring) in evs:
        _render_note(out, int(midi), float(vel), st, ring, piano, rng)
    out += rng.normal(0, 0.004, out.shape)
    if rng.random() < 0.6:
        n = len(out)
        spec = np.fft.rfft(out)
        freqs = np.fft.rfftfreq(n, 1.0 / SR)
        spec *= 1.0 / (1.0 + (freqs / rng.uniform(1800.0, 7000.0)) ** 2)
        out = np.fft.irfft(spec, n)
    peak = np.max(np.abs(out))
    if not peak or not np.isfinite(peak):
        return np.zeros(int(seconds * SR) + SR * 2, dtype=np.float32)
    return np.nan_to_num(out / peak * 0.85).astype(np.float32)


def frames(audio: np.ndarray):
    """(frames, BINS) magnitude spectra on the app's grid (hann, rfft)."""
    n = 1 + max(0, (len(audio) - FRAME) // HOP)
    win = np.hanning(FRAME)
    mag = np.empty((n, FRAME // 2 + 1), dtype=np.float64)
    for i in range(n):
        mag[i] = np.abs(np.fft.rfft(audio[i * HOP:i * HOP + FRAME] * win))
    return mag
