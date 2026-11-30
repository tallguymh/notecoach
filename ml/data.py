"""Synthetic polyphonic piano training data.

Generates random two-hand musical exercises (chords, arpeggios, scales, octave
voicings across the full 88-note range), renders them to audio with a
harmonic-plus-noise piano-ish model, and produces per-frame (hop=512 @22.05kHz)
88-dim note-activity ground truth so the frame grid matches the prototype.

Data is generated stochastically every epoch (infinite variety), which acts as
data augmentation: velocities, decay, timing jitter, inharmonicity, room noise
and global pitch/speed shifts all vary.
"""

from __future__ import annotations

import os

import numpy as np

SR = 22050
FRAME = 4096
HOP = 512
N_FFT = FRAME
N_MELS = 120
CONTEXT = 32
NOTE_MIN = 21
NOTE_MAX = 108
N_NOTES = NOTE_MAX - NOTE_MIN + 1

_MEL = None


def _mel_weights() -> np.ndarray:
    """Triangular mel filterbank (n_mels, nfft//2+1), weights over Hz."""
    global _MEL
    if _MEL is not None:
        return _MEL
    nfftb = N_FFT // 2 + 1
    mel_low = 2595.0 * np.log10(1 + 30.0 / 700.0)
    mel_high = 2595.0 * np.log10(1 + (SR / 2) / 700.0)
    mels = np.linspace(mel_low, mel_high, N_MELS + 2)
    hz = 700.0 * (10 ** (mels / 2595.0) - 1)
    bins = np.floor((N_FFT + 1) * hz / SR).astype(int)
    filt = np.zeros((N_MELS, nfftb))
    for i in range(N_MELS):
        if bins[i + 1] - bins[i] > 0:
            for j in range(bins[i], bins[i + 1]):
                filt[i, j] = (j - bins[i]) / (bins[i + 1] - bins[i])
        if bins[i + 2] - bins[i + 1] > 0:
            for j in range(bins[i + 1], bins[i + 2]):
                filt[i, j] = (bins[i + 2] - j) / (bins[i + 2] - bins[i + 1])
    return filt


