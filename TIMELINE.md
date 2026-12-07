# NoteCoach — Production Timeline

How this project was actually built: the arc, the decisions, and — more
interesting — the real bugs that showed up in testing and how each was fixed.
Commit hashes refer to `master`; "incident" entries are bugs found by actually
running the app against the live server, not code review.

> Secrets note: this file intentionally contains no API keys, keystores, or
> private IPs. Credentials live only on the host (`~/notecoach/.env` on the Pi)
> and in the demo APK.

---

## Phase 0 — Sep 17 → Oct 26: research, prototype, and the pitch-engine decision

This phase predates the git repo (the first commit is Nov 30) — it's
reconstructed from file timestamps, the dev-APK trail in `~/Downloads`
(`notecoach-final*.apk`, 52 builds), and the experiment write-ups that were
later committed as `prototype/README.md`, `ml/README.md`, `ARCHITECTURE.md`,
and `omr-service/bench_omr/README.md`.

### 0.1 — Can DSP alone grade piano? (Sep 17–19, `prototype/`)

Built a phone-scale, DSP-only validation harness before committing to any ML:
spectral-flux onsets → steady-slice spectrum per event → multi-F0
(harmonic-summation matching pursuit *and* NNLS over 88 piano templates) →
rhythm-free alignment and per-chord verdicts, plus a MIDI renderer
(`synth.py`/`smf.py`) to score against ground truth.

**Result (committed in `prototype/README.md`):** even with *perfect* onset
timing and *clean synthetic* audio, the best DSP configuration graded only
**33%** of events correctly — octave-doubled notes and dense chords are
systematically lost to harmonic coincidence, and overlapping decays corrupt
event windows; real phone-mic piano is strictly harder. The known-score
template verifier couldn't beat it either (0–10%): spectral energy attribution
between close harmonics is ambiguous without statistical modelling.
**Verdict: classic DSP cannot grade polyphonic piano play.** But the layers
around the pitch estimator — onset gating, event extraction, the
match/alignment/verdict logic — measured well and were carried straight into
the app; only the pitch estimator was the blocker.

### 0.2 — The ML fork in the road (Sep 18–19, `ml/`)

Two options were trained and benched apple-to-apple on identical rendered
audio of a real piece (Chihiro opening, 14 chords, built with
`make_part1.py`) plus the user's own phone-mic recording, graded with
`match_loose` (follow-along windows of a few seconds, so pauses don't count
against the player — the patient UX the product needs):

| engine | chords | notes |
|---|---|---|
| DSP matching pursuit | 11% | — |
| DSP NNLS | 4% | — |
| NoteNet CRNN (this repo: 3×conv + GRU, **107,864 params**, ~11 min CPU train) | 25% (5/20) | ~9% |
| **Basic Pitch (pretrained, Spotify)** | **79% (11/14)** | **95% (37/39)** |

**Decision:** Basic Pitch is ~4–5× more accurate on the same input, so the
cloud/hosted path locks Basic Pitch as v1 (`POST /v1/grade`), and the small
on-device CRNN stays as the offline-future option — explicitly *not* a
release transcription engine. This is why the app architecture
(`ARCHITECTURE.md`, Sep 26) has one `NoteAnalyser` interface with an
`ApiSource` (Basic Pitch) and an `OnDeviceSource` (ONNX) behind it.

### 0.3 — OMR: from photographed page to score (Sep 26 → Oct 21)

- **Sep 26–27:** architecture doc; a **real photographed sheet-music page**
  (`omr-service/real_page_teaser.png`) transcribed to
  `notecoach_real_transcribed.mid` + `real_page.musicxml` — end-to-end proof
  that a phone photo can become a score.
