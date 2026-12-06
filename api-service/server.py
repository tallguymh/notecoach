"""NoteCoach cloud backend (library + transcription API).

Self-hosted service (Oracle Always Free / any Docker host) that is the app's
single entry point:

- **Song library** — upload photos of sheet music, the service runs Oemer
  (via the companion omr-service) in the background and adds the recognized
  song to your library. Songs are stored as MIDI + metadata, listed, fetched
  as note events, updated, and deleted through `/v1/songs`.
- **Instrument** — Spotify Basic Pitch transcription + the prototype's
  validated `match_loose` scorer → per-chord verdicts against a library song
  (or a bundled fixture).
- **Speech** — faster-whisper STT + word-level LCS alignment → per-word
  verdicts and line completion.

Nothing AI runs on the client; the user only uploads photos.

Endpoints
---------
GET    /health                liveness
POST   /v1/songs              upload photos -> background OMR -> library song (returns job_id)
GET    /v1/jobs/                list active OMR jobs (progress check)
GET    /v1/jobs/{job_id}      OMR job status
GET    /v1/jobs/{job_id}/cancel   stop a background OMR job (takes effect between pages)
GET    /v1/songs              list library
GET    /v1/songs/{id}         song as note events (title, bpm, notes)
GET    /v1/songs/{id}/midi    raw MIDI file
PUT    /v1/songs/{id}         replace a song's MIDI (+ bpm) after on-device edits
POST   /v1/songs/{id}/rename  change a song's title
DELETE /v1/songs/{id}         delete a song
GET    /v1/references         bundled sample references
GET    /v1/speeches           bundled speeches
POST   /v1/transcribe         audio -> note events
POST   /v1/grade              audio + reference (library song id or fixture) -> verdicts
POST   /v1/recite             audio + speech -> word verdicts

Auth: `X-API-Key` header must match the `NOTECOACH_API_KEY` env var
(defaults to a dev key; set to "" to disable auth locally).

Run:
    NOTECOACH_API_KEY=... uvicorn server:app --port 8788
"""

from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from pathlib import Path

import numpy as np

_candidate = Path(__file__).resolve().parent
ROOT = _candidate
while not (ROOT / "prototype").is_dir():
    parent = ROOT.parent
    if parent == ROOT:
        break
    ROOT = parent
PROTO = ROOT / "prototype"
for p in (str(PROTO), str(ROOT / "api-service")):
    if p not in sys.path:
        sys.path.insert(0, p)

from fastapi import FastAPI, File, Form, HTTPException, Request, Response, UploadFile  # noqa: E402
from fastapi.concurrency import run_in_threadpool  # noqa: E402
from fastapi.responses import JSONResponse  # noqa: E402

import synth  # noqa: E402
import smf  # noqa: E402
from matcher import DetEvent, match_loose  # noqa: E402
import speech_matcher  # noqa: E402

API_KEY = os.environ.get("NOTECOACH_API_KEY", "dev-key-notecoach")
OMR_URL = os.environ.get("NOTECOACH_OMR_URL", "http://127.0.0.1:8787").rstrip("/")
OMR_KEY = os.environ.get("NOTECOACH_OMR_KEY", API_KEY)
# How long to keep polling an omr-service job before giving up. Recognition
# needs minutes per page, and the container-app ingress forbids one request
# staying open that long, so the work runs as an omr-service job and we poll.
OMR_JOB_TIMEOUT = float(os.environ.get("NOTECOACH_OMR_JOB_TIMEOUT", "3600"))
LIBRARY_DIR = Path(os.environ.get(
    "NOTECOACH_LIBRARY_DIR", str(ROOT / "api-service" / "data" / "library")))
# Optional durable backing store: any Postgres URL (Heroku sets DATABASE_URL
# itself). Heroku dynos have an ephemeral filesystem, so when this is set the
# library is mirrored to Postgres and restored on startup. Without it the
# library is local-only — which is what the Docker/VM deployment uses (a
# named volume), so persistence there needs no extra store.
DATABASE_URL = os.environ.get("NOTECOACH_DATABASE_URL", "") or os.environ.get("DATABASE_URL", "")
_LIBRARY_EXT = ("mid", "json")
_pg_conn = None


# ----- Postgres durable store (Heroku fallback; Heroku filesystem is ephemeral) -----

def _pg():
    """Lazy Postgres connection, or None when persistence is off."""
    global _pg_conn
    if not DATABASE_URL:
        return None
    if _pg_conn is None:
        import psycopg  # lazy: optional dep
        _pg_conn = psycopg.connect(DATABASE_URL, autocommit=True)
        with _pg_conn.cursor() as cur:
            cur.execute(
                "CREATE TABLE IF NOT EXISTS nc_library (name text PRIMARY KEY, data bytea NOT NULL)"
            )
    return _pg_conn


def _pg_put(song_id: str) -> None:
    conn = _pg()
    if conn is None:
        return
    try:
        with conn.cursor() as cur:
            for ext in _LIBRARY_EXT:
                path = LIBRARY_DIR / f"{song_id}.{ext}"
                if path.exists():
                    cur.execute(
                        "INSERT INTO nc_library (name, data) VALUES (%s, %s) "
                        "ON CONFLICT (name) DO UPDATE SET data = EXCLUDED.data",
                        (f"{song_id}.{ext}", psycopg_binary(path.read_bytes())),
                    )
    except Exception:  # noqa: BLE001  (best-effort mirror)
        pass


