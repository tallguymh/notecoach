# Step 2 — note-activity model (on-device style)

## Goal
Replace the prototype's DSP note picker with a small neural model that can run
on-device (ONNX Runtime) on a phone, and grade piano via the same
onset + match/verdict harness that measured the DSP floor.

## Artifacts
- `data.py` — synthetic two-hand piano renderer + log-mel features + frame
  labels (identical grid to the prototype: 22050 Hz, frame 4096, hop 512,
  120 mel bins, 88 notes, f0 21..108).
- `model.py` — `NoteNet` CRNN: 3× conv2d(32ch, str 2×1) over the time–mel map +
  conv1d mel-projection (stride 8) + GRU(hidden 48) + linear → 88 logits.
  **107,864 params.** Direct-time (no context window needed).
- `train.py` — stochastic per-epoch data, BCE with `pos_weight=20`
  + per-frame note weighting `1 + 3·has_note`, AdamW + cosine LR, 6000 steps,
  ~11 min on CPU. NaN bug found and fixed (uninitialized `np.empty` tails →
  `np.zeros`).
- `export_onnx.py` → `models/note_model.onnx` (opset 17). ORT/Torch parity
  `|Δ|<4e-6`.
- `eval_chihiro.py` — renders (or loads a real `--wav`) a reference MIDI,
  runs the ONNX model, grades with the prototype matcher. IoT harness for the
  real-piano gate.
- `models/note_model.onnx{,.data}` — exported weights (7.5 KB graph +
  430 KB data).

## Results (chihiro.mid, 20 chords / 58 notes)

| method | chords (exact) | notes (event-level) |
|---|---|---|
| DSP pursuit (prototype)  | **11%** | — |
| DSP NNLS (prototype)     | 4%  | — |
| CRNN, best config       | 5/20 = **25%** | ~9% (5/58) |
| CRNN + **real piano take** (pause-tolerant loose match) | 0/14 | ~15–18% (6–7/39)

Real-audio validation used `chihiro_part1.mid` (the compact 14-chord opening,
built with `make_part1.py`, exact notes verified) and the user's phone-mic
recording. Events were graded with `match_loose` (follow-along windows up to a
few seconds, so pauses don't count against the player — the UX the product
needs).

**Apple-to-apples benchmark (identical rendered audio, `match_loose`):**

| engine | chords | notes |
|---|---|---|
| Basic Pitch (pretrained) | **11/14 (79%)** | **37/39 (95%)** |
| NoteNet CRNN (this repo) | 0/14 | 18–21% |

Verdict: the pretrained polyphonic model is ~4–5× accurate on the same input.
The on-device CRNN is not a release transcription engine; cloud v1 is locked.

Best config: flux onsets only, window max of frame-probs in [onset+0.02,
onset+0.42) s, threshold 0.7, sustained notes subtracted. Frame-level training
reaches ~0.9 recall / ~0.15 precision, but event-level success stays stuck at a
few isolated single-note events regardless of threshold, checkpoint, or
including chihiro's own patterns in the training set.

## Diagnosis
The synthetic renderer uses perfectly super-harmonic, exactly aligned tones; in
dense chords the mel magnitude of weak notes is **numerically absorbed** by the
stack (double octaves, unison partials, low-note masking). This is the same
"energy attribution is ambiguous" finding as the DSP step — the frequencies
genuinely don't carry enough signal, so no model size recovers them. Real
pianos untangle this via slight mistuning, attack transients and richer partial
structure that survive mixing into log-mel.

## Recommended path (matches product constraints)
1. **Cloud v1 (API):** pretrained polyphonic transcription (Basic Pitch) as the
   `NetSource.Api` provider — no local model needed, key-based, works on all
   platforms. This is the only thing with acceptable out-of-the-box density.
   The step-2 model's real-recording results (0 chords / ~15% notes) confirm
   this: a small synth-only CRNN is not a release transcription engine.
2. **On-device v2 (later):** revisit with a real-data training campaign (a few
   hours of labelled piano), not two calibration takes. Keep the exported ONNX
   graph + `note_probs`/detect harness as the regression base.
3. **Gate for validation:** Basic Pitch on the same real recording vs the same
   reference (`match_loose`), to set the cloud-baseline number the product
   ships with. Harness ready: `eval_chihiro.py --wav`.