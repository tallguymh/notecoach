"""Event-based chord matching with settle windows.

Reference = a timed list of chords (both hands merged). Detected = onset
times plus the note-set that newly sounds in the ~250ms after each onset.
Each detected event is graded against the expected chord: correct, missing,
extra, wrong, or octave-displaced. Matching is pitch-first and rhythm-free,
exactly like the on-device score follower but chord-aware.
"""

from __future__ import annotations

import os
import sys
from dataclasses import dataclass, field

from typing import Callable, Optional

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import multif0 as mf0
from multif0 import NOTE_MIN, NOTE_MAX

SETTLE_S = 0.25          # how long after an onset we collect the chord
AHEAD_TOL_S = 0.8        # how far ahead (in time) a detected event may skip
MATCH_TOL_S = 0.6        # max |time difference| for an event to map to a reference chord


@dataclass
class RefEvent:
    time: float
    pitches: set[int]
    duration: float = 0.0


@dataclass
class DetEvent:
    time: float
    pitches: set[int]


@dataclass
class Verdict:
    time: float
    expected: set[int]
    played: set[int]
    label: str = "correct"
    detail: str = ""

    @property
    def is_ok(self) -> bool:
        return self.label == "correct"


def grade(expected: set[int], played: set[int]) -> tuple[str, str]:
    exp, act = set(expected), set(played)
    miss = exp - act
    extra = act - exp

    def octave_of(e: int, a: int) -> bool:
        return abs(e - a) == 12 or (a in (e - 12, e + 12))

    octave_only = (
        miss and extra
        and all(any(octave_of(e, a) for a in extra) for e in miss)
        and all(any(octave_of(e, a) for e in miss) for a in extra)
    )
    if octave_only:
        return "octave", "right notes, wrong octave"
    if not miss and not extra:
        return "correct", ""
    if miss and not extra:
        return "missing", f"missing {sorted(miss)}"
    if not miss and extra:
        return "extra", f"extra {sorted(extra)}"
    return "wrong", f"missing {sorted(miss)}, extra {sorted(extra)}"


def detect_events(mag: np.ndarray, frame_times: np.ndarray,
                  onsets: list[int], *, sr: int = mf0.SR, hop: int = mf0.HOP,
                  steady_start_s: float = 0.12, steady_len_s: float = 0.35,
                  detect: Optional[Callable[[np.ndarray], list[int]]] = None) -> list[DetEvent]:
    """Turn onsets into note events.

    For each onset we average the magnitude spectrum over the steady post-
    attack segment (after the transient settles, until just before the next
    onset) and estimate the note set once from that clean average. Averaging
    removes the per-frame noise/beats that a single frame can't survive with
    several notes decaying simultaneously. Notes already in the average (held
    from a previous chord) stay part of the event; genuinely new strikes are
    the delta versus the previous steady segment.
    """
    if not onsets:
        return []
    hop_s = hop / sr
    events: list[DetEvent] = []
    prev: set[int] = set()
    for i, frm in enumerate(onsets):
        nxt = onsets[i + 1] if i + 1 < len(onsets) else len(frame_times)
        lo = max(frm + 1, frm + int(round(steady_start_s / hop_s)))
        hi = min(frm + int(round((steady_start_s + steady_len_s) / hop_s)), nxt - 1)
        if hi - lo < 1:
            continue
        mean_mag = mag[lo:hi].mean(axis=0)
        cur = set((detect or mf0.detect_frame)(mean_mag))
        played = cur - prev
        if 0 < len(played) <= 12 and all(NOTE_MIN <= p <= NOTE_MAX for p in played):
            events.append(DetEvent(frame_times[frm], played))
        prev = cur
    return events


def match(expected: list[RefEvent], detected: list[DetEvent]) -> list[Verdict]:
    exp = sorted(expected, key=lambda e: e.time)
    results: list[Verdict] = []
    e = 0
    for d in detected:
        while e < len(exp) and exp[e].time + MATCH_TOL_S < d.time:
            results.append(Verdict(exp[e].time, exp[e].pitches, set(), "missing", "skipped"))
            e += 1
        if e >= len(exp):
            results.append(Verdict(d.time, set(), d.pitches, "unexpected", "extra pass"))
            continue
        candidates = [e]
        if e + 1 < len(exp) and exp[e + 1].time <= d.time + AHEAD_TOL_S:
            candidates.append(e + 1)

        def fit(i: int) -> float:
            got = exp[i].pitches
            miss = got - d.pitches
            extra = d.pitches - got
            t = abs(d.time - exp[i].time)
            return len(miss) + len(extra) + 0.3 * t

        best = min(candidates, key=fit)
        label, detail = grade(exp[best].pitches, d.pitches)
        results.append(Verdict(d.time, exp[best].pitches, d.pitches, label, detail))
        e = best + 1
    while e < len(exp):
        results.append(Verdict(exp[e].time, exp[e].pitches, set(), "missing", "never played"))
        e += 1
    return results