def _pg_drop(song_id: str) -> None:
    conn = _pg()
    if conn is None:
        return
    try:
        with conn.cursor() as cur:
            cur.execute("DELETE FROM nc_library WHERE name LIKE %s", (f"{song_id}.%",))
    except Exception:  # noqa: BLE001
        pass


def _pg_restore() -> None:
    conn = _pg()
    if conn is None:
        return
    LIBRARY_DIR.mkdir(parents=True, exist_ok=True)
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT name, data FROM nc_library")
            for name, data in cur.fetchall():
                if "/" in name:
                    continue
                try:
                    (LIBRARY_DIR / name).write_bytes(bytes(data))
                except Exception:  # noqa: BLE001
                    continue
    except Exception:  # noqa: BLE001
        pass


def psycopg_binary(data: bytes):
    import psycopg
    return psycopg.Binary(data)


REFERENCES: dict[str, Path] = {
    "chihiro": PROTO / "fixtures" / "chihiro.mid",
    "chihiro_part1": PROTO / "fixtures" / "chihiro_part1.mid",
}
SPEECHES_DIR = PROTO / "fixtures" / "speeches"
_ref_cache: dict[str, list] = {}
_speech_cache: dict[str, dict] = {}
_whisper = None

# Default tempo applied to OMR results (Oemer doesn't read the scan's tempo).
DEFAULT_BPM = 120
# Seconds of silence padded between stitched pages.
PAGE_GAP_S = 2.0
_ID_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")

def _make_app() -> FastAPI:
    # FastAPI >= 0.165 enables native OTEL telemetry by default; that path calls
    # opentelemetry's get_logger with a signature newer than the pinned
    # opentelemetry-api, so it crashes on every request. Telemetry is off.
    try:
        return FastAPI(
            title="NoteCoach cloud API",
            version="0.2.0",
            telemetry={"tracing": False, "metrics": False, "logs": False},
        )
    except TypeError:  # older FastAPI without the telemetry= parameter
        return FastAPI(title="NoteCoach cloud API", version="0.2.0")


app = _make_app()


@app.on_event("startup")
def _startup() -> None:
    # Restore the library from durable storage (no-op when persistence is off).
    _pg_restore()


async def require_key(request: Request) -> None:
    if not API_KEY:
        return
    key = request.headers.get("X-API-Key", "")
    if key != API_KEY:
        raise HTTPException(status_code=401, detail="invalid or missing X-API-Key")


# ----- demo session lock ------------------------------------------------------
# Enabled with NOTECOACH_SINGLE_SESSION=1. While enabled, at most
# NOTECOACH_MAX_SESSIONS (default 1; 0 = unlimited) concurrent client sessions
# may use the API; others get 409 on acquire / 423 {"detail":"in_use"} on use.
# Sessions expire after NOTECOACH_SESSION_TTL seconds of silence.
SINGLE_SESSION = os.environ.get("NOTECOACH_SINGLE_SESSION", "") == "1"
SESSION_TTL = float(os.environ.get("NOTECOACH_SESSION_TTL", "180"))
MAX_SESSIONS = int(os.environ.get("NOTECOACH_MAX_SESSIONS", "1"))
_sess_lock = threading.Lock()
_active_sessions: dict[str, dict] = {}  # sid -> {"last_seen": float, "device": str}


def _expire_sessions(now: float) -> None:
    """Drop idle-expired sessions. Caller must hold _sess_lock."""
    stale = [sid for sid, s in _active_sessions.items()
             if now - s["last_seen"] >= SESSION_TTL]
    for sid in stale:
        _active_sessions.pop(sid, None)


def _session_acquire(device: str = "") -> str:
    with _sess_lock:
        now = time.time()
        _expire_sessions(now)
        if device:
            for sid, s in _active_sessions.items():
                if s["device"] == device:
                    # Same device re-attaching (app restarted / new process): hand
                    # back the slot it already owns instead of locking it out.
                    s["last_seen"] = now
                    return sid
        if MAX_SESSIONS > 0 and len(_active_sessions) >= MAX_SESSIONS:
            holder = next(iter(_active_sessions), "")
            raise HTTPException(status_code=409, detail="in_use",
                                headers={"X-Session-Id": holder})
        sid = uuid.uuid4().hex[:16]
        _active_sessions[sid] = {"last_seen": now, "device": device}
        return sid


async def require_auth(request: Request) -> None:
    """API key + (in demo single-session mode) the active-session check."""
    await require_key(request)
    await require_session(request)


async def require_session(request: Request) -> None:
    """Enforce the single-session lock on every /v1/* endpoint except /v1/session.

    Sessions are ONLY created by POST /v1/session — never implicitly here —
    otherwise a client whose first request auto-took the slot would lock itself
    out on its second request (it never learned the auto-assigned id).
    """
    if not SINGLE_SESSION:
        return
    with _sess_lock:
        _expire_sessions(time.time())
        active = set(_active_sessions)
    if not active:
        raise HTTPException(status_code=423, detail="no_session")
    sid = request.headers.get("X-Session-Id", "")
    if sid not in active:
        raise HTTPException(status_code=423, detail="in_use",
                            headers={"X-Session-Id": next(iter(active), "")})
    with _sess_lock:
        if sid in _active_sessions:  # may have expired between the two locks
            _active_sessions[sid]["last_seen"] = time.time()  # heartbeat on valid use
    request.state.session_id = sid


