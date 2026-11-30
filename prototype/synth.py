"""Synthetic two-hand renderer and MIDI reference parsing.

Renders a MIDI reference (both hands) to audio with harmonic-rich tone bursts
so the polyphonic pipeline has a known ground truth to be measured against.
Also parses a MIDI file into timed chord events used as the matcher reference.
"""

from __future__ import annotations

import os
import sys
from pathlib import Path

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import multif0 as mf0
from matcher import RefEvent, Verdict


def events_from_midi(mid_path: str | Path, bpm: float | None = None,
                     group_tol_s: float = 0.05) -> list[RefEvent]:
    import smf

    events = smf.midi_events(mid_path, group_ms=group_tol_s * 1000)
    if bpm is not None:
        scale = 60.0 / bpm / 0.5
        for e in events:
            e.time *= scale
    return events


def midEventShift(e: RefEvent, delta_s: float) -> RefEvent:
    return RefEvent(e.time + delta_s, set(e.pitches), e.duration)


def midi_spans(mid_path: str | Path,
               bpm: float | None = None) -> list[tuple[float, float, int]]:
    """Exact per-note ``(start_s, duration_s, pitch)`` triples, ungrouped.

    Durations come from real note-offs (files whose offs sit on the onset
    return 0.0, so callers can substitute a default). The optional ``bpm``
    matches ``events_from_midi``'s legacy tempo scaling.
    """
    import smf

    spans = smf.midi_spans(mid_path)
    if bpm is not None:
        scale = 60.0 / bpm / 0.5
        spans = [(t * scale, d * scale, p) for t, d, p in spans]
    return spans


def _varlen(n: int) -> bytes:
    out = [n & 0x7f]
    n >>= 7
    while n:
        out.append((n & 0x7f) | 0x80)
        n >>= 7
    return bytes(reversed(out))


def write_midi(path: str | Path, events: list[RefEvent],
               bpm: float = 120.0) -> None:
    """Serialize timed chord events to a Type-0 SMF (quarter = 480 ticks)."""
    import smf

    tick_per_s = bpm * 480 / 60.0
    start_t = min((e.time for e in events), default=0.0)
    ev = []
    on_map: dict[int, int] = {}
    for e in sorted(events, key=lambda e: e.time):
        # Both ticks are relative to the earliest start: writing the off
        # unshifted put every note-off start_t seconds too late whenever the
        # first event wasn't at 0, and readers then discarded them as stale.
        on_t = int(round((e.time - start_t) * tick_per_s))
        off_t = int(round((e.time + e.duration - start_t) * tick_per_s))
        for p in sorted(e.pitches):
            ev.append((on_t, 0x90, int(p), 70))
            on_map[p] = on_t
            ev.append((off_t, 0x80, int(p), 0))
    ev.sort(key=lambda x: (x[0], x[1]))
    track = bytearray()
    # The tempo meta must match the rate the ticks were computed at, otherwise
    # every reader (ours and any external player) mis-times the whole song.
    tempo_us = int(round(60_000_000 / max(bpm, 4.0)))
    track += _varlen(0) + bytes([0xFF, 0x51, 0x03]) + tempo_us.to_bytes(3, "big")
    prev = 0
    for (t, kind, p, v) in ev:
        track += _varlen(t - prev) + bytes([kind, p, v])
        prev = t
    track += _varlen(0) + bytes([0xFF, 0x2F, 0x00])
    with open(path, "wb") as f:
        f.write(b"MThd" + (6).to_bytes(4, "big") + (0).to_bytes(2, "big")
                + (1).to_bytes(2, "big") + (480).to_bytes(2, "big"))
        f.write(b"MTrk" + len(track).to_bytes(4, "big") + bytes(track))
    smf_evs = smf.midi_events(path)
    print(f"wrote {path}: {len(smf_evs)} grouped chords, "
          f"last @ {smf_evs[-1].time:.2f}s")


def render(events: list[RefEvent], seconds, sr: int = mf0.SR) -> np.ndarray:
    n = int(seconds * sr)
    audio = np.zeros(n, dtype=np.float64)
    rng = np.random.default_rng(0)
    for ev in events:
        for midi in ev.pitches:
            f0 = 440.0 * 2 ** ((midi - 69) / 12.0)
            start = int(ev.time * sr)
            dur = max(0.08, min(ev.duration or 0.6, seconds - ev.time))
            length = int(dur * sr)
            if start >= n or length <= 0:
                continue
            end = min(start + length, n)
            t = np.arange(end - start) / sr
            tone = np.zeros_like(t)
            for h in range(1, 17):
                if f0 * h > 0.94 * sr / 2:
                    break
                tone += np.sin(2 * np.pi * f0 * h * t) / h
            env = np.exp(-t / 0.9)
            attack = 5
            env[:attack] = np.linspace(0, 1, attack)
            release = 40
            rel = np.exp(-np.arange(release) / (release / 3))
            env[-release:] = np.minimum(env[-release:], np.linspace(rel[0], 0.0001, release))
            if len(tone) > attack + release:
                tone[-release:] *= np.linspace(1, 0, release)
            audio[start:end] += tone * env
    audio += 0.0004 * rng.standard_normal(n)
    peak = np.max(np.abs(audio)) or 1.0
    return audio / peak * 0.9


def print_report(results: list[Verdict], title: str = "Report") -> None:
    counts: dict[str, int] = {}
    for v in results:
        counts[v.label] = counts.get(v.label, 0) + 1
    total = len(results)
    ok = sum(v.is_ok for v in results)
    print(f"\n=== {title} ===")
    print(f"expected events   : {total}")
    print(f"accuracy (chords) : {ok}/{total} = {ok / total * 100:.0f}%")
    for k in ["correct", "missing", "extra", "wrong", "octave", "unexpected"]:
        print(f"  {k:10s}: {counts.get(k, 0)}")
    for v in results:
        if not v.is_ok:
            tag = "!!" if v.label in ("wrong", "unexpected") else "  "
            print(f"  {tag} t={v.time:6.2f}s {v.label:10s} exp={sorted(v.expected)} got={sorted(v.played)} {v.detail}")