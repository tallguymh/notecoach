# NoteCoach

A patient piano teacher in your pocket. NoteCoach listens while you play a
piece **from memory**, follows along in the score, grades what it hears — and
the moment you drift into the wrong (but similar-sounding) part of the song,
it tells you where you are and where you were supposed to be. That last part
is the point: the failure mode of playing from memory is connecting sections
that were never connected, and only a teacher listening can catch it.

**How it was built:** see [TIMELINE.md](TIMELINE.md) — the full production
timeline: every phase, the real bugs found in testing, and their fixes.

## Quick start

**Use it (Android):** install the APK (`app/build/outputs/apk/debug/app-debug.apk`,
or `adb install -r` it), open Settings, and point it at a server — your own
(see below) or one a friend shares with you (URL + API key, then "Save & test").
Everything else — practice, note detection, grading, drift alerts — runs
**fully on the phone, offline**. The server is only used to sync a song
library and to convert photos of sheet music.

**Run your own server — $0, about 10 minutes, no credit card:** any always-free
VM works (Oracle Cloud Always-Free is the tested path):

```sh
# on the VM, after copying this repo:
./deploy/setup-vm.sh        # installs Docker, generates YOUR API key, starts both services
# then in the app: Settings → Server URL = http://<vm-ip>:8788 (or a free Cloudflare
# tunnel URL, https://api.<your-domain>) + the printed key → Save & test
```

Every instance generates its **own API key**, so you and every other user run
completely independent instances — your library is yours. Full walkthrough,
Cloudflare Tunnel for a permanent HTTPS URL, smoke test, and tester instructions:
`deploy/README.md`, `deploy/TESTERS.md`. Local dev on a Mac (no VM):
`deploy/README.md` → "Local development". No free VM available? Heroku works
too: `./deploy/heroku-deploy.sh` (one Basic dyno + free Postgres, `deploy/README.md`
→ "Fallback host: Heroku").

**Build from source (Android):** `./gradlew :app:assembleDebug` (JDK 21 pinned;
if Gradle can't find the Android SDK, create a gitignored `local.properties`
with `sdk.dir=<path to your Android SDK>`).
**iOS / iPad:** a native SwiftUI port over the same shared Kotlin engine lives
in `ios/` — verified launching and rendering in the iOS simulator, and it
builds for physical devices (free Apple ID signing). See `ios/README.md`.
Not required for the core Android experience.

## The flow

1. **Get music in** — photograph sheet music, import a PDF, import a MIDI
   file, or search public-domain scores online (Wikimedia Commons).
2. Photos/PDFs convert to MIDI in the cloud (Omer OMR); everything lands in
   the in-app editor for review.
3. **(Once per piano)** Settings → "Tune to your piano" records how your
   instrument actually sounds, so detection stays accurate on out-of-tune pianos.
4. **Practice** — the staff follows your playing at *your* tempo (it never
   marks anything missed for being late). Two modes:
   - **Check every note** — per-note verdicts, octave warnings, a session report.
   - **Follow** (switch off) — silent following; it only speaks up on a
     complete drift to a different section ("Drifted — following A5, bar 28;
     you had drifted from C4, bar 12").
   - Section loops drill short passages; the metronome and Hear-note demo
     mute themselves from the mic so they can never grade their own sound.

## How it hears (the interesting part)

- **FluxStrikeDetector** — what note was *just struck*, from per-note
  spectral flux across inharmonicity-stretched harmonic windows. Ringing
  notes and pedal contribute ~zero flux, so pedal, legato repeats and dense
  two-hand textures can't mask a fresh strike (the earlier "highest salient
  note" reader scored 13% melody recall on realistic renders; flux gets
  90-99%). See `ml/bench/` for the offline bench, renderer and replay tool.
- **Score-informed rescue** — the app knows which note it waits for; if that
  note was struck inside a dense spectrum (loud bass, pedal bed), it wins.
- **Wrong-area recovery** — drifts are declared on a run of matching notes
  (4 in check mode, 5 in follow mode), never on coincidence.
- Warm-up: every session's first ~1s calibrates to the room (shown in the UI),
  which is what fixed the real-device ghost-note storm.

## Repository map

| Path | What it is |
|---|---|
| `app/` | Android app (Kotlin, Compose). Audio in `audio/`, following in `engine/`, screens in `ui/`. |
| `shared/` | Kotlin Multiplatform models + network client (Android + iOS shells). |
| `omr-service/` | FastAPI worker: photo quality gate → Oemer (Audiveris fallback) → MIDI. Best-tested module. |
| `api-service/` | FastAPI public backend: song library, job orchestration, Basic Pitch transcription, grading. |
| `prototype/` | The DSP/AI validation harness (honest negative results included). |
| `ml/` | The on-device-model exploration (why a synth-only CRNN failed) and `ml/bench/` — the offline recognition bench + `replay.py`. |
| `deploy/` | Self-host the backend for **$0** — see `deploy/README.md` "Quick start: Oracle Cloud Always-Free" (one script: `deploy/setup-vm.sh`). Also: Heroku fallback (`heroku-deploy.sh`), local Mac dev, Cloudflare Tunnel for a free HTTPS URL, `smoke-test.sh`, `TESTERS.md`. |

## Building & testing

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
# JDK 21 is pinned in gradle.properties. APK: app/build/outputs/apk/debug/
```

```sh
# Cloud services (offline, no Docker needed):
omr-service/.venv/bin/python -m pytest omr-service/tests -q
omr-service/.venv/bin/python -m pytest api-service/tests -q
```

Install on a connected device: `adb install -r app/build/outputs/apk/debug/app-debug.apk`.

## Tuning against a real piano

Practice screen → bug icon (persists while armed, shows "● REC") → play a few
minutes → pull the files:

```sh
adb exec-out run-as com.notecoach.app ls files/diagnostics/
adb exec-out run-as com.notecoach.app cat files/diagnostics/session-<stamp>.wav > real.wav
adb exec-out run-as com.notecoach.app cat files/diagnostics/session-<stamp>.log > real.log
ml/.venv/bin/python ml/bench/replay.py real.wav real.log
```

## Policies worth keeping

- **The AI gate** (`ml/bench/README.md`): a neural recognizer ships only if it
  beats the flux detector on the realistic bench *and* validates on real
  recordings — never on synthetic numbers alone. A synth-only model already
  failed on real audio once.
- **Patient tutor**: time never marks a note missed; the student's tempo is law.
- **Honest recording of negative results** (see `prototype/`, `ml/README.md`).

## License

GNU Affero General Public License (AGPL)—specifically AGPLv3 — see [LICENSE](LICENSE). The backend is self-hostable precisely so no one
has to trust a server with their practice data: run your own instance and the
only network calls are to it.