@app.post("/v1/session")
async def session_endpoint(request: Request, body: dict | None = None) -> dict:
    await require_key(request)
    device = (body or {}).get("device", "") if isinstance(body, dict) else ""
    if not SINGLE_SESSION:
        return {"session_id": "", "single_session": False}
    try:
        sid = _session_acquire(device)
    except HTTPException as e:
        return JSONResponse(status_code=409, content={"detail": "in_use"},
                            headers=e.headers)
    return {"session_id": sid, "single_session": True, "ttl": SESSION_TTL,
            "max_sessions": MAX_SESSIONS}


@app.post("/v1/session/release")
async def session_release(request: Request) -> dict:
    await require_key(request)
    if not SINGLE_SESSION:
        return {"released": False}
    with _sess_lock:
        sid = request.headers.get("X-Session-Id", "")
        if sid in _active_sessions:
            _active_sessions.pop(sid, None)
            return {"released": True}
    return {"released": False}


def _reference(name: str) -> list:
    """Reference note events: a library song, else a bundled fixture."""
    if name in REFERENCES:
        if name not in _ref_cache:
            _ref_cache[name] = synth.events_from_midi(REFERENCES[name])
        return _ref_cache[name]
    if _ID_RE.match(name) and _lib_meta(name):
        return _events_for(name)
    raise HTTPException(status_code=404, detail=f"unknown reference: {name}")


# ----- song library -----


def _lib_midi_path(song_id: str) -> Path:
    return LIBRARY_DIR / f"{song_id}.mid"


def _lib_meta_path(song_id: str) -> Path:
    return LIBRARY_DIR / f"{song_id}.json"


def _lib_meta(song_id: str) -> dict | None:
    path = _lib_meta_path(song_id)
    if not path.exists():
        return None
    try:
        meta = json.loads(path.read_text())
    except Exception:  # noqa: BLE001
        return None
    if not meta.get("id"):
        return None
    return meta


def _require_song(song_id: str) -> tuple[dict, Path]:
    if not _ID_RE.match(song_id):
        raise HTTPException(status_code=404, detail="unknown song")
    meta = _lib_meta(song_id)
    if meta is None:
        raise HTTPException(status_code=404, detail=f"unknown song: {song_id}")
    midi = _lib_midi_path(song_id)
    if not midi.exists():
        raise HTTPException(status_code=500, detail="song midi missing")
    return meta, midi


def _events_for(song_id: str) -> list:
    """Note events for a library song, in seconds as they were written.

    Deliberately *not* scaled by the stored tempo: every writer in the system
    (``synth.write_midi`` and the app's MidiWriter) emits a tempo meta event
    that matches its tick rate, so the reader already returns true seconds.
    Re-scaling here by ``120 / bpm`` double-applied the tempo and silently
    stretched every song whose bpm wasn't 120.
    """
    _, midi = _require_song(song_id)
    return synth.events_from_midi(midi)


def _create_song(title: str, midi_bytes: bytes, source: str = "omr",
                 bpm: int = DEFAULT_BPM, page_count: int = 0) -> str:
    LIBRARY_DIR.mkdir(parents=True, exist_ok=True)
    song_id = uuid.uuid4().hex[:12]
    tmp = LIBRARY_DIR / f".{song_id}.tmp"
    tmp.write_bytes(midi_bytes)
    note_events = synth.events_from_midi(tmp)
    # The meter rides along in the MIDI's time-signature meta (music21 writes
    # it from the recognized MusicXML), so the app can draw real barlines for
    # 3/4 or 5/4 instead of assuming four beats. Songs without one stay 4/4.
    try:
        time_sig = smf.read_time_signature(tmp) or (4, 4)
    except Exception:  # noqa: BLE001 -- meter is decoration; never fail the import
        time_sig = (4, 4)
    tmp.unlink(missing_ok=True)
    meta = {
        "id": song_id,
        "title": (title or "Untitled").strip()[:120] or "Untitled",
        "bpm": max(20, min(400, int(bpm))),
        "beats_per_bar": int(time_sig[0]),
        "beat_unit": int(time_sig[1]),
        "notes": sum(len(e.pitches) for e in note_events),
        "source": source,
        "page_count": int(page_count),
        "created_at": round(time.time(), 3),
    }
    _lib_midi_path(song_id).write_bytes(midi_bytes)
    _lib_meta_path(song_id).write_text(json.dumps(meta, indent=2))
    _pg_put(song_id)
    return song_id


def _song_meta_list() -> list[dict]:
    if not LIBRARY_DIR.exists():
        return []
    out = []
    for f in LIBRARY_DIR.glob("*.json"):
        try:
            meta = json.loads(f.read_text())
        except Exception:  # noqa: BLE001
            continue
        if meta.get("id") and _lib_midi_path(meta["id"]).exists():
            out.append(meta)
    return sorted(out, key=lambda m: m.get("created_at", 0), reverse=True)


# ----- background OMR ingest jobs -----

