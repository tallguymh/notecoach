"""End-to-end polyphonic prototype.

Commands:
  python pipeline.py test <reference.mid> [--bpm BPM]
      Render the MIDI to synthetic two-hand audio, run detection + matching,
      and report chord-level accuracy against the reference (ground truth).
  python pipeline.py run <audio.wav> <reference.mid> [--sr SR] [--bpm BPM]
      Run the same pipeline on a real recording (e.g. from your phone) and
      grade it against the reference MIDI. This is the harness to use for
      testing with an actual piano before any ML is involved.

The matcher is rhythm-free (you play your own tempo); it judges which notes,
in which order, chord by chord.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import wave
from pathlib import Path

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import multif0 as mf0
import onset
import synth
from matcher import detect_events, match, verifier_accuracy


def analyze(audio: np.ndarray, reference: list, *, sr: int = mf0.SR,
            detector: str = "pursuit", model_path: str | None = None,
            thr: float = 0.5) -> list:
    mag = mf0.frame_magnitude(audio)
    frame_times = (np.arange(mag.shape[0]) * mf0.HOP) / sr
    flux = onset.spectral_flux(mag)
    onsets = onset.detect_onsets(flux, sr=sr)
    if detector == "model":
        import model_detector as md
        if model_path is None:
            model_path = os.path.join(
                os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                "ml", "models", "note_model.onnx")
        probs = md.note_probs(audio.astype(np.float32), model_path)
        onsets = sorted(set(onsets) | set(md.extra_onsets(probs, thr)))
        detected = md.detect_events_from_probs(probs, frame_times, onsets, thr=thr)
        return match(reference, detected)
    detect = mf0.detect_frame_nnls if detector == "nnls" else mf0.detect_frame
    detected = detect_events(mag, frame_times, onsets, sr=sr, detect=detect)
    return match(reference, detected)


def load_wav(path: Path, target_sr: int) -> np.ndarray:
    with wave.open(str(path), "rb") as w:
        raw = np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16)
        native_sr = w.getframerate()
    n = len(raw)
    if native_sr != target_sr:
        out_n = int(n * target_sr / native_sr)
        raw = np.interp(np.linspace(0, n - 1, out_n), np.arange(n), raw.astype(np.float64))
    return raw / 32768.0


def summarize(results: list, reference_events: int) -> dict:
    counts: dict[str, int] = {}
    for v in results:
        counts[v.label] = counts.get(v.label, 0) + 1
    total = len(results)
    ok = sum(v.is_ok for v in results)
    return {
        "reference_events": reference_events,
        "total_events": total,
        "accuracy": round(ok / total, 3) if total else 0.0,
        "counts": counts,
        "events": [
            {"time_s": round(v.time, 2), "label": v.label,
             "expected": sorted(v.expected), "played": sorted(v.played), "detail": v.detail}
            for v in results
        ],
    }


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    sub = ap.add_subparsers(dest="cmd", required=True)

    t = sub.add_parser("test", help="render MIDI to synthetic audio and grade it")
    t.add_argument("mid", type=Path)
    t.add_argument("--bpm", type=float, default=None)
    t.add_argument("--lead-in", dest="lead_in", type=float, default=0.5)
    t.add_argument("--detector", choices=["pursuit", "nnls", "model"], default="pursuit")
    t.add_argument("--model", dest="model_path", type=str, default=None)
    t.add_argument("--thr", type=float, default=0.5)

    r = sub.add_parser("run", help="grade a real audio recording against a MIDI reference")
    r.add_argument("wav", type=Path)
    r.add_argument("mid", type=Path)
    r.add_argument("--sr", type=int, default=22050)
    r.add_argument("--bpm", type=float, default=None)

    args = ap.parse_args()
    ref = synth.events_from_midi(args.mid, bpm=args.bpm)

    if args.cmd == "test":
        lead_in = args.lead_in
        padded = [synth.midEventShift(e, lead_in) for e in ref]
        audio = synth.render(padded, ref[-1].time + lead_in + 2.0)
        ref_matched = padded
        title = f"SYNTH TEST · {args.mid.name}"
    else:
        audio = load_wav(args.wav, args.sr)
        ref_matched = ref
        title = f"REAL RECORDING · {args.wav.name}"

    results = analyze(audio, ref_matched, sr=args.sr if args.cmd == "run" else mf0.SR,
                      detector=getattr(args, "detector", "pursuit"),
                      model_path=getattr(args, "model_path", None),
                      thr=getattr(args, "thr", 0.5))
    synth.print_report(results, title)
    if args.cmd == "test":
        mag = mf0.frame_magnitude(audio)
        frame_times = (np.arange(mag.shape[0]) * mf0.HOP) / mf0.SR
        ok, n = verifier_accuracy(mag, frame_times, ref_matched)
        print(f"verifier (score-known)   : {ok}/{n} = {100 * ok / max(n, 1):.0f}%")
    summary = summarize(results, len(ref))
    summary.update({"detected_onsets": len(_onsets(audio, args)), "audible_seconds": round(len(audio) / args.sr if args.cmd == "run" else len(audio) / mf0.SR, 2)})
    print(json.dumps(summary, indent=2))


def _onsets(audio: np.ndarray, args: argparse.Namespace) -> list:
    sr = args.sr if args.cmd == "run" else mf0.SR
    mag = mf0.frame_magnitude(audio)
    return onset.detect_onsets(onset.spectral_flux(mag), sr=sr)


if __name__ == "__main__":
    main()