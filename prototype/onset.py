"""Onset detection: spectral-flux novelty with adaptive thresholding.

A strike is a sudden broadband energy rise, which shows up as a peak in the
positive part of the per-frame magnitude difference, normalised by frame
energy. We keep local maxima above an adaptive (running-mean) threshold with a
refractory period.
"""

from __future__ import annotations

import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import multif0 as mf0


def spectral_flux(mag: np.ndarray) -> np.ndarray:
    d = np.diff(mag, axis=0, prepend=mag[:1])
    pos = np.clip(d, 0.0, None).sum(axis=1)
    energy = mag.sum(axis=1) + 1e-9
    return pos / energy


def detect_onsets(flux: np.ndarray, sr: int = mf0.SR, hop: int = mf0.HOP,
                  min_gap_s: float = 0.09, thr_factor: float = 2.4) -> list[int]:
    n = len(flux)
    frame_dt = hop / sr
    win = max(3, int(round(0.45 / frame_dt)))
    refractory = max(2, int(round(min_gap_s / frame_dt)))
    onsets: list[int] = []
    for frm in range(n):
        lo = max(0, frm - win)
        hi = min(n, frm + win + 1)
        base = np.concatenate([flux[lo:max(0, frm - 2)], flux[frm + 3:hi]])
        if base.size == 0:
            continue
        m = base.mean()
        before = flux[max(0, frm - 3):frm].max() if frm > 0 else 0.0
        after = flux[frm + 1:frm + 4].max() if frm + 1 < n else 0.0
        if flux[frm] > m * thr_factor and flux[frm] >= before and flux[frm] >= after:
            if not onsets or frm - onsets[-1] >= refractory:
                onsets.append(frm)
    return onsets