JOBS: dict[str, dict] = {}
JOBS_LOCK = threading.Lock()


def _omr_error_detail(resp, fallback: str) -> str:
    """Pull a human-readable message out of an omr-service error response."""
    detail = f"{fallback} (HTTP {resp.status_code})"
    try:
        body = resp.json()
        inner = body.get("detail") if isinstance(body, dict) else None
        if isinstance(inner, dict) and inner.get("message"):
            detail = str(inner["message"])
        elif isinstance(inner, str):
            detail = inner
    except ValueError:
        if resp.text:
            detail = resp.text[:500]
    return detail


def _omr_convert(image_bytes: bytes) -> bytes:
    """Run one page through omr-service and return MIDI bytes.

    Recognition takes minutes -- longer than the container-app ingress allows a
    single request to run -- so we use omr-service's async job API: submit the
    page, poll the (fast) status endpoint, then download the finished MIDI. No
    individual HTTP request stays open long enough to hit the ingress timeout.
    """
    try:
        import httpx
    except ImportError:  # pragma: no cover
        raise HTTPException(status_code=500, detail="httpx not installed")
    key = {"X-API-Key": OMR_KEY}
    try:
        with httpx.Client(timeout=60, follow_redirects=True) as client:
            submit = client.post(
                f"{OMR_URL}/omr/jobs",
                content=image_bytes,
                headers={**key, "Content-Type": "application/octet-stream"},
            )
            if submit.status_code != 200:
                raise HTTPException(status_code=502, detail=_omr_error_detail(submit, "OMR submit failed"))
            job_id = (submit.json() or {}).get("job_id")
            if not job_id:
                raise HTTPException(status_code=502, detail="OMR did not return a job id")

            deadline = time.time() + OMR_JOB_TIMEOUT
            while True:
                poll = client.get(f"{OMR_URL}/omr/jobs/{job_id}", headers=key)
                if poll.status_code != 200:
                    raise HTTPException(status_code=502, detail=_omr_error_detail(poll, "OMR status failed"))
                body = poll.json() or {}
                status = body.get("status")
                if status == "done":
                    break
                if status in ("failed", "error"):
                    raise HTTPException(status_code=502, detail=body.get("error") or "OMR failed")
                if time.time() > deadline:
                    raise HTTPException(status_code=504, detail="OMR timed out")
                time.sleep(5)

            midi = client.get(f"{OMR_URL}/omr/jobs/{job_id}/midi", headers=key, timeout=180)
            if midi.status_code != 200:
                raise HTTPException(status_code=502, detail=_omr_error_detail(midi, "OMR download failed"))
            if not midi.content:
                raise HTTPException(status_code=502, detail="OMR returned empty response")
            return midi.content
    except (httpx.TimeoutException, httpx.ConnectError, httpx.RequestError) as exc:
        raise HTTPException(status_code=503, detail=f"OMR service unreachable at {OMR_URL}: {exc}")


def _process_song_job(job: dict) -> None:
    images: list[tuple[str, bytes]] = job["images"]
    try:
        pages_midi: list[bytes] = []
        for i, (_name, data) in enumerate(images, start=1):
            with JOBS_LOCK:
                if job.get("cancelled"):
                    JOBS[job["id"]].update(status="cancelled", pages_done=i - 1,
                                           pages_total=len(images), updated=time.time())
                    return
                JOBS[job["id"]].update(status="running", pages_done=i - 1, pages_total=len(images))
            pages_midi.append(_omr_convert(data))

        # Stitch pages: spans (start, duration, pitch) in seconds, offset each
        # page after the previous. Spans rather than grouped events keep every
        # voice's note-off, so the stored MIDI carries real note lengths.
        merged: list = []
        offset = 0.0
        with tempfile.TemporaryDirectory(prefix="notecoach_song_") as tmp:
            tmp_dir = Path(tmp)
            for midi_bytes in pages_midi:
                page_path = tmp_dir / f"page_{len(merged)}.mid"
                page_path.write_bytes(midi_bytes)
                spans = synth.midi_spans(page_path)
                if not spans:
                    continue
                span = max((t for t, _d, _p in spans)) + 0.5
                merged.extend(synth.RefEvent(t + offset, {p}, d) for t, d, p in spans)
                offset += span + PAGE_GAP_S

        if not merged:
            with JOBS_LOCK:
                JOBS[job["id"]].update(status="failed", error="no notes recognized", updated=time.time())
            return

        if job.get("cancelled"):
            with JOBS_LOCK:
                JOBS[job["id"]].update(status="cancelled", pages_done=len(images),
                                       pages_total=len(images), updated=time.time())
            return

        merged.sort(key=lambda e: e.time)
        with tempfile.TemporaryDirectory(prefix="notecoach_stitch_") as tmp:
            out = Path(tmp) / "song.mid"
            # Store the MIDI at the song's own tempo so the file's tempo meta
            # matches the stored bpm; readers honor that map and get the same
            # seconds back either way.
            job_bpm = int(job.get("bpm", DEFAULT_BPM))
            synth.write_midi(out, merged, bpm=job_bpm)
            song_id = _create_song(
                job.get("title", "Untitled"),
                out.read_bytes(),
                page_count=len(images),
                bpm=job_bpm,
            )
        with JOBS_LOCK:
            JOBS[job["id"]].update(status="done", song_id=song_id, pages_done=len(images),
                                   pages_total=len(images), updated=time.time())
    except HTTPException as exc:
        with JOBS_LOCK:
            JOBS[job["id"]].update(status="failed", error=exc.detail, updated=time.time())
    except Exception as exc:  # noqa: BLE001
        with JOBS_LOCK:
            JOBS[job["id"]].update(status="failed", error=str(exc), updated=time.time())
    finally:
        # The page images can be many MB; drop them as soon as the job is over.
        with JOBS_LOCK:
            job["images"] = []


