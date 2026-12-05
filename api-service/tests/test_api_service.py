"""Offline tests for the cloud API (api-service/server.py) — no Docker, no
OMR worker, no cloud. The heavy engines (Basic Pitch, Whisper) import lazily,
so the whole app imports with just fastapi+numpy; the library is pointed at a
temp dir, and the OMR worker URL at a dead port so conversion jobs fail fast
and their lifecycle can be asserted end to end.

Run:  omr-service/.venv/bin/python -m pytest api-service/tests -q
"""
from __future__ import annotations

import os
import sys
import tempfile
import time
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(ROOT / "prototype"))
sys.path.insert(0, str(ROOT / "api-service"))

_TMP = tempfile.mkdtemp(prefix="notecoach-api-test-")
os.environ["NOTECOACH_API_KEY"] = "test-key-123"
os.environ["NOTECOACH_LIBRARY_DIR"] = os.path.join(_TMP, "library")
os.environ["NOTECOACH_OMR_URL"] = "http://127.0.0.1:1"   # dead port: fail fast
os.environ["NOTECOACH_OMR_TIMEOUT"] = "2"
os.environ["NOTECOACH_OMR_JOB_TIMEOUT"] = "2"

import importlib.util  # noqa: E402

_spec = importlib.util.spec_from_file_location("apiserver", ROOT / "api-service" / "server.py")
server = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(server)

import synth  # noqa: E402  (prototype)
from fastapi.testclient import TestClient  # noqa: E402

HEADERS = {"X-API-Key": "test-key-123"}


@pytest.fixture(scope="module")
def client():
    with TestClient(server.app) as c:
        yield c


def _tiny_midi(tmp: Path, name: str = "tiny.mid") -> bytes:
    path = tmp / name
    synth.write_midi(path, [
        synth.RefEvent(0.0, {60, 67}, 1.0),
        synth.RefEvent(1.5, {64, 72}, 1.0),
    ])
    return path.read_bytes()


TMP = Path(_TMP)
TINY_MIDI = _tiny_midi(TMP)


def _seed(client, title="Test song", bpm=120):
    return server._create_song(title, TINY_MIDI, source="test", bpm=bpm)


def _poll_job(client, job_id, want, timeout_s=10.0):
    deadline = time.time() + timeout_s
    last = {}
    while time.time() < deadline:
        r = client.get(f"/v1/jobs/{job_id}", headers=HEADERS)
        assert r.status_code == 200
        last = r.json()
        if last.get("status") == want:
            return last
        time.sleep(0.1)
    pytest.fail(f"job never reached {want}: {last}")


# --------------------------- auth & health ---------------------------

def test_health_open(client):
    r = client.get("/health")
    assert r.status_code == 200


def test_key_required(client):
    assert client.get("/v1/songs").status_code == 401
    assert client.get("/v1/songs", headers={"X-API-Key": "wrong"}).status_code == 401
    assert client.get("/v1/songs", headers=HEADERS).status_code == 200


# --------------------------- library CRUD ---------------------------

def test_song_lifecycle(client):
    sid = _seed(client, title="Lifecycle", bpm=90)
    assert sid

    listed = client.get("/v1/songs", headers=HEADERS).json()["songs"]
    row = next(s for s in listed if s["id"] == sid)
    assert row["title"] == "Lifecycle" and row["notes"] == 4

    meta = client.get(f"/v1/songs/{sid}", headers=HEADERS).json()
    assert meta["bpm"] == 90 and meta["title"] == "Lifecycle"

    midi = client.get(f"/v1/songs/{sid}/midi", headers=HEADERS)
    assert midi.status_code == 200 and midi.content[:4] == b"MThd"

    renamed = client.post(
        f"/v1/songs/{sid}/rename", headers=HEADERS, data={"title": "Renamed"}
    ).json()
    assert renamed["title"] == "Renamed"

    # A MIDI update recounts the notes from the file, not from stale metadata.
    upd = client.put(
        f"/v1/songs/{sid}",
        headers=HEADERS,
        files={"file": ("song.mid", TINY_MIDI, "audio/midi")},
        data={"bpm": "75"},
    ).json()
    assert upd["bpm"] == 75 and upd["notes"] == 4

    assert client.delete(f"/v1/songs/{sid}", headers=HEADERS).json()["ok"] is True
    assert client.get(f"/v1/songs/{sid}", headers=HEADERS).status_code == 404


def test_put_rejects_non_midi(client):
    sid = _seed(client, title="BadUpdate")
    r = client.put(
        f"/v1/songs/{sid}",
        headers=HEADERS,
        files={"file": ("x.txt", b"not a midi file", "text/plain")},
        data={"bpm": "100"},
    )
    assert r.status_code == 400
    client.delete(f"/v1/songs/{sid}", headers=HEADERS)


def test_invalid_song_ids_are_rejected(client):
    for bad in ["../escape", "a b", "x" * 65]:
        assert client.get(f"/v1/songs/{bad}", headers=HEADERS).status_code == 404


# --------------------- the documented tempo invariant ---------------------

def test_events_for_never_rescales_by_bpm():
    """The library stores the author's tempo in the MIDI itself; scaling by the
    meta bpm double-applied it and silently stretched every song whose bpm
    wasn't 120 (the shipped bug this pins)."""
    slow = _seed(None, title="SlowSong", bpm=45)
    fast = _seed(None, title="FastSong", bpm=200)
    assert server._events_for(slow) == server._events_for(fast)
    t0 = server._events_for(slow)[0].time
    assert abs(t0) < 1e-6


