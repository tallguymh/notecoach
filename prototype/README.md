# NoteCoach polyphonic prototype

Validation harness for the "playing coach" feature: can a *phone-scale DSP-only*
algorithm tell, chord by chord, whether the player struck the right notes for
both hands at once? Step 1 of the plan before committing to an on-device ML
model.

## Pipeline

```
audio ──► SFFT magnitude ──► onset detection (spectral flux)
              │                  │
              ▼                  ▼
   event = mean spectrum over the steady slice after each onset
              │
              ▼
   multi-F0 estimate of the newly played chord (open-world)
              │
              ▼
   rhythm-free alignment + verdict: correct / missing / extra / wrong
```

- `multif0.py` — per-frame multi-F0: harmonic-summation salience with matching
  pursuit (`detect_frame`) *or* NNLS over the 88 harmonic-piano templates
  (`detect_frame_nnls`); both experimental.
- `onset.py` — spectral-flux onsets.
- `matcher.py` — event extraction, score matching, verdicts, and a
  reference-aware template verifier (`verifier_accuracy`).
- `synth.py`, `smf.py` — render MIDI reference to synthetic two-hand audio and
  read SMF reference events (same tick/tempo arithmetic as the Android app).
- `pipeline.py` — CLI.

## Usage

```bash
PY=../omr-service/.venv/bin/python
$PY pipeline.py test fixtures/chihiro.mid              # synthetic, pursuit
$PY pipeline.py test fixtures/chihiro.mid --detector nnls
$PY pipeline.py run recording.wav reference.mid        # real recording harness
```

## Measured results (synthetic "One Summer's Day", both hands, 19–25 events)

| configuration | correct |
|---|---|
| {pursuit / nnls / attack-window (0.02–0.10s) / steady-window (0.12–0.35s)} on real onsets | 0–11% |
| perfect onsets + steady window | 33% (0 wrong, rest missed) |
| reference-known template verifier | 0–10% |

Even with *perfect* event timing and *clean synthetic* audio the DSP estimators
miss 2/3 of the notes; when they detect a note it is almost always the right
one, but octave-doubled notes and dense chords are systematically lost to
harmonic coincidence, and overlapping decays corrupt event windows. Real piano
(inharmonicity, hammer noise, pedal, room/phone mic) is strictly harder. A
known-score template verifier can't beat this either, because spectral energy
attribution between close harmonics/octaves is ambiguous without statistical
modelling.

## Conclusion

Classic DSP cannot grade polyphonic piano play reliably. The verdict layer,
onset gating and match/alignment logic carried over here are solid and should
be reused; only the pitch estimator is the blocker. **Step 2 should be the
small, on-device note-activity classifier** (CNN over log-mel frames → 88-way
onset/offset + velocity), trained on synthetic + real piano, running under ONNX
Runtime Mobile; for the hosted/cloud path Basic Pitch is a reasonable v1. The
`pipeline.py run` harness stays useful to score the ML estimator the same way
against the same reference fixtures.