def _prune_jobs(max_age_s: float = 3600.0) -> None:
    """Drop finished jobs (and their metadata) so [JOBS] stays bounded."""
    now = time.time()
    with JOBS_LOCK:
        stale = [
            jid for jid, j in JOBS.items()
            if j.get("status") in ("done", "failed", "cancelled")
            and now - j.get("updated", j.get("created_at", now)) > max_age_s
        ]
        for jid in stale:
            JOBS.pop(jid, None)


def _job_view(job_id: str) -> dict:
    job = dict(JOBS.get(job_id, {}))
    if not job:
        raise HTTPException(status_code=404, detail="unknown job")
    return {
        "job_id": job["id"],
        "status": job.get("status", "pending"),
        "pages_done": job.get("pages_done", 0) if job.get("status") in ("running", "pending") else None,
        "pages_total": job.get("pages_total", 0) if job.get("status") in ("running", "pending") else None,
        "song_id": job.get("song_id"),
        "error": job.get("error"),
        "created_at": job.get("created_at"),
    }


# ----- library endpoints -----


def _page_quality_result(images: list[tuple[str, bytes]]) -> dict:
    """Score page photos in a worker thread: the sync httpx call can block for
    up to 10 minutes, which must not stall the event loop (and /health)."""
    try:
        import httpx
    except ImportError:  # pragma: no cover
        raise HTTPException(status_code=500, detail="httpx not installed")

    verdicts = []
    for name, data in images:
        try:
            resp = httpx.post(
                f"{OMR_URL}/omr/quality",
                content=data,
                headers={"X-API-Key": OMR_KEY, "Content-Type": "application/octet-stream"},
                timeout=600,
                follow_redirects=True,
            )
        except (httpx.TimeoutException, httpx.ConnectError, httpx.RequestError) as exc:
            # The check is advisory: if omr-service cannot be reached we let the
            # conversion attempt proceed rather than blocking the user.
            verdicts.append({"page": name, "ok": True, "available": False,
                             "message": f"quality check unavailable: {exc}"})
            continue
        if resp.status_code != 200:
            verdicts.append({"page": name, "ok": True, "available": False,
                             "message": "quality check unavailable"})
            continue
        try:
            body = resp.json()
        except ValueError:
            verdicts.append({"page": name, "ok": True, "available": False,
                             "message": "quality check unavailable"})
            continue
        # Stamp the page name on the verdict so the client can say which photo
        # to retake; omr-service evaluates a single image and does not know it.
        if isinstance(body, dict):
            body.setdefault("page", name)
        verdicts.append(body)

    worst = next((v for v in verdicts if not v.get("ok", True)), None)
    return {"ok": worst is None, "verdicts": verdicts,
            "message": (worst or {}).get("message", "")}


@app.post("/v1/songs/quality")
async def check_page_quality(request: Request,
                             files: list[UploadFile] = File(None)):
    """Assess page photos for readability before starting a conversion.

    The client calls this right after the user picks photos. An unreadable shot
    is rejected immediately with advice, instead of after a multi-minute wait
    that ends in a silently wrong score. Returns one verdict per page.
    """
    await require_auth(request)
    images = []
    for f in (files or []):
        data = f.file.read()
        if data:
            images.append((f.filename or "page.png", data))
    if not images:
        raise HTTPException(status_code=400, detail="attach at least one page image")

    return await run_in_threadpool(_page_quality_result, images)


@app.post("/v1/songs")
async def create_song_job(request: Request,
                          files: list[UploadFile] = File(None),
                          title: str = Form(None),
                          bpm: int = Form(DEFAULT_BPM)):
    await require_auth(request)
    images = []
    for f in (files or []):
        data = f.file.read()
        if data:
            images.append((f.filename or "page.png", data))
    if not images:
        raise HTTPException(status_code=400, detail="attach at least one page image")

    job_id = uuid.uuid4().hex[:12]
    _prune_jobs()
    with JOBS_LOCK:
        JOBS[job_id] = {
            "id": job_id, "title": title, "images": images, "status": "pending",
            "cancelled": False, "pages_total": len(images), "pages_done": 0, "song_id": None,
            "error": None, "created_at": time.time(),
            # OMR reads the notes but not the tempo, so the client supplies it.
            "bpm": max(20, min(400, int(bpm))),
        }
    threading.Thread(target=_process_song_job, args=(JOBS[job_id],), daemon=True).start()
    return {"job_id": job_id}


@app.get("/v1/jobs/{job_id}")
async def job_status(request: Request, job_id: str):
    await require_auth(request)
    return _job_view(job_id)


