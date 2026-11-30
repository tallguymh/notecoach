"""End-to-end evaluation of the ONNX note model on a reference MIDI.

Renders the reference with the *same* data pipeline the model was trained on
(ml/data.render_events), runs the exported ONNX model, and grades the result
with the prototype's onset + match/verdict layer — the exact harness DSP failed
on (11%). Running this tells us whether an on-device-style model beats DSP for
the coach use-case.
"""

from __future__ import annotations

import argparse
import os
import sys

import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROTO = os.path.join(ROOT, "prototype")
for p in (PROTO, os.path.dirname(os.path.abspath(__file__))):
    if p not in sys.path:
        sys.path.insert(0, p)

import data as D
import model_detector as md
import multif0 as mf0
import onset
import synth
from matcher import match
from pipeline import summarize


def run() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("mid", type=str)
    ap.add_argument("--wav", type=str, default=None,
                    help="real recording to test (default: render the MIDI synthetically)")
    ap.add_argument("--model", default=os.path.join(ROOT, "ml", "models", "note_model.onnx"))
    ap.add_argument("--lead-in", type=float, default=0.5)
    ap.add_argument("--thr", type=float, default=0.5)
    args = ap.parse_args()

    ref = synth.events_from_midi(args.mid)
    padded = [synth.midEventShift(e, args.lead_in) for e in ref]
    events = [(e.time, m, 0.8, e.duration) for e in padded for m in e.pitches]
    seconds = padded[-1].time + 2.0 if padded else 2.0
    if args.wav:
        import wave
        with wave.open(args.wav, "rb") as w:
            sr = w.getframerate()
            audio = np.frombuffer(w.readframes(w.getnframes()),
                                  dtype=np.int16).astype(np.float32) / 32768.0
        print(f"loaded {args.wav} sr={sr} dur={len(audio)/sr:.1f}s")
        if sr != D.SR:
            n = int(len(audio) * D.SR / sr)
            audio = np.interp(np.arange(n) * float(sr) / D.SR,
                              np.arange(len(audio)), audio).astype(np.float32)
    else:
        audio = D.render_events(events, seconds, seed=5)
        print(f"rendered {len(audio)/D.SR:.1f}s, notes={sum(len(e.pitches) for e in padded)}")

    frame_times = (np.arange(1 + max(0, (len(audio) - D.N_FFT) // D.HOP)) * D.HOP) / D.SR
    probs = md.note_probs(audio, args.model)
    mag = mf0.frame_magnitude(audio)
    onsets = onset.detect_onsets(onset.spectral_flux(mag), sr=D.SR)
    onsets = sorted(set(onsets) | set(md.extra_onsets(probs, args.thr)))
    detected = md.detect_events_from_probs(probs, frame_times, onsets, thr=args.thr)

    results = match(padded, detected)
    synth.print_report(results, f"MODEL TEST · {os.path.basename(args.mid)}")
    s = summarize(results, len(ref))
    c = s["counts"]
    print(f"accuracy (chords): {s['accuracy']:.0%}  "
          f"[corr={c.get('correct',0)} wrong={c.get('wrong',0)} "
          f"missing={c.get('missing',0)} extra={c.get('extra',0)} "
          f"octave={c.get('octave',0)} unexpected={c.get('unexpected',0)}]")
    print(f"onsets={len(onsets)} expected={len(padded)}")


if __name__ == "__main__":
    run()