def log_mel(audio: np.ndarray) -> np.ndarray:
    """(frames, N_MELS) log-mel magnitudes, matching the prototype grid."""
    win = np.hanning(N_FFT).astype(np.float32)
    n = 1 + max(0, (len(audio) - N_FFT) // HOP)
    idx = (np.arange(N_FFT)[None, :] + np.arange(n)[:, None] * HOP)
    segs = (audio[idx] * win[None, :]) if idx.size else np.zeros((0, N_FFT))
    mag = np.abs(np.fft.rfft(segs, axis=1))
    mel = mag @ _mel_weights().T
    out = np.log1p(mel)
    out -= out.mean()
    return np.clip(np.nan_to_num(out, nan=0.0), -30.0, 30.0).astype(np.float32)


_FREQ = lambda m: 440.0 * 2 ** ((int(m) - 69) / 12.0)
_HARM = np.arange(1, 17)


def _note_tone(midi: int, vel: float, length_s: float, sr: int, start_sample: int,
               base: np.ndarray, out: np.ndarray) -> None:
    f0 = _FREQ(midi) * (1.0 + np.random.uniform(-4e-4, 4e-4))
    tau = np.random.uniform(0.6, 2.6)
    n = min(int((length_s + 0.6) * sr), len(out) - start_sample - 1)
    if n <= 8:
        return
    t = np.arange(n) / sr
    decay = np.exp(-t / tau)
    attack = np.minimum(t / np.random.uniform(0.004, 0.014), 1.0)
    ramp = attack * decay
    hs = _HARM[:int(np.searchsorted(_HARM, 0.46 * sr / f0, side='right'))]
    if not hs.size:
        return
    fh = f0 * hs * (1.0 + 0.00015 * hs * hs)
    phase = np.random.uniform(0, 2 * np.pi, hs.size)
    amp = ((1.0 / hs ** 1.15) * vel * np.random.uniform(0.9, 1.1, hs.size))[:, None]
    tone = (amp * np.sin(2 * np.pi * fh[:, None] * t[None, :] + phase[:, None])).sum(axis=0)
    out[start_sample:start_sample + n] += tone * ramp
    click_len = min(int(0.012 * sr), len(out) - start_sample)
    if click_len > 4:
        click = (np.random.randn(click_len) * vel * 0.15
                 * np.exp(-np.arange(click_len) / (0.004 * sr)))
        out[start_sample:start_sample + click_len] += click


def _lowpass(audio: np.ndarray) -> np.ndarray:
    """FFT-domain lowpass with a random cutoff (cheap substitute for the IIR)."""
    n = len(audio)
    spec = np.fft.rfft(audio)
    freqs = np.fft.rfftfreq(n, 1.0 / SR)
    fc = np.random.uniform(1500.0, 6000.0)
    mask = 1.0 / (1.0 + (freqs / fc) ** 2)
    return np.fft.irfft(spec * mask, n)


def render_events(events: list[tuple[float, int, float, float]], seconds: float,
                  sr: int = SR, seed: int | None = None) -> np.ndarray:
    """render (start_s, midi, vel, dur_s) tuples to audio; velocity-aware."""
    if seed is not None:
        np.random.seed(seed)
    out = np.zeros(int(seconds * sr))
    base = np.zeros(0)
    for (st, midi, vel, dur) in events:
        _note_tone(int(midi), float(vel), float(dur), sr, int(st * sr), base, out)
    out += np.random.normal(0, 0.004, out.shape)
    if np.random.uniform(0, 1) < 0.5:
        out = _lowpass(out)
    m = np.max(np.abs(out))
    if not m or not np.isfinite(m):
        return np.zeros(len(out), dtype=np.float32)
    return np.nan_to_num(out / m * 0.85, nan=0.0).astype(np.float32)


_PROG = [
    (0, 4, 0), (5, 0, 4), (7, 3, 7), (9, 5, 9), (2, 7, 11), (0, 2, 7),
    (9, 0, 2), (7, 9, 0), (5, 7, 9), (3, 5, 10), (8, 0, 3), (10, 4, 7),
]

_PIECE_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "chihiro_events.npy")
_PIECE = None


def _piece_variant(rng: np.random.Generator, seconds: float) -> tuple[list[tuple[float, int, float, float]], float]:
    """Slice a real reference piece (chihiro), transposed + tempo-warped."""
    global _PIECE
    if _PIECE is None:
        _PIECE = np.load(_PIECE_FILE)
    evs = _PIECE
    t0 = rng.uniform(0, max(0.001, evs[:, 0].max() - seconds - 1.0))
    seg = evs[evs[:, 0] >= t0]
    ta = t0 + seconds + 2.0
    seg = seg[seg[:, 0] <= ta]
    if len(seg) < 4:
        seg = evs
    shift = int(rng.integers(-6, 7))
    tempo = rng.uniform(0.85, 1.15)
    out = []
    base_t = seg[:, 0].min()
    for (t, m, v, d) in seg:
        nt = (t - base_t) / tempo
        if nt > seconds:
            break
        out.append((nt, int(m) + shift, float(v), float(d) / tempo))
    return out, max(seg[:, 0].max() - base_t, 0.1) / tempo + 1.5