@app.get("/v1/jobs")
async def list_jobs(request: Request):
    """Active (pending/running) OMR jobs, so the app can show conversion progress
    even after the phone process that started the job is gone."""
    await require_auth(request)
    with JOBS_LOCK:
        active = [j for j in JOBS.values() if j.get("status") in ("pending", "running")]
        active.sort(key=lambda j: j.get("created_at", 0.0))
        return {"jobs": [{
            "id": j["id"],
            "title": j.get("title"),
            "status": j.get("status"),
            "pages_done": j.get("pages_done", 0),
            "pages_total": j.get("pages_total", 0),
        } for j in active]}


@app.get("/v1/jobs/{job_id}/cancel")
async def cancel_job(request: Request, job_id: str):
    """Ask a background OMR job to stop. Takes effect between pages (the page
    currently transcribing finishes server-side). Marks the job 'cancelled'."""
    await require_auth(request)
    with JOBS_LOCK:
        job = JOBS.get(job_id)
        if job is None:
            raise HTTPException(status_code=404, detail="unknown job")
        if job.get("status") not in ("pending", "running"):
            return {"ok": True, "status": job.get("status")}
        job["cancelled"] = True
        job.update(status="cancelled", updated=time.time())
        return {"ok": True, "status": "cancelled"}


@app.get("/v1/songs")
async def list_songs(request: Request):
    await require_auth(request)
    return {"songs": [{
        "id": m["id"],
        "title": m.get("title", "Untitled"),
        "notes": m.get("notes", 0),
        "bpm": m.get("bpm", DEFAULT_BPM),
        "created_at": m.get("created_at", 0),
        "page_count": m.get("page_count", 0),
    } for m in _song_meta_list()]}


@app.get("/v1/songs/{song_id}")
async def get_song(request: Request, song_id: str):
    await require_auth(request)
    meta, midi = _require_song(song_id)
    spans = synth.midi_spans(midi)
    beat_ms = 60000.0 / float(meta.get("bpm", DEFAULT_BPM))
    return {
        "id": song_id,
        "title": meta.get("title", "Untitled"),
        "bpm": meta.get("bpm", DEFAULT_BPM),
        # Meter the OMR source carried (4/4 for songs imported before the
        # field existed), used by the app for barline spacing and the glyph.
        "beats_per_bar": meta.get("beats_per_bar", 4),
        "beat_unit": meta.get("beat_unit", 4),
        # One entry per pitch with its own length: the app keeps the top note
        # of each simultaneous group for practice and draws the full chord.
        # Emitting only min(pitches) dropped chord tones (68 of 251 notes in a
        # real song). Files whose note-offs were written at the onset keep a
        # beat-long fallback so practice never sees 0 ms durations.
        "notes": [{
            "midi": int(p),
            "start_ms": round(t * 1000.0, 1),
            "duration_ms": round(d * 1000.0, 1) if d > 0 else round(beat_ms, 1),
        } for t, d, p in spans],
        "duration_ms": round(max((t for t, _d, _p in spans), default=0.0) * 1000.0 + beat_ms, 1),
    }


@app.get("/v1/songs/{song_id}/midi")
async def get_song_midi(request: Request, song_id: str):
    await require_auth(request)
    _, midi = _require_song(song_id)
    return Response(content=midi.read_bytes(), media_type="audio/midi")


@app.put("/v1/songs/{song_id}")
async def update_song(request: Request, song_id: str,
                      file: UploadFile = File(...),
                      bpm: int = Form(DEFAULT_BPM)):
    await require_auth(request)
    meta, _ = _require_song(song_id)
    data = file.file.read()
    if not data or data[:4] != b"MThd":
        raise HTTPException(status_code=400, detail="file must be a MIDI file")
    bpm = max(20, min(400, int(bpm)))
    _lib_midi_path(song_id).write_bytes(data)
    notes = sum(len(e.pitches) for e in _events_for(song_id))
    # The editor can change the meter, and MidiWriter stamps 0x58 into the
    # file it uploads, so re-read it here and keep the library row in sync.
    try:
        time_sig = smf.read_time_signature(_lib_midi_path(song_id)) or (4, 4)
    except Exception:  # noqa: BLE001 -- meter is decoration; never fail the save
        time_sig = (4, 4)
    meta.update(bpm=bpm, notes=notes, beats_per_bar=int(time_sig[0]), beat_unit=int(time_sig[1]))
    _lib_meta_path(song_id).write_text(json.dumps(meta, indent=2))
    _pg_put(song_id)
    return {"id": song_id, "notes": notes, "bpm": bpm,
            "beats_per_bar": int(time_sig[0]), "beat_unit": int(time_sig[1])}


@app.post("/v1/songs/{song_id}/rename")
async def rename_song(request: Request, song_id: str, title: str | None = Form(None)):
    await require_auth(request)
    meta, _ = _require_song(song_id)
    new_title = (title or "").strip()[:120] or "Untitled"
    meta["title"] = new_title
    _lib_meta_path(song_id).write_text(json.dumps(meta, indent=2))
    _pg_put(song_id)
    return {"id": song_id, "title": new_title}


@app.delete("/v1/songs/{song_id}")
async def delete_song(request: Request, song_id: str):
    await require_auth(request)
    if not _ID_RE.match(song_id):
        raise HTTPException(status_code=404, detail="unknown song")
    _lib_midi_path(song_id).unlink(missing_ok=True)
    _lib_meta_path(song_id).unlink(missing_ok=True)
    _pg_drop(song_id)
    return {"ok": True}