def match_loose(expected: list[RefEvent], detected: list[DetEvent], *,
                win_s: float = 6.0, back_s: float = 0.6, tol_s: float = 0.5) -> list[Verdict]:
    """Pause-tolerant follow-along match.

    This is how the real coach UI works: walk the reference chords in order;
    for each one, accept ANY detection that falls within [t - back_s, t + win_s],
    grading it against that chord. Long pauses are free (they just widen the
    gap), so the user can stop mid-piece. Detections that precede the current
    chord (>= back_s early) are counted as unexpected rather than matched.
    """
    exp = sorted(expected, key=lambda e: e.time)
    dets = sorted(detected, key=lambda e: e.time)
    results: list[Verdict] = []
    j = 0
    for e in exp:
        while j < len(dets) and dets[j].time < e.time - back_s:
            results.append(Verdict(dets[j].time, set(), dets[j].pitches, "unexpected", "extra pass"))
            j += 1
        best = None
        bd = 1e9
        k = j
        while k < len(dets) and dets[k].time <= e.time + win_s:
            d = abs(dets[k].time - e.time)
            if d < bd:
                bd, best = d, k
            k += 1
        if best is None:
            results.append(Verdict(e.time, e.pitches, set(), "missing", "not heard within window"))
        else:
            label, detail = grade(e.pitches, dets[best].pitches)
            results.append(Verdict(dets[best].time, e.pitches, dets[best].pitches, label, detail))
            j = best + 1
    while j < len(dets):
        results.append(Verdict(dets[j].time, set(), dets[j].pitches, "unexpected", "extra pass"))
        j += 1
    return results


def _explained(mag: np.ndarray, notes: set[int]) -> float:
    """Fraction of spectral energy the harmonic template of `notes` explains."""
    if not notes or mag.sum() <= 0.0:
        return 0.0
    res = mag.copy()
    tot = float(mag.sum())
    for midi in notes:
        if not (NOTE_MIN <= midi <= NOTE_MAX):
            continue
        f0 = mf0.NOTE_FREQS[midi - mf0.NOTE_MIN]
        grow = mf0._VALID[midi - mf0.NOTE_MIN]
        for f in (f0 * mf0._HARM)[grow]:
            if f >= 0.47 * mf0.SR:
                continue
            c = f / (mf0.SR / mf0.FRAME)
            lo = max(0, int(c - 1))
            hi = min(mag.shape[0] - 1, int(c + 1))
            if hi < lo:
                continue
            res[lo:hi + 1] -= min(res[lo:hi + 1].min(), res[lo:hi + 1].mean())
    return 1.0 - float(max(res.sum(), 0.0)) / tot


def _variants(expected: set[int]) -> list[set[int]]:
    """Nearby hypotheses a player might actually produce around `expected`."""
    out = [set(expected)]
    for m in expected:
        for d in (-1, 1, 2, -2):
            m2 = m + d
            if NOTE_MIN <= m2 <= NOTE_MAX:
                out.append((set(expected) - {m}) | {m2})
        out.append(set(expected) - {m})
        for m2 in (m + 12, m - 12):
            if NOTE_MIN <= m2 <= NOTE_MAX:
                out.append(set(expected) | {m2})
    for m in expected:
        for d in (1, -1, 2, -2):
            m2 = m + d
            if NOTE_MIN <= m2 <= NOTE_MAX:
                out.append(set(expected) | {m2})
    return out


def best_variant(mag: np.ndarray, expected: set[int]) -> set[int]:
    return max(_variants(expected), key=lambda c: _explained(mag, c))


def verifier_accuracy(mag: np.ndarray, frame_times: np.ndarray,
                      reference: list[RefEvent], *,
                      steady_start_s: float = 0.14, steady_len_s: float = 0.45) -> tuple[int, int]:
    """% of score events where the expected chord best explains the audio.

    The number that matters for a practice coach: the score is known, so we
    never need open-world transcription — we test "did the player play exactly
    the expected chord, or a chromatic/octave/missing variant?".
    """
    hop_s = mf0.HOP / mf0.SR
    n = 0
    ok = 0
    for e in reference:
        if not e.pitches:
            continue
        f0 = int(round(e.time / hop_s))
        lo = f0 + int(round(steady_start_s / hop_s))
        hi = min(f0 + int(round((steady_start_s + steady_len_s) / hop_s)), len(frame_times))
        if hi - lo < 1:
            continue
        mm = mag[lo:hi].mean(axis=0)
        n += 1
        if best_variant(mm, set(e.pitches)) == set(e.pitches):
            ok += 1
    return ok, n


def report(results: list[Verdict]) -> dict:
    counts: dict[str, int] = {}
    for v in results:
        counts[v.label] = counts.get(v.label, 0) + 1
    graded = len(results)
    ok = sum(v.is_ok for v in results)
    return {"total_events": graded, "counts": counts, "accuracy": ok / graded if graded else 0.0}