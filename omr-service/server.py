"""
NoteCoach OMR service.

Turns photographs/scans of sheet music into MIDI using Oemer (open-source
deep-learning optical music recognition). The Android app sends a PNG page
here (over your local Wi-Fi, or via a cloud deploy), this service runs the
recognition, and returns the resulting MIDI file.

Run it:
    source .venv/bin/activate      # or: docker build -t notecoach-omr .
    python server.py --host 0.0.0.0

Then set the app's "OMR service address" to http://<THIS-MAC-IP>:8787
(find it with: ipconfig getifaddr en0).

Auth: `X-API-Key` header must match the `NOTECOACH_API_KEY` env var
(defaults to a dev key; set to "" to disable auth on a trusted local network).

First run downloads the Oemer model weights (a few hundred MB) automatically.
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from pathlib import Path

from fastapi import FastAPI, HTTPException, Request, Response
import uvicorn

import audiveris_runner
import consensus
import validation
import quality_gate
import sheet_prep

app = FastAPI(title="NoteCoach OMR", version="0.3.0")

API_KEY = os.environ.get("NOTECOACH_API_KEY", "dev-key-notecoach")
JOB_DIR = Path(os.environ.get("NOTECOACH_JOB_DIR", Path(__file__).resolve().parent / "jobs"))

# When set, photos that fail the capture-quality gate are still processed.
# Useful for debugging a rejected photo; off by default so users get told to
# retake rather than silently receiving a wrong score.
ALLOW_POOR_QUALITY = os.environ.get("NOTECOACH_ALLOW_POOR_QUALITY", "") not in ("", "0", "false")

# Oemer reads the page at a magnified scale. Measured on the reference page
# against true page-1 ground truth (256 noteheads):
#     1.0x  97.7% recall  89.9% ordered
#     1.5x  98.4% recall  91.6% ordered
#     2.0x  98.0% recall  91.9% ordered
# 1.5x is the operating point: past it the returns are smaller than the extra
# pixels cost, and 1.0x is clearly worse on both figures.
OMR_UPSCALE = float(os.environ.get("NOTECOACH_OMR_UPSCALE", "1.5"))

# Second, independent read used to confirm notes. OFF by default: the idea was
# that Oemer's residual error is ~25 spurious noteheads per page, so reading the
# page twice at different magnifications and keeping only agreed notes should
# sharpen it. In an offline harness that looked like a win (91.6% -> 93.3%
# ordered), but through the real path it is a regression:
#
#   primary Oemer @1.5x     275 read   98.4% recall   91.6% ordered
#   after confirm()         286 read   98.4% recall   88.1% ordered
#
# The note count went *up*, which an intersection cannot do, so the music21
# write/read round-trip inside confirm() is inflating noteheads -- and whatever
# it drops costs more ordering than the spurious notes it removes. Enable with
# NOTECOACH_OMR_CONFIRM_UPSCALE=2.0 only after that round-trip is fixed.
OMR_CONFIRM_UPSCALE = float(os.environ.get("NOTECOACH_OMR_CONFIRM_UPSCALE", "0"))

# Oemer needs several minutes per page under amd64 emulation, and this product
# trades latency for accuracy, so the ceiling is generous rather than tight.
OMR_TIMEOUT = float(os.environ.get("NOTECOACH_OMR_TIMEOUT", "3600"))


async def require_key(request: Request) -> None:
    if not API_KEY:
        return
    if request.headers.get("X-API-Key", "") != API_KEY:
        raise HTTPException(status_code=401, detail="invalid or missing X-API-Key")


def _to_midi(musicxml: Path, out_dir: Path) -> Path:
    """Convert a MusicXML score to standard MIDI for the app."""
    try:
        from music21 import converter

        mid_path = out_dir / "score.mid"
        score = converter.parse(str(musicxml))
        if not score.parts and not list(score.recurse().notes):
            raise ValueError("score contained no notes")
        score.write("midi", fp=str(mid_path))
    except Exception as exc:  # noqa: BLE001
        raise HTTPException(status_code=500, detail=f"MusicXML->MIDI conversion failed: {exc}")
    if not mid_path.exists():
        raise HTTPException(status_code=500, detail="engine returned nothing usable")
    return mid_path


def _upscale(img: Path, factor: float, out_dir: Path) -> Path:
    """Magnify a page image for Oemer.

    Oemer's staff detector was trained on glyphs at a size comparable to a
    printed page; a phone photo at native resolution puts those glyphs below the
    size it was trained on, which is what costs it the extra noteheads.

    The interpolation method is not cosmetic here and must stay cubic. Reading
    the reference page at 1.5x:

        cv2.INTER_CUBIC     clefs Treble/Bass, 175+103 notes, 98.4% recall
        cv2.INTER_LANCZOS4  clefs BassClef/none, 170+102 notes, validation fails

    Lanczos rings around the sharp black/white staff lines, and Oemer's clef
    classifier is sensitive enough to that to lose both clefs on the page. Cubic
    is smoother in the high frequencies and keeps them. The validation gate
    catches this -- it rejected the Lanczos reading and fell back to Audiveris --
    so the failure was loud rather than silent, but it cost a whole fallback.
    """
    if factor <= 1.0:
        return img
    import cv2

    src = cv2.imread(str(img), cv2.IMREAD_GRAYSCALE)
    if src is None:
        return img
    out_dir.mkdir(parents=True, exist_ok=True)
    dst = out_dir / f"{img.stem}_x{factor:g}.png"
    cv2.imwrite(str(dst), cv2.resize(src, None, fx=factor, fy=factor,
                                     interpolation=cv2.INTER_CUBIC))
    return dst


def _run_oemer(img: Path, out_dir: Path) -> Path:
    out_dir.mkdir(parents=True, exist_ok=True)
    try:
        runner = Path(__file__).resolve().parent / "oemer_runner_fixed.py"
        proc = subprocess.run(
            [sys.executable, str(runner), str(img), "-o", str(out_dir)],
            capture_output=True,
            text=True,
            timeout=OMR_TIMEOUT,
        )
    except subprocess.TimeoutExpired:
        raise HTTPException(
            status_code=504,
            detail=f"OMR timed out (took > {OMR_TIMEOUT / 60:.0f} minutes)",
        )
    except FileNotFoundError:
        raise HTTPException(status_code=500, detail="oemer not installed. See omr-service/README.")
    mids = list(out_dir.glob("*.musicxml"))
    if proc.returncode != 0 or not mids:
        detail = proc.stderr[-2000:] if proc.stderr else "no score produced"
        raise HTTPException(status_code=422, detail=f"Oemer failed: {detail}")
    return mids[0]


def convert_page(img: Path, work_dir: Path) -> tuple[Path, dict]:
    """Transcribe one page: gate quality, then Oemer, then Audiveris.

    Returns the MIDI path and a dict describing which engine ran and what the
    quality gate measured.
    """
    work_dir.mkdir(parents=True, exist_ok=True)
    prep_dir = work_dir / "systems"
    prepared = sheet_prep.prepare_page(img, prep_dir)
    verdict = quality_gate.assess(img, prepared=prepared)

    info: dict = {"quality": verdict.to_dict(), "engine": None}
    if prepared.systems:
        info["staves"] = len(prepared.systems)

    if not verdict.ok and not ALLOW_POOR_QUALITY:
        # 422: the request was well-formed but the photo is not usable. The
        # message is written for the person holding the phone.
        raise HTTPException(
            status_code=422,
            detail={"error": "unreadable_photo", "message": verdict.message,
                    "quality": verdict.to_dict()},
        )
    if not prepared.systems:
        raise HTTPException(
            status_code=422,
            detail={"error": "unreadable_photo", "message": verdict.message,
                    "quality": verdict.to_dict()},
        )

    system_images = sorted(prep_dir.glob("system_*.png"))

    # How many staff roles this page has: a grand staff is treble + bass. Used as
    # an independent expectation to check a transcription against -- we know the
    # notation even though we do not know the notes.
    n_roles = 2 if any(len(g) >= 2 for g in prepared.groups) else 1

    # Oemer first. Measured on the reference page and the benchmark corpus it is
    # the more accurate of the two engines, and the difference is largest exactly
    # where it matters: Oemer identifies the clef on every staff, while Audiveris
    # silently drops it on ~40% of them and then reads those staves an octave out.
    # Against true page-1 ground truth (256 noteheads, bars 1-16):
    #                      recall   ordered
    #   Oemer 1.5x           98.4%     91.6%
    #   + confirmed at 2x   97.7%     93.3%
    #   Audiveris 4/5 sys    52.0%     66.2%
    primary_img = _upscale(img, OMR_UPSCALE, work_dir / "scaled")
    try:
        oemer_mxl = _run_oemer(primary_img, work_dir / "oemer")
        report = validation.validate_system(oemer_mxl, 0, img, n_roles)
        info["oemer_validation"] = report.summary()
        if report.ok:
            info["engine"] = "oemer"
            candidate = oemer_mxl
            # Second read at a different magnification, then keep only the notes
            # both agree on. Intersection can remove but never add, so this is a
            # precision filter rather than a second opinion.
            if OMR_CONFIRM_UPSCALE > 0:
                try:
                    confirm_img = _upscale(img, OMR_CONFIRM_UPSCALE, work_dir / "scaled")
                    confirm_mxl = _run_oemer(confirm_img, work_dir / "oemer_confirm")
                    from music21 import converter

                    merged = consensus.confirm(
                        converter.parse(str(oemer_mxl)), converter.parse(str(confirm_mxl)))
                    confirmed = work_dir / "oemer_confirmed.musicxml"
                    merged.write("musicxml", fp=str(confirmed))
                    creport = validation.validate_system(confirmed, 0, img, n_roles)
                    if creport.ok:
                        info["oemer_confirmed"] = creport.summary()
                        info["confirmed_from"] = f"{OMR_UPSCALE:g}x+{OMR_CONFIRM_UPSCALE:g}x"
                        candidate = confirmed
                except Exception as exc:  # noqa: BLE001
                    # A failed confirmation must never cost us the good reading.
                    info["confirm_problem"] = str(exc)[:300]
            return _to_midi(candidate, work_dir), info
        info["oemer_problems"] = report.fatal + report.warnings
    except HTTPException as exc:
        info["oemer_detail"] = str(exc.detail)[:400]
        oemer_mxl = None

    # Oemer failed or produced a structurally impossible reading (no clef on a
    # staff it must have). Audiveris gets a turn.
    result = audiveris_runner.transcribe(system_images, work_dir / "audiveris")
    if result.available and result.musicxml is not None:
        merged = audiveris_runner.merge_systems(result.musicxmls or [result.musicxml])
        candidate = merged or result.musicxml
        report = validation.validate_system(candidate, 0, img, n_roles)
        info["audiveris_validation"] = report.summary()
        info["engine"] = "audiveris"
        return _to_midi(candidate, work_dir), info
    info["audiveris_detail"] = result.detail[:400]

    if oemer_mxl is not None:
        # Both engines misbehaved structurally, but Oemer's notes are the better
        # bet: it was the more accurate engine everywhere it was measurable.
        info["engine"] = "oemer"
        return _to_midi(oemer_mxl, work_dir), info
    raise HTTPException(status_code=500, detail="both OMR engines produced nothing usable")


def run_omr_to_midi(img: Path, out_dir: Path) -> Path:
    """Backwards-compatible wrapper: MIDI for one page image."""
    mid, _info = convert_page(img, out_dir)
    return mid


# ----- async job store (used by api-service and the app to avoid multi-minute requests) -----

JOBS: dict[str, dict] = {}
JOBS_LOCK = threading.Lock()


def _job_status(job_id: str) -> dict:
    with JOBS_LOCK:
        status = dict(JOBS.get(job_id, {})) if job_id in JOBS else {}
        return status


@app.post("/omr/jobs")
async def create_job(request: Request) -> dict:
    await require_key(request)
    body = await request.body()
    if not body:
        raise HTTPException(status_code=400, detail="Empty image body")

    job_id = uuid.uuid4().hex[:12]
    job_dir = JOB_DIR / job_id
    job_dir.mkdir(parents=True, exist_ok=True)
    img = job_dir / "page.png"
    img.write_bytes(body)

    with JOBS_LOCK:
        JOBS[job_id] = {"id": job_id, "status": "pending", "error": None, "updated": time.time()}

    def worker() -> None:
        with JOBS_LOCK:
            JOBS[job_id].update(status="running", updated=time.time())
        try:
            out_dir = job_dir / "out"
            mid_path, info = convert_page(img, out_dir)
            (job_dir / "score.mid").write_bytes(mid_path.read_bytes())
            with JOBS_LOCK:
                JOBS[job_id].update(status="done", updated=time.time(),
                                    engine=info.get("engine"),
                                    quality=info.get("quality"),
                                    staves=info.get("staves"))
        except HTTPException as exc:
            detail = exc.detail
            message = detail.get("message") if isinstance(detail, dict) else str(detail)
            with JOBS_LOCK:
                JOBS[job_id].update(status="failed", error=message, updated=time.time(),
                                    quality=detail.get("quality") if isinstance(detail, dict) else None)
        except Exception as exc:  # noqa: BLE001
            with JOBS_LOCK:
                JOBS[job_id].update(status="failed", error=str(exc), updated=time.time())

    threading.Thread(target=worker, daemon=True).start()
    return {"job_id": job_id}


@app.get("/omr/jobs/{job_id}")
def job_status(job_id: str) -> dict:
    status = _job_status(job_id)
    if not status:
        raise HTTPException(status_code=404, detail="unknown job")
    return status


@app.get("/omr/jobs/{job_id}/midi")
def job_midi(job_id: str) -> Response:
    status = _job_status(job_id)
    if not status:
        raise HTTPException(status_code=404, detail="unknown job")
    if status.get("status") != "done":
        raise HTTPException(status_code=409, detail=f"job not done (status={status.get('status')})")
    path = JOB_DIR / job_id / "score.mid"
    if not path.exists():
        raise HTTPException(status_code=404, detail="score midi missing")
    return Response(content=path.read_bytes(), media_type="audio/midi")


@app.get("/health")
def health() -> dict:
    return {"ok": True, "engines": {"oemer": True, "audiveris": audiveris_runner.available()},
            "primary": "oemer"}


@app.post("/omr/quality")
async def omr_quality(request: Request) -> dict:
    """Assess a page photo without running recognition.

    The app calls this right after a photo is chosen so an unreadable shot can
    be rejected immediately, with advice, instead of after a multi-minute wait
    that ends in a silently wrong score.
    """
    await require_key(request)
    body = await request.body()
    if not body:
        raise HTTPException(status_code=400, detail="Empty image body")
    with tempfile.TemporaryDirectory(prefix="notecoach_quality_") as tmp:
        img = Path(tmp) / "page.png"
        img.write_bytes(body)
        try:
            return quality_gate.assess(img).to_dict()
        except Exception as exc:  # noqa: BLE001
            raise HTTPException(status_code=500, detail=f"quality check failed: {exc}")


@app.post("/omr")
async def omr(request: Request) -> Response:
    await require_key(request)
    body = await request.body()
    if not body:
        raise HTTPException(status_code=400, detail="Empty image body")

    with tempfile.TemporaryDirectory(prefix="notecoach_omr_") as tmp:
        tmp_dir = Path(tmp)
        img = tmp_dir / "page.png"
        img.write_bytes(body)
        try:
            mid_path, _info = convert_page(img, tmp_dir / "out")
        except HTTPException:
            raise
        except Exception as exc:  # noqa: BLE001
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        return Response(content=mid_path.read_bytes(), media_type="audio/midi")


@app.post("/omr/v2")
async def omr_v2(request: Request) -> Response:
    """Future: also return JSON (notes, bpm) for lighter client parsing."""
    await require_key(request)
    return await omr(request)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=int(os.environ.get("PORT", "8787")))
    args = parser.parse_args()
    uvicorn.run(app, host=args.host, port=args.port)


if __name__ == "__main__":
    main()