# --------------------------- conversion jobs ---------------------------

def test_job_fails_fast_when_omr_unreachable(client):
    r = client.post(
        "/v1/songs",
        headers=HEADERS,
        files={"files": ("page.png", b"\x89PNG fake page", "image/png")},
        data={"title": "Offline conversion", "bpm": "100"},
    )
    assert r.status_code == 200
    job = _poll_job(client, r.json()["job_id"], "failed")
    assert job.get("error")


def test_job_requires_pages_and_lists(client):
    assert client.post("/v1/songs", headers=HEADERS,
                       files={"files": ("p.png", b"", "image/png")}).status_code == 400
    jobs = client.get("/v1/jobs", headers=HEADERS)
    assert jobs.status_code == 200 and "jobs" in jobs.json()


def test_cancel_unknown_job_is_not_a_500(client):
    r = client.get("/v1/jobs/doesnotexist/cancel", headers=HEADERS)
    assert r.status_code in (404, 200, 410)


# --------------------------- fixtures ---------------------------

def test_reference_and_speech_lists(client):
    assert client.get("/v1/references", headers=HEADERS).status_code == 200
    assert client.get("/v1/speeches", headers=HEADERS).status_code == 200


def test_speech_list_skips_appledouble_and_corrupt_files(client, monkeypatch, tmp_path):
    """Regression: macOS AppleDouble `._*.json` metadata files (binary) landing in
    the fixtures dir made GET /v1/speeches raise UnicodeDecodeError -> 500."""
    (tmp_path / "gettysburg_open.json").write_text(
        '{"id": "gettysburg_open", "title": "Gettysburg", "lines": ["Four score"]}')
    (tmp_path / "._gettysburg_open.json").write_bytes(b"\x00\x05\x16\x07\xa3binaryappledouble")
    (tmp_path / "corrupt.json").write_bytes(b"\xa3 not utf-8, not json")
    monkeypatch.setattr(server, "SPEECHES_DIR", tmp_path)
    r = client.get("/v1/speeches", headers=HEADERS)
    assert r.status_code == 200
    ids = [s["id"] for s in r.json()["speeches"]]
    assert ids == ["gettysburg_open"]


def test_speech_detail_corrupt_file_is_404_not_500(client, monkeypatch, tmp_path):
    (tmp_path / "broken.json").write_bytes(b"\xa3 not utf-8")
    monkeypatch.setattr(server, "SPEECHES_DIR", tmp_path)
    monkeypatch.setattr(server, "_speech_cache", {})
    r = client.post("/v1/recite", headers=HEADERS,
                    files={"file": ("a.wav", b"RIFF", "audio/wav")},
                    data={"speech": "broken"})
    assert r.status_code == 404


# ------------------------- durable store (Postgres) -------------------------

class _FakeCur:
    def __init__(self, conn):
        self.conn = conn

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False

    def execute(self, sql, params=None):
        self.conn.calls.append((sql, params))

    def fetchall(self):
        return self.conn.rows


class _FakeConn:
    def __init__(self, rows=()):
        self.calls = []
        self.rows = list(rows)

    def cursor(self):
        return _FakeCur(self)


def test_pg_put_upserts_library_files(monkeypatch, tmp_path):
    monkeypatch.setattr(server, "DATABASE_URL", "postgres://example")
    monkeypatch.setattr(server, "LIBRARY_DIR", tmp_path)
    (tmp_path / "abc.mid").write_bytes(b"MThd")
    (tmp_path / "abc.json").write_bytes(b"{}")
    conn = _FakeConn()
    monkeypatch.setattr(server, "_pg", lambda: conn)
    server._pg_put("abc")
    sqls = [c[0] for c in conn.calls]
    assert sum("INSERT INTO nc_library" in s for s in sqls) == 2


def test_pg_drop_deletes_by_prefix(monkeypatch):
    monkeypatch.setattr(server, "DATABASE_URL", "postgres://example")
    conn = _FakeConn()
    monkeypatch.setattr(server, "_pg", lambda: conn)
    server._pg_drop("abc")
    assert any("DELETE FROM nc_library" in c[0] for c in conn.calls)


def test_pg_restore_writes_rows_into_library(monkeypatch, tmp_path):
    monkeypatch.setattr(server, "DATABASE_URL", "postgres://example")
    monkeypatch.setattr(server, "LIBRARY_DIR", tmp_path)
    conn = _FakeConn(rows=[("abc.mid", b"MThd"), ("x/y", b"skip"), ("def.json", b"{}")])
    monkeypatch.setattr(server, "_pg", lambda: conn)
    server._pg_restore()
    assert (tmp_path / "abc.mid").read_bytes() == b"MThd"
    assert (tmp_path / "def.json").exists()
    assert not (tmp_path / "x").exists()


def test_pg_functions_are_noops_without_database_url(monkeypatch):
    monkeypatch.setattr(server, "DATABASE_URL", "")
    monkeypatch.setattr(server, "_pg_conn", None)
    server._pg_put("abc")
    server._pg_drop("abc")
    server._pg_restore()
    assert server._pg_conn is None  # never connected