- **Sep 27:** `preprocess_photo.py` — photo cleanup (EXIF orientation, crop).
- **Oct 3–4:** `bench_omr/` — a proper benchmark harness: renders known
  scores to clean page images, runs the *production* OMR pipeline
  (`oemer_runner.py`, Oemer + Audiveris) exactly as the server does, and
  scores pitch accuracy as LCS vs. ground truth, with an 80% pass threshold
  wired into CI (`pitch_lcs_pct`, `pitch_multiset_pct`, `mean_semitone_diff`).
- **Oct 21:** `quality_gate.py` — rejects low-confidence scans before they
  enter the library.

### 0.4 — On-device iteration: 52 debug builds over adb (Oct 6 → Oct 22)

The app itself was developed by repeatedly building and `adb install`ing to a
physical phone — the `~/Downloads` trail shows `notecoach-debug.apk` (Oct 6),
`notecoach-debug-hq.apk` (Oct 8), then `notecoach-final.apk` …
`notecoach-final52.apk` (Oct 9–22). Named experiments visible in the trail:
**Oct 16 `final28-exif`** and **`final29-fullcrop`** — sheet-photo preprocessing
variants (EXIF rotation vs. full-page crop vs. center crop), each tested
against real photos. By **Oct 26** the build was renamed `NoteCoach-Final-Final.apk`
— the version that went into the Oct 26 app-description PDF and cover images,
and the ancestor of the v0.2.0 release (Nov 30).

### 0.5 — Demo script (Oct 26)

`DEMO.md` written: a 90-second narrated walkthrough (library → practice →
calibration → per-note verdicts → follow/check toggle → the *drift* money
shot: deliberately jumping to a similar-sounding section so the app catches
"you are at note N, you drifted from note M" → section loop). This script is
what the CAC video is cut from.

## Phase 1 — Nov 30: v0.2.0, the first shippable build

| Commit | What happened |
|---|---|
| `667adbf` | **NoteCoach 0.2.0** — patient piano practice tutor: Android app + iOS SwiftUI shell over a shared Kotlin Multiplatform engine (the same detectors/follower/MIDI code on both platforms). Self-hostable $0 backend (FastAPI api-service + Docker omr-service). |
| `61bc10d` | Fixed the red CI pipeline on all pushes (3 jobs: Kotlin tests + lint, Python tests). |
| `c7f8c7a` | Heroku fallback deploy script (one Basic dyno + free Postgres) while VM options were explored. |
| `37c17a1` | `deploy/phone-json-to-library.py` — migrated adb-pulled phone backups into the server library (data portability for testers). |
| `25d5fd6` | iOS port verified running in the simulator (screenshot in README). |
| `ac4c417` | **v0.2.1 fixes:** tolerate bare/blank server URLs (Appetize embeds showed blank-URL crashes), strip leftover Azure deploy remnants. |
| `d0a9a3e` | Rewrote durable-store tests for the Postgres-only path (`DATABASE_URL` set → Postgres; otherwise local library dir). |

Tests at this point: **150 Kotlin + 139 Python**, all green.

## Phase 2 — Dec 4: backend goes live on the Raspberry Pi, public URL, demo lock

| Commit | What happened |
|---|---|
| `7cc5c64` | Pi chosen as the lean API host: `pi-deploy.sh` + `pi-setup.sh` + `requirements-pi.txt`, systemd service, no Docker (heavy ML deps are lazy imports). |
| `85b256e` | **Incident:** `scp` timed out on the flaky home link → switched to tar-over-ssh. |
| `82ecf81` | **Incident:** every request 500'd — FastAPI 0.165's new native OTEL telemetry crashed on a signature skew with the pinned opentelemetry-api 1.46 → telemetry explicitly disabled (`telemetry={... False}` + fallback). |
| `fff405e`–`4f8afb9` | Oracle Cloud Always-Free explored as the public host via OCI CLI scripts (network bootstrap, A1.Flex→E2.1.Micro fallback, 2 GB swap on 1 GB shapes); later deprioritized — tenancy deleted. |
| `62b7f7c`, `6afbaad` | cloudflared quick tunnel, then a *named* tunnel (`https://api.<domain>`) for a stable URL. |
| `291811c`, `d0634ea` | Migrated to **zrok v2** public shares as the active URL (no domain needed): systemd `zrok-share` service, headless. |
| `1a157ea` | **Incident:** uvicorn 404s — service `WorkingDirectory` must be `api-service/` so `server.py` is on CWD. |
| `6d587af` | Demo APK support: `-PnotecoachApiUrl=… -PnotecoachApiKey=…` → `BuildConfig` defaults; **empty in public builds, never committed**. |
| `343e781` | Feature: single-active-session demo lock (`NOTECOACH_SINGLE_SESSION=1`, server-side; 423 `no_session`/`in_use` + explicit `POST /v1/session`, TTL 180 s, release endpoint). |
| `cd9b0c7` | **Incident (self-lock):** implicit session acquire meant a client's first request auto-took the slot and its second request locked itself out with 423. Fixed: sessions are only created by explicit `POST /v1/session`. Added `vm-lean-*` deploy scripts for a 2 vCPU/2 GB VM. |

Pi hardening (not all in git history, done via `ssh`): ufw deny-incoming, SSH
key-only from LAN subnets, `PasswordAuthentication no`, port 8788 restricted to
private ranges, IPv6 firewalled, password login verified rejected.

## Phase 3 — Dec 5: demo polish, stability, signing

| Commit | What happened |
|---|---|
| `4a22569` | **Incident:** demo session id was lost between calls (new client per call → re-acquire → 409). Fixed: `AppState` caches one `ApiClient` per (url, key). Verified live: one device 200s, second device 423/409, release works. |
| `56557e3` | zrok share pinned to a **reserved name** (`zrok create name notecoach-demo` + `-n public:notecoach-demo`) → stable `https://notecoach-demo.shares.zrok.io` that survives Pi reboots (random share ids could change on reboot). `smoke-test.sh` now acquires/releases the demo slot itself. |
| `d2a3fef` | **Incident:** `GET /v1/speeches` → HTTP 500. Root cause: macOS AppleDouble `._*.json` metadata files landed in the fixtures dir via the deploy tarball; `read_text()` hit `UnicodeDecodeError` on byte `0xa3`. Fixed: skip `._*`, per-file parse guard (listing can't 500), corrupt speech detail → 404; regression tests (22/22 pass); deploy tars now exclude `._*`/`.DS_Store`; `.gitignore ._*`. Verified live through the public URL: 200 with the Gettysburg fixture listed. |
| `b0975a4` | **Incident:** "in use on another device" when the *same* phone restarted — the session id lived only in process memory while the server slot was still held (Home screen polls every 15 s, heartbeating the TTL). Fixed with a **stable persisted device id** (`device_id` pref / iOS UserDefaults, sent on acquire): same device re-attaches to its own slot (same session id, 200) instead of 409; a genuinely different device still gets 409. Regression test included; verified live. |
| `5b2f17a` | License changed MIT → **AGPLv3** (project owner's call). |
| `c66c78b` | Optional **release signing**: `release` build type signs only when `NOTECOACH_KEYSTORE*` env vars or a gitignored `keystore.properties` exist (public/CI builds stay unsigned; keystores gitignored). `scripts/build-apk.sh release` forwards `-P` props. Signed demo APK: cert `CN=NoteCoach Demo…`, verified with `apksigner`. |

## Phase 4 — Dec 6: judging distribution, multi-session, search fix, v0.2.2

| Commit | What happened |
|---|---|
| `32f9e32` | **Multi-session demo lock**: `NOTECOACH_MAX_SESSIONS` (default 1, 0 = unlimited) replaces the hard-coded single slot; same-device re-attach works per slot. Deployed to the Pi with `MAX_SESSIONS=2` and verified live through the public URL: devices A+B acquire concurrently (200), a third gets 409, both can use the API simultaneously; smoke test ALL PASS. Sessions are in-memory dict entries and grading runs on-device, so extra sessions cost ~zero Pi RAM. `vm-lean-setup.sh` provisions the future Oracle VM with `MAX_SESSIONS=4`. |
| `8a88356` | **Incident:** "Search online" crashed / returned nothing. Two bugs, both verified against the live Commons API: (1) `LazyColumn` nested in a scrollable `Column` → Compose infinite-height crash on render; (2) query used `filetype:audio`, which matches only .ogg/.wav recordings (0 MIDI hits) → switched to `filemime:audio/midi`. Also hardened JSON parsing in the Commons client. Signed demo APK rebuilt (same keystore) for Firebase/Appetize. |
| `c4375d5` | **v0.2.2 release**: version bump; public APK built blank (dex scan: 0 URL/key matches) and published to GitHub Releases as `v0.2.2` with release notes; demo APK stays off GitHub (embedded key). |

Judging distribution set up same day: **Firebase App Distribution** (signed demo APK, sha `f7e20a8e…`), **Appetize** (browser demo, no mic), Google Drive link — testers pick one; the live backend stays `https://notecoach-demo.shares.zrok.io`.

iOS progress same day: full simulator run (xcodegen + xcodebuild, Kotlin
`Shared.framework` via preBuild Gradle step) — app builds, installs, launches,
renders Library/Scan/Settings; pre-configured with the demo server. Physical
iPhone install hits an Apple-side Xcode 26.4 bug ("Install Application not
available", DVTCoreDevice code 4) on devices running iOS newer than the SDK —
Developer Mode verified ON, signing fine; fix is Xcode ≥ 26.6/27 via a macOS
update. iOS remains a bonus; the submitted platform is Android.

## How it's verified continuously

- **CI (`.github/workflows/ci.yml`)**: Kotlin unit tests + lint, Python tests (api-service + omr-service) on every push — green on `master`.
- **Counts:** 150 Kotlin + 144 Python tests, incl. session-lock semantics (5 tests), speeches/AppleDouble regression, tempo-invariant, OMR merge/quality gates.
- **Live smoke test:** `deploy/smoke-test.sh <url> <key>` → health, key enforcement (401 without), session acquire, library list, song detail, MIDI download (`MThd`) — ALL PASS against the public URL.
- **On-device:** demo APK installed on a physical phone; sync pulled the library through the zrok URL; session-lock behavior observed in server logs.

## Live state (as of 2026-12-06)

- Public API: `https://notecoach-demo.shares.zrok.io` (reserved zrok name → stable), key-gated, demo lock on with **2 concurrent sessions** (`NOTECOACH_MAX_SESSIONS=2`).
- Host: Raspberry Pi ("Homelab"), lean api-service as systemd `notecoach-api`, `zrok-share` service, firewalled, key-only SSH.
- Demo APK (signed, URL+key baked in): distributed via Firebase App Distribution / Appetize for judging; the APK attached to GitHub Releases (`v0.2.0`, `v0.2.1`) is the **blank** public build — dex-scanned clean.
- Repo: public, `master`, AGPLv3 — releases: v0.2.0, v0.2.1, v0.2.2 (public blank APKs).

## Roadmap / known next steps

1. Migrate the API host from the Pi to a small cloud VM (scripts ready: `deploy/vm-lean-deploy.sh`) when credentials are available.
2. Congressional App Challenge certificate steps: public repo ✓, CAC entry, public deploy ✓ (zrok URL + APK links), Hackatime ≥ 1 h, certification form; Capitol gallery PR after the above.
3. iOS on a physical device once the Mac is on macOS ≥ 26.6 + Xcode ≥ 26.6/27 (or via TestFlight with a paid Apple Developer account).
4. Vercel-style serverless front was evaluated: viable for the API layer only with Postgres/Blob + the Pi kept as OMR/whisper worker — deferred; Pi + zrok is simpler and already live.