def _make_exercise(rng: np.random.Generator, n_bars: int) -> tuple[list[tuple[float, int, float, float]], float]:
    key = int(rng.integers(0, 12))          # 0 = C
    bpm = float(rng.uniform(70, 140))
    beat = 60.0 / bpm
    bar_s = 4 * beat
    events: list[tuple[float, int, float, float]] = []
    bass_midi = 21 + key + 12 * int(rng.integers(0, 4))
    for bar in range(n_bars):
        t0 = bar * bar_s + rng.uniform(0, 0.02)
        prog = _PROG[int(rng.integers(0, len(_PROG)))]
        bass = [bass_midi + d for d in prog[:2]]
        for k in (3,):  # right-hand root
            pass
        rh_root = bass[0] + 12 * int(rng.integers(1, 4))
        rh = [rh_root + d for d in prog]
        rh = rh[:min(len(rh), int(rng.integers(2, 5)))]
        style = int(rng.integers(0, 4))
        if style == 0:                       # block both hands
            chord = set(bass) | set(rh)
            vel = rng.uniform(0.5, 1.0)
            dur = bar_s * 0.92
            events.append((t0, bass[0], vel, dur))
            for m in sorted(chord - {bass[0]}):
                events.append((t0, m, vel * rng.uniform(0.7, 1.0), dur))
        elif style == 1:                     # arpeggio LH / block RH
            for i, m in enumerate(bass + [b + 12 for b in bass]):
                events.append((t0 + i * beat, m, rng.uniform(0.5, 0.9), beat * 0.8))
            for m in rh:
                events.append((t0 + 0.05, m, rng.uniform(0.4, 0.8), bar_s))
        elif style == 2:                     # melody RH / root-fifth LH
            mel = list(rh)
            for i, m in enumerate(mel):
                events.append((t0 + i * beat, m, rng.uniform(0.4, 0.95), beat * 0.85))
            for m in bass:
                events.append((t0, m, rng.uniform(0.5, 0.85), bar_s))
        else:                                # dense octave voicing
            voices = []
            for m in bass:
                voices += [m, m + 12, m + 24]
            for m in rh:
                voices += [m, m + 12]
            for i, m in enumerate(voices):
                events.append((t0 + (i * beat * 0.5), m, rng.uniform(0.4, 0.9), beat * 0.45))
        bass_midi += int(rng.integers(0, 3) * (12 if rng.integers(0, 2) else 0))
    return events, bar_s * n_bars


def make_sample(seconds: float = 8.0, seed: int | None = None) -> tuple[np.ndarray, np.ndarray]:
    """Return (audio, labels[frame,88])."""
    rng = np.random.default_rng(seed)
    if rng.random() < 0.6:
        events, dur = _make_exercise(rng, max(1, int(seconds / 5)))
    else:
        events, dur = _piece_variant(rng, seconds)
    seconds = max(dur + 1.5, seconds)
    audio = render_events(events, seconds, seed=seed)
    if rng.random() < 0.35:                  # global transposition augmentation
        shift = int(rng.integers(-2, 3))
        s2 = int(rng.integers(0, 2**31))
        if shift:
            ev2 = [(s, m + shift, v, d) for s, m, v, d in events]
            audio = render_events(ev2, seconds, seed=s2)
    if rng.random() < 0.35:                  # speed warp
        f = rng.uniform(0.98, 1.02)
        time = np.arange(len(audio)) / SR
        idx = np.clip(np.round(time * f * SR).astype(int), 0, len(audio) - 1)
        audio = audio[idx]
        events = [(s * f, m, v, d * f) for s, m, v, d in events]
        seconds = (len(audio)) / SR
    n_frames = 1 + max(0, (len(audio) - FRAME) // HOP)
    labels = np.zeros((n_frames, N_NOTES), dtype=np.float32)
    fc = (np.arange(n_frames) * HOP + FRAME / 2) / SR
    for (st, midi, vel, dur) in events:
        if not (NOTE_MIN <= midi <= NOTE_MAX):
            continue
        active = (fc >= st) & (fc <= st + max(dur, 0.05))
        labels[active, midi - NOTE_MIN] = 1.0
    return audio, labels


def chunkify(audio: np.ndarray, labels: np.ndarray,
             chunk: int = 160) -> list[tuple[np.ndarray, np.ndarray]]:
    """Split into fixed-length (feats[T,120], labels[T,88]) chunks."""
    feats = log_mel(audio)
    T = feats.shape[0]
    chunks: list[tuple[np.ndarray, np.ndarray]] = []
    if T < 32:
        return chunks
    for s in range(0, T, chunk):
        e = min(s + chunk, T)
        if e - s < 32:
            break
        chunks.append((np.ascontiguousarray(feats[s:e]),
                       np.ascontiguousarray(labels[s:e])))
    return chunks