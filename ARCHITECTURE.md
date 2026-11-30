# NoteCoach — architecture (cross-platform practice guide)

## Product
An app that guides a person while they practice:
- **Instrument**: tells them when they are playing something incorrectly
  (right/wrong per note, per phrase) — whether they are memorizing or not.
- **Speech**: guides a person who is memorizing a speech (recites a line,
  app confirms whether it matches, highlights deviations).

Platforms: Android, iOS, and desktop (macOS/Windows). Nothing in the pipeline
may hard-depend on a single platform, and AI must work either **on-device** or
through an **API key / provider** — never assume a user is able to link to a
local server running AI.

## AI abstraction
One interface, two (three) providers behind a key:

```
NoteAnalyser
├─ OnDeviceSource   — ONNX Runtime (model: ml/models/note_model.onnx for notes;
│                     later an STT engine for speech). No network, no key.
├─ ApiSource        — cloud provider over HTTPS with an API key:
│                     v1: Basic Pitch (polyphonic notes);
│                     speech STT provider later.
└─ (DevSource)      — local debug routes (file/wav), never shipped to users.
```

Selection at runtime: presence of a provider key → API; otherwise → on-device.
The UI only sees `list[NoteEvent(time, pitches)]` regardless of source.

## Cloud API (runnable today)
- `api-service/server.py` — FastAPI, key-gated. Endpoints:
  - `GET /v1/references`, `GET /v1/speeches` — bundled fixtures.
  - `POST /v1/songs`, `GET /v1/jobs/{id}`, `GET /v1/songs` , `GET /v1/songs/{id}`
    (notes JSON), `GET /v1/songs/{id}/midi`, `PUT /v1/songs/{id}` (edited MIDI + bpm),
    `DELETE /v1/songs/{id}` — the **cloud song library**. Upload page images →
     background OMR ingest (via omr-service) → job → library song.
  - `POST /v1/grade` (audio + reference or library song id → per-chord verdicts + score).
  - `POST /v1/recite` (audio + speech id → word verdicts).
  - Uses Basic Pitch + `match_loose`; reproduces the validated baseline
    (11/14 chords, 95% notes). `X-API-Key` gates everything except `/health`.
- `omr-service/server.py` — FastAPI, key-gated, async OMR worker. Endpoints:
  `POST /omr/jobs` (PNG → job), `GET /omr/jobs/{id}`, `GET /omr/jobs/{id}/midi`.
  Internal-only in the compose network; api-service orchestrates it.
- **Deployment**: `deploy/docker-compose.yml` (public :8788 only) + `deploy/README.md`
  for Oracle Cloud Always-Free (ARM64; Basic Pitch runs on CPU via onnxruntime — no GPU).
- **App contract (next)**: KMP shared `NoteAnalyser` with `NetSource.Api` =
  POST audio + reference_id → summary/verdicts; `NetSource.OnDevice` reserved
  for a future real-data model. Calibration per ARCHITECTURE.md calibration
  section feeds the same endpoint (no per-user retraining on-device).

## Component map
- **Platform UI**: Kotlin Multiplatform + Compose Multiplatform for the three
  targets; shared business logic (exercises, session scoring, metronome,
  memorization progress) in KMP shared code. This keeps a single app body for
  Android/iOS/desktop instead of Android-first code.
- **Audio capture**: platform plugin (Microphone), mono 22.05 kHz (matches both
  the prototype and the model's feature grid).
- **Reference layer**: import MusicXML/MIDI → `list[NoteEvent]` (already built
  in the prototype); speech equivalent is text lines + phoneme alignment.
- **Scoring**: the prototype's `matcher.match` / `summarize` (event-level
  right/wrong per note) is platform-agnostic Python/pseudocode → port to KMP;
  verdict display in the UI.
- **Feature extraction** for on-device analysis: 120-mel log-mel, frame 4096,
  hop 512 @22.05 kHz (identical in training and runtime; already in `ml/data.py`
  and `model_detector.py`).

## Calibration & adaptation (decided)
- **Audio front-end calibration** (one-time, optional): user plays a few notes →
  estimate device/mic gain, noise floor, treble rolloff → per-device gain/EQ/SNR
  compensation applied to the capture path for *both* providers.
- **Passive per-user/per-device bias tracking** (no extra effort): every session
  with a known reference (MIDI/MusicXML = ground truth) feeds an accuracy-bias
  learner (e.g., persistently weak notes, threshold drift). No anxious single
  calibration-take used to retrain the model.
- **Model fine-tuning** uses pooled session data, never one warm-up take.

## Validation gates
1. ✔ DSP prototype — measured (see prototype/README.md and ml/README.md).
2. ✔ Step-2 model on-device path — shelved with data: 0 chords / ~15–18% notes
   on a real phone-mic take even with pause-tolerant (`match_loose`) scoring.
   Cloud is v1.
3. ✔ Cloud baseline — Basic Pitch, 11/14 chords / 95% notes on identical
   rendered audio (~4–5× the custom model). `NetSource.Api` = self-hosted
   Basic Pitch service behind an API key; on-device transcription deferred.
4. ✔ Speech provider — **faster-whisper** (self-hosted, CPU) + word-level LCS
   alignment (`prototype/speech_matcher.py`, ported to `app/.../speech/`
   `SpeechCore.kt`). Verified: clean read 0.978 (45/46 words, 2/3 lines);
   a take with substitutions/drops 0.891. Endpoint `POST /v1/recite`.

## Android app (testable today)
- Single Android (Compose) app is the current test target; the scoring cores
  (`score/ScoreCore.kt`, `speech/SpeechCore.kt`) are pure Kotlin with no Android
  imports, so they migrate to KMP unchanged.
- Screens: Home (cloud library + mic = Record a take, voice = Recite, settings),
  Import (pages → upload → job progress), Editor (fix notes; cloud songs sync back
  as MIDI), Practice (score-following), `TakeScreen` (record → `POST /v1/grade`),
  `ReciteScreen` (record → `POST /v1/recite`), `SettingsScreen` (API URL + key, test connection).
- Cloud sync: Home prefetches `api.songs()` and caches each into
  `ReferenceRepository` under its server id (`.cloud` marker) so practice works offline.
- Capture: `audio/TakeRecorder.kt` → mono 22.05 kHz 16-bit PCM WAV.
- Networking: KMP `shared` `ApiClient` (expect/actual: HttpURLConnection /
  NSURLSession, multipart; JSON via kotlinx.serialization) wrapped by
  `net/ApiClient.kt`.
- MIDI: `midi/MidiParser.kt` (input) and `midi/MidiWriter.kt` (output for
  editor → `/v1/songs/{id}` updates).
- Build: `JAVA_HOME=<temurin-21> ./gradlew :app:assembleDebug` (or
  `scripts/build-apk.sh`).