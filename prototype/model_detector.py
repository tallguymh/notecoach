"""On-device-style detector: ONNX note-activity model -> DetEvents.

Reuses the prototype's onset + match/verdict layer; only the per-event note
estimation is replaced by the small CRNN (ml/models/note_model.onnx), which is
the kind of model a phone would run under ONNX Runtime.
"""

from __future__ import annotations

import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
ML_DIR = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "ml")
if ML_DIR not in sys.path:
    sys.path.insert(0, ML_DIR)

from data import log_mel  # noqa: E402  (shares the training feature pipeline)

from matcher import DetEvent  # noqa: E402

_MODEL = None


def load_model(path: str):
    global _MODEL
    if _MODEL is None:
        import onnxruntime as ort
        _MODEL = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    return _MODEL


def note_probs(audio: np.ndarray, model_path: str, chunk: int = 512) -> np.ndarray:
    feats = log_mel(audio)                       # (T, 120)
    sess = load_model(model_path)
    T = feats.shape[0]
    out = np.empty((T, 88), dtype=np.float32)
    for s in range(0, T, chunk):
        e = min(s + chunk, T)
        if e - s < 8:
            continue
        logits = sess.run(["note_probs"], {"feats": feats[s:e][None].astype(np.float32)})[0]
        out[s:e] = 1.0 / (1.0 + np.exp(-logits[0]))
    return out


def detect_events_from_probs(probs: np.ndarray, frame_times: np.ndarray,
                             onsets: list[int], *, sr: int = 22050, hop: int = 512,
                             win_start_s: float = 0.02, win_len_s: float = 0.40,
                             thr: float = 0.5) -> list[DetEvent]:
    """Onset-gated aggregation of model probabilities -> note events."""
    if not onsets:
        return []
    hop_s = hop / sr
    events: list[DetEvent] = []
    prev: set[int] = set()
    for i, frm in enumerate(onsets):
        nxt = onsets[i + 1] if i + 1 < len(onsets) else len(frame_times)
        lo = min(frm + int(round(win_start_s / hop_s)), nxt - 2)
        hi = max(lo + 1, min(frm + int(round((win_start_s + win_len_s) / hop_s)), nxt))
        if hi - lo < 1:
            continue
        seg = probs[lo:hi]
        active = {midi for midi in range(88) if seg[:, midi].mean() >= thr}
        played = active - prev
        if 0 < len(played) <= 12:
            events.append(DetEvent(frame_times[max(frm, 0)], {p + 21 for p in played}))
        prev = active
    return events


def extra_onsets(probs: np.ndarray, thr: float = 0.5) -> list[int]:
    """Frames where any note crosses the on-threshold (catches flux misses)."""
    on = (probs >= thr).any(axis=1)
    rising: list[int] = []
    for t in range(1, len(on)):
        if on[t] and not on[t - 1]:
            rising.append(t)
    return rising