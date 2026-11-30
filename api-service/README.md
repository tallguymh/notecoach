# NoteCoach analysis API (cloud provider v1)

Self-hosted `NetSource.Api` for both practice guides:
- **Instrument** — Spotify **Basic Pitch** transcription + the prototype's
  validated `match_loose` scorer → per-chord verdicts.
- **Speech** — **faster-whisper** STT + word-level LCS alignment → per-word
  verdicts (correct / substituted / missing / extra) and line completion.

Nothing AI runs on the client.

## Run
```bash
NOTECOACH_API_KEY=my-secret python -m uvicorn server:app --host 0.0.0.0 --port 8788
# NOTECOACH_API_KEY="" disables auth (dev only)
# WHISPER_MODEL=small  (default: base; larger = slower, more accurate)
```
`--host 0.0.0.0` is required for a phone on the same Wi-Fi to reach it.
Use the Mac's LAN IP (`ipconfig getifaddr en0`), not `127.0.0.1`.

## Endpoints (all require `X-API-Key`)
| Method | Path | Body | Returns |
|---|---|---|---|
| GET | `/health` | — | `{ok, engines}` |
| GET | `/v1/references` | — | `{references:[{id,chords}]}` |
| GET | `/v1/speeches` | — | `{speeches:[{id,title,lines,words}]}` |
| POST | `/v1/transcribe` | `file` | note events |
| POST | `/v1/grade` | `file`, `reference` | per-chord verdicts + score |
| POST | `/v1/recite` | `file`, `speech` | per-word verdicts + transcript |

## Examples
```bash
curl -X POST http://<mac-ip>:8788/v1/grade \
  -H "X-API-Key: my-secret" \
  -F "file=@take.wav" -F "reference=chihiro_part1"

curl -X POST http://<mac-ip>:8788/v1/recite \
  -H "X-API-Key: my-secret" \
  -F "file=@recite.wav" -F "speech=gettysburg_open"
```

## Verified baselines
- Instrument: `chord_accuracy 0.786 (11/14)` · `notes_accuracy 0.949 (37/39)`
  on `bp-out/part1_render.wav` vs `chihiro_part1`.
- Speech: gettysburg_open — clean read `accuracy 0.978 (45/46)`, 2/3 lines;
  take with `mothers/fathers`, dropped "new"/"civil" → `0.891 (41/46)`.

## Adding references / speeches
- Instrument: drop a `.mid` in `prototype/fixtures/` and add it to
  `REFERENCES` in `server.py`.
- Speech: drop a JSON in `prototype/fixtures/speeches/`:
  ```json
  {"id": "my_speech", "title": "…", "lines": ["first line.", "second line."]}
  ```

## Notes
- Client sends mono 16-bit PCM WAV (the Android recorder writes 22.05 kHz).
- Whisper loads lazily on first `/v1/recite` (~15–20 s), then cached.
- `transcribe()` runs Basic Pitch in-process, falling back to its CLI.
