# Offline recognition bench (renderer v2 + flux pipeline)

`renderer2.py` renders real MIDI (the user's actual practice piece,
"River Flows in You") with a *physically realistic* piano model — this fixes
the diagnosed flaw of the original `ml/data.py` renderer (uniform per-partial
decay, near-zero detune, no pedal), whose too-clean audio made the step-2 CRNN
untrainable for density:

  - register-dependent inharmonicity (stiff-string partial stretch),
  - per-partial decay rates — a fresh strike is spectrally bright over dull
    ringing notes; this is the cue that disambiguates pedal play,
  - per-note fixed random detune (a virtual piano's tuning map),
  - sustain-pedal schedules (notes ring past note-off),
  - onset timing jitter, hammer noise, random mic lowpass + noise floor.

`twin.py` holds a Python twin of the app's pipeline at the app's grid
(44100 Hz / frame 4096 / hop 1024): `twin_current` = the shipped salience
reader + segmenter; `TwinV2` = the per-note **spectral-flux** strike detector
shipped as `FluxStrikeDetector.kt` (plus a few candidate knobs).

## Measured (ml/.venv, 3 virtual pianos, first 40 s of the piece)

With the session warm-up mirrored in the twin (the detector calibrates to the
room for up to ~2.1 s after start, ~1 s in a quiet room — the first real-device
session showed a gate-fail-only base tracker starves in hot rooms and storms;
the base now tracks every frame except onset-like spikes):

| scenario             | shipped (salience) | flux v2 (shipped in-app) |
|----------------------|--------------------|--------------------------|
| melody only          | 13-15% recall      | **94%**                   |
| both hands           | 12-14% recall      | **89%**                   |
| both hands + pedal   | 13% recall         | **78%**                   |

(The pre-warm-up ceiling was 99/95/90; the delta is the warm-up eating the
piece's opening, which the app genuinely cannot hear while calibrating.)

"Blind" = no score-informed rescue; in live practice the rescue is always
active (the follower always knows the note it is waiting for). Off-score
strikes: ~1 per 2-3 s (mostly bass picks the follower ignores as
accompaniment).

## Why the old reader failed

Its primitive was *salience* — "the highest note whose harmonic fit clears
half the frame peak". A piano note rings for seconds, so after any higher
note the reading sticks to the stale note while fresh lower melody notes go
unheard; pedal multiplies the stale field. The flux primitive instead asks
"whose harmonic windows just rose", which decaying notes cannot fake.

## Verdict on the "small AI model" question

The bottleneck was never model capacity — it was the acoustic primitive and
the realism of validation data. A synth-only neural model already failed on
real audio once (see ../README.md: CRNN 0/14 chords real-recording) while
this deterministic flux detector, validated on realistic renders, lifts the
practice-critical metrics 6-7x. A neural picker remains a future option
behind the same gate: **train on realistic renders, beat flux v2 on this
bench, then validate on real recordings** — never ship it on synthetic
numbers alone.

Run: `ml/.venv/bin/python ml/bench/bench.py 40` — the renderer now models
mechanical noise too (pedal thumps at every pedal change, release clicks at
note-offs), the failure mode a real evening session taught us.

## Constant sweep (sweep.py) — the shipped config is at the plateau

One-at-a-time sweep over the mech-hardened corpus (18 renders; 3 scenarios x
mechanics on/off x 3 pianos), with the shipped constants as baseline
(**87.3% mean recall, 9.1 offscore**):

| change | recall | offscore | verdict |
|---|---|---|---|
| shipped constants | 87.3% | 9.1 | **plateau** |
| PICK_CONCENTRATION 2.5 / 4.0 | 87.3% | 9.1 / 9.0 | wash |
| RESCUE_FLUX_FRACTION 0.20 | 87.6% | 9.1 | noise-level gain, not shipped |
| GHOST_FLUX_RATIO 0.5 / 0.7 | 87.3% | 9.1 | wash |
| TOL_C_PER_H 3.0 / 5.0 | 86.3% / 87.4% | 9.3 / 9.2 | wash |
| REFRACTORY 0.16 | 87.4% | 8.7 | noise-level, not shipped |
| **FLUX_K 2.5** | **90.3%** | **13.7** | +3pp recall for +4.6 offscore — bad trade for a tutor |
| **FLUX_K 3.5** | **82.6%** | **6.2** | the opposite trade |

The two FLUX_K rows are the **reserved levers for real-piano tuning**: if a
real session turns out to miss soft notes, lower FLUX_K toward 2.5; if it
produces phantoms, raise it toward 3.5. Decide with `replay.py` against a
recorded session, not on synthetic numbers — that is the standing policy.

Run: `ml/.venv/bin/python ml/bench/sweep.py`