def _save_upload(upload: UploadFile) -> Path:
    # Only accept a simple alphanumeric extension: the client-supplied filename
    # must never influence the shell command that basic-pitch runs.
    raw_ext = Path(upload.filename or "audio.wav").suffix
    ext = raw_ext if re.fullmatch(r"\.[A-Za-z0-9]{1,5}", raw_ext or "") else ".wav"
    fd, path = tempfile.mkstemp(suffix=ext)
    with os.fdopen(fd, "wb") as f:
        f.write(upload.file.read())
    return Path(path)


def _require_decodable_audio(path: Path) -> None:
    """Reject uploads we can't decode, so callers get a clear 400 instead of a
    bare "Internal Server Error" from deep inside the transcription engine."""
    try:
        if path.stat().st_size <= 44:
            raise HTTPException(status_code=400, detail="audio upload is empty")
        import librosa
        samples, _sr = librosa.load(str(path), sr=None, mono=True)
        if len(samples) == 0:
            raise HTTPException(status_code=400, detail="audio upload contains no samples")
    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001 -- unreadable / corrupt container
        raise HTTPException(
            status_code=400,
            detail=f"could not decode audio upload ({type(exc).__name__})",
        ) from exc


def _speech(name: str) -> dict:
    if not _ID_RE.match(name or ""):
        raise HTTPException(status_code=404, detail=f"unknown speech: {name}")
    if name not in _speech_cache:
        path = SPEECHES_DIR / f"{name}.json"
        if not path.exists():
            raise HTTPException(status_code=404, detail=f"unknown speech: {name}")
        try:
            _speech_cache[name] = json.loads(path.read_text())
        except Exception as exc:  # noqa: BLE001 -- corrupt fixture -> 404, not a bare 500
            raise HTTPException(status_code=404, detail=f"unknown speech: {name}") from exc
    return _speech_cache[name]


def _whisper_model():
    global _whisper
    if _whisper is None:
        from faster_whisper import WhisperModel
        _whisper = WhisperModel(
            os.environ.get("WHISPER_MODEL", "base"), device="cpu", compute_type="int8",
        )
    return _whisper


def transcribe_speech(path: Path) -> str:
    """Speech-to-text via faster-whisper (self-hosted, CPU)."""
    model = _whisper_model()
    segments, _info = model.transcribe(str(path), beam_size=5)
    return " ".join(s.text.strip() for s in segments).strip()


def transcribe(path: Path) -> list[tuple[float, float, int, float]]:
    """Run Basic Pitch in-process; fall back to the CLI if the runtime fails."""
    try:
        from basic_pitch import inference
        mp_out, midi, note_events = inference.predict(path)
        # (start_s, end_s, midi, amplitude, [bends])
        return [(t0, t1, int(m), float(a)) for (t0, t1, m, a, *_rest) in (note_events or [])]
    except Exception:
        pass
    with tempfile.TemporaryDirectory() as d:
        # bp-venv lives at the repo root; older code looked in ROOT.parent (one
        # level too high), so the CLI fallback only ever worked in-process.
        candidates = [
            ROOT / "bp-venv" / "bin" / "basic-pitch",
            ROOT.parent / "bp-venv" / "bin" / "basic-pitch",
        ]
        cli = next((c for c in candidates if c.exists()), None)
        if cli is None:
            raise HTTPException(status_code=500, detail="basic-pitch transcription failed (CLI not installed)")
        try:
            proc = subprocess.run(
                [str(cli), "--save-midi", d, str(path)],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        except OSError as exc:
            # subprocess.run raises where os.system merely returned non-zero;
            # surface it as a clean API error instead of a bare 500 page.
            raise HTTPException(status_code=500, detail="basic-pitch transcription failed") from exc
        if proc.returncode != 0:
            raise HTTPException(status_code=500, detail="basic-pitch transcription failed")
        out = next(Path(d).glob("*_basic_pitch.mid"), None)
        if out is None:
            raise HTTPException(status_code=500, detail="basic-pitch transcription failed")
        out = next(Path(d).glob("*_basic_pitch.mid"))
        evs = synth.events_from_midi(out)
        # One tuple per pitch: notes_to_events() then rebuilds true chord sets.
        return [(e.time, e.time + max(e.duration, 0.5), int(p), 1.0)
                for e in evs for p in sorted(e.pitches)]


def notes_to_events(notes: list[tuple[float, float, int, float]], tol: float = 0.03) -> list[DetEvent]:
    events: list[DetEvent] = []
    for t0, _t1, midi, _amp in sorted(notes, key=lambda n: n[0]):
        if events and abs(t0 - events[-1].time) < tol:
            events[-1].pitches.add(midi)
        else:
            events.append(DetEvent(t0, {midi}))
    return events


def _summary(verdicts, total_chords: int) -> dict:
    counts: dict[str, int] = {}
    notes_ok = notes_total = 0
    for v in verdicts:
        counts[v.label] = counts.get(v.label, 0) + 1
        notes_ok += len(v.expected & v.played)
        notes_total += len(v.expected)
    return {
        "chords_correct": counts.get("correct", 0),
        "chords_total": total_chords,
        "chord_accuracy": round(counts.get("correct", 0) / max(total_chords, 1), 3),
        "notes_correct": notes_ok,
        "notes_total": notes_total,
        "notes_accuracy": round(notes_ok / max(notes_total, 1), 3),
        "labels": counts,
    }


@app.get("/health")
async def health():
    return {"ok": True, "engines": ["basic_pitch", "whisper"]}


@app.get("/v1/references")
async def references(request: Request):
    await require_auth(request)
    return {"references": [{"id": k, "chords": len(_reference(k))} for k in REFERENCES]}


@app.get("/v1/speeches")
async def speeches(request: Request):
    await require_auth(request)
    out = []
    if SPEECHES_DIR.exists():
        for f in sorted(SPEECHES_DIR.glob("*.json")):
            if f.name.startswith("._"):
                continue  # macOS AppleDouble metadata file, not data
            try:
                data = json.loads(f.read_text())
            except Exception:  # noqa: BLE001 -- a corrupt fixture must not 500 the listing
                continue
            lines = data.get("lines", [])
            out.append({
                "id": data.get("id", f.stem),
                "title": data.get("title", f.stem),
                "lines": len(lines),
                "words": sum(len(speech_matcher.normalize(ln)) for ln in lines),
            })
    return {"speeches": out}


@app.post("/v1/recite")
async def recite_endpoint(request: Request,
                          file: UploadFile = File(...),
                          speech: str = Form(...)):
    await require_auth(request)
    t0 = time.time()
    data = _speech(speech)
    path = _save_upload(file)
    try:
        await run_in_threadpool(_require_decodable_audio, path)
        # Transcribing takes minutes; run it off the event loop so /health (and
        # every other request) stays responsive meanwhile.
        transcript = await run_in_threadpool(transcribe_speech, path)
    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001 -- engine crash must not leak a bare 500
        raise HTTPException(
            status_code=502,
            detail=f"transcription failed ({type(exc).__name__})",
        ) from exc
    finally:
        path.unlink(missing_ok=True)
    lines = data.get("lines", [])
    result = speech_matcher.match_recitation(" ".join(lines), transcript, lines=lines)
    s = result.summary
    return JSONResponse({
        "engine": "whisper",
        "runtime_s": round(time.time() - t0, 2),
        "speech": speech,
        "title": data.get("title", speech),
        "transcript": transcript,
        "summary": {
            "total_ref_words": s.total_ref_words,
            "correct": s.correct,
            "substituted": s.substituted,
            "missing": s.missing,
            "extra": s.extra,
            "accuracy": round(s.accuracy, 3),
            "lines_total": s.lines_total,
            "lines_complete": s.lines_complete,
        },
        "verdicts": [{
            "ref_index": v.ref_index,
            "ref_word": v.ref_word,
            "spoken_word": v.spoken_word,
            "label": v.label,
            "line": v.line,
        } for v in result.verdicts],
    })


@app.post("/v1/transcribe")
async def transcribe_endpoint(request: Request, file: UploadFile = File(...)):
    await require_auth(request)
    t0 = time.time()
    path = _save_upload(file)
    try:
        await run_in_threadpool(_require_decodable_audio, path)
        notes = await run_in_threadpool(transcribe, path)
    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001 -- engine crash must not leak a bare 500
        raise HTTPException(
            status_code=502,
            detail=f"transcription failed ({type(exc).__name__})",
        ) from exc
    finally:
        path.unlink(missing_ok=True)
    return {
        "engine": "basic_pitch",
        "runtime_s": round(time.time() - t0, 2),
        "notes": [{"start_s": round(a, 3), "end_s": round(b, 3), "midi": c, "amplitude": round(d, 3)}
                  for a, b, c, d in notes],
        "events": [{"t_s": round(e.time, 3), "pitches": sorted(e.pitches)} for e in notes_to_events(notes)],
    }


@app.post("/v1/grade")
async def grade_endpoint(request: Request,
                         file: UploadFile = File(...),
                         reference: str = Form(...)):
    await require_auth(request)
    t0 = time.time()
    ref = _reference(reference)
    path = _save_upload(file)
    try:
        await run_in_threadpool(_require_decodable_audio, path)
        notes = await run_in_threadpool(transcribe, path)
    except HTTPException:
        raise
    except Exception as exc:  # noqa: BLE001 -- engine crash must not leak a bare 500
        raise HTTPException(
            status_code=502,
            detail=f"transcription failed ({type(exc).__name__})",
        ) from exc
    finally:
        path.unlink(missing_ok=True)
    detected = notes_to_events(notes)
    verdicts = match_loose(ref, detected)
    return JSONResponse({
        "engine": "basic_pitch",
        "runtime_s": round(time.time() - t0, 2),
        "reference": reference,
        "summary": _summary(verdicts, len(ref)),
        "verdicts": [{
            "t_s": round(v.time, 3),
            "expected": sorted(v.expected),
            "played": sorted(v.played),
            "label": v.label,
            "detail": v.detail,
        } for v in verdicts],
    })


if __name__ == "__main__":
    import uvicorn
    uvicorn.run("server:app", host="127.0.0.1", port=int(os.environ.get("PORT", "